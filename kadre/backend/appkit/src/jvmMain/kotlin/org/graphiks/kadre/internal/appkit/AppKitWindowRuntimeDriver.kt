@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.appkit

import kotlinx.coroutines.suspendCancellableCoroutine
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.diagnostics.KadreException
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResourceKind
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.internal.runtime.OpenedWindowCloseCommand
import org.graphiks.kadre.internal.runtime.OpenedWindowCloseOutcome
import org.graphiks.kadre.internal.runtime.CloseRequestRejectionOutcome
import org.graphiks.kadre.internal.runtime.PendingWindowCancellationCommand
import org.graphiks.kadre.internal.runtime.PendingWindowCancellationIntent
import org.graphiks.kadre.internal.runtime.PendingWindowCancellationOutcome
import org.graphiks.kadre.internal.runtime.RuntimeFailureReporter
import org.graphiks.kadre.internal.runtime.RuntimeDesktopNativeWindowHandle
import org.graphiks.kadre.internal.runtime.RuntimeDesktopWindowHandleAccess
import org.graphiks.kadre.internal.runtime.RuntimeWindowManager
import org.graphiks.kadre.internal.runtime.RuntimeSynchronousInteraction
import org.graphiks.kadre.internal.runtime.DropTransferSource
import org.graphiks.kadre.internal.runtime.SurfaceCommandPort
import org.graphiks.kadre.internal.runtime.SurfaceInitialSnapshot
import org.graphiks.kadre.internal.runtime.SurfaceRedrawCommand
import org.graphiks.kadre.internal.runtime.SurfaceRedrawGeneration
import org.graphiks.kadre.internal.runtime.SurfaceStimulus
import org.graphiks.kadre.internal.runtime.SurfaceUpdateCommand
import org.graphiks.kadre.internal.runtime.SurfaceUpdateCommandOutcome
import org.graphiks.kadre.internal.runtime.TextInputCursorCommand
import org.graphiks.kadre.internal.runtime.TextInputDocumentCommand
import org.graphiks.kadre.internal.runtime.TextInputOpenCommand
import org.graphiks.kadre.internal.runtime.TextInputOwner
import org.graphiks.kadre.internal.runtime.TextInputPort
import org.graphiks.kadre.internal.runtime.TextInputPortFactory
import org.graphiks.kadre.internal.runtime.WindowCommandPort
import org.graphiks.kadre.internal.runtime.WindowAttentionPort
import org.graphiks.kadre.internal.runtime.WindowOpenCommand
import org.graphiks.kadre.internal.runtime.WindowPeerOwner
import org.graphiks.kadre.internal.runtime.WindowUpdateCancellationCommand
import org.graphiks.kadre.internal.runtime.WindowUpdateCancellationOutcome
import org.graphiks.kadre.internal.runtime.WindowUpdateCommand
import org.graphiks.kadre.internal.runtime.RuntimeFullscreenObservation
import org.graphiks.kadre.internal.runtime.RuntimeFullscreenObservationSink
import org.graphiks.kadre.policy.ResourceBudgetPolicy
import org.graphiks.kadre.surface.PropertyChange
import org.graphiks.kadre.window.FullscreenMode
import org.graphiks.kadre.window.RejectedWindowField
import org.graphiks.kadre.window.WindowDecorations
import org.graphiks.kadre.window.WindowAttention
import org.graphiks.kadre.window.WindowLevel
import org.graphiks.kadre.window.WindowId
import org.graphiks.kadre.window.WindowRequestId
import org.graphiks.kadre.window.WindowState
import org.graphiks.kadre.window.WindowSpec
import org.graphiks.kadre.window.WindowSystemButtons
import org.graphiks.kadre.window.WindowProperty
import org.graphiks.kadre.surface.SurfaceId
import org.graphiks.kadre.surface.LogicalPoint
import org.graphiks.kadre.input.DropOfferId
import org.graphiks.kadre.surface.SurfaceCapabilities
import org.graphiks.kadre.interaction.InteractionAction
import org.graphiks.kadre.interaction.InteractionKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

/** Private AppKit composition root for one deterministic window-runtime session. */
internal class AppKitWindowRuntimeDriver internal constructor(
    resources: ResourceBudgetPolicy,
    nativePort: AppKitNativeWindowPort,
    failureReporter: RuntimeFailureReporter,
    publicAppKitCapabilities: Boolean,
    private val enabledWindowUpdateCapabilities: Set<WindowProperty>,
    fullscreenAvailabilityFailure: KadreFailure.PlatformFailure?,
    publicSurfaceCapabilities: Boolean,
    onLastWindowClosed: (() -> Unit)?,
    beforeCommitDelivery: (WindowSpec) -> Unit,
    beforeRuntimeSurfaceReadyDrain: () -> Unit,
    beforeFullscreenFollowUpEnqueue: (AppKitFullscreenCallback) -> Unit,
    captureSurfaceRegistry: AppKitCaptureSurfaceRegistry?,
    broker: AppKitProcessBroker?,
    attentionOwner: AppKitProcessBroker.AppKitUserAttentionOwner?,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val fullscreenObservationSink = DeferredRuntimeFullscreenObservationSink()
    private val commandPort = AppKitWindowCommandPort(
        nativePort,
        captureSurfaceRegistry,
        failureReporter,
        beforeCommitDelivery,
        beforeRuntimeSurfaceReadyDrain,
        enabledWindowUpdateCapabilities,
        surfaceStimulusSink = { stimulus -> manager.acceptSurfaceStimulus(stimulus) },
        geometryStimulusSink = geometry@{ windowId, snapshot ->
            val state = manager.state.value.windows.firstOrNull { it.id == windowId }?.state?.value
                ?: return@geometry false
            manager.acceptWindowGeometryObservation(windowId, snapshot.withGeometryFrom(state))
        },
        windowState = { windowId ->
            manager.state.value.windows.firstOrNull { it.id == windowId }?.state?.value
        },
        fullscreenObservationSink = fullscreenObservationSink,
        beforeFullscreenFollowUpEnqueue = beforeFullscreenFollowUpEnqueue,
        synchronousInteractionSink = { surfaceId, event, supported, invokeNative ->
            manager.dispatchSynchronousInteraction(surfaceId, event, supported, invokeNative)
        },
        synchronousDropSink = { surfaceId, source, position ->
            manager.dispatchSynchronousDrop(surfaceId, source, position) { KadreResult.Success(Unit) }
        },
    )
    private val attentionPort: AppKitWindowAttentionPort? = if (broker != null && attentionOwner != null) {
        BrokeredAppKitWindowAttentionPort(commandPort, broker, attentionOwner)
    } else {
        null
    }
    private val exclusiveFullscreenPort: AppKitExclusiveFullscreenPort? = broker?.openExclusiveFullscreenPort(
        executor = AppKitExclusiveExecutor(commandPort::submitExclusive),
        windowPort = commandPort,
    )

    internal val manager: RuntimeWindowManager = RuntimeWindowManager(
        resources = resources,
        commandPort = commandPort,
        surfaceCommandPort = commandPort,
        platform = KadrePlatform.AppKit,
        failureReporter = failureReporter,
        publicWindowCapabilities = publicAppKitCapabilities,
        enabledWindowUpdateCapabilities = enabledWindowUpdateCapabilities,
        attentionPort = attentionPort,
        acceptedAttention = APPKIT_WINDOW_ATTENTION,
        fullscreenAvailabilityFailure = fullscreenAvailabilityFailure,
        publicSurfaceCapabilities = publicSurfaceCapabilities,
        enabledSurfaceCapabilities = appKitSurfaceCapabilities(publicSurfaceCapabilities),
        // La saisie de texte n'est pas livrée par ce backend : le port refuse toujours.
        textInputPortFactory = TextInputPortFactory { UnavailableAppKitTextInputPort },
        onLastWindowClosed = onLastWindowClosed,
    ).also { manager ->
        exclusiveFullscreenPort?.let(manager::installExclusiveFullscreenPort)
        fullscreenObservationSink.install(manager)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val drainMode = commandPort.beginClose()
        try {
            manager.close()
        } finally {
            try {
                exclusiveFullscreenPort?.close()
            } finally {
                commandPort.finishClose(drainMode)
            }
        }
    }
}

internal interface AppKitWindowAttentionPort : WindowAttentionPort

/** Les interactions transitoires (déplacement natif, drop) ne sont pas livrées par ce backend. */
private val APPKIT_HANDLER_INTERACTIONS: Set<InteractionKind> = emptySet()

private fun appKitSurfaceCapabilities(publicSurfaceCapabilities: Boolean): SurfaceCapabilities {
    val unsupportedUpdate = Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.UpdateSurface))
    return SurfaceCapabilities(
        cursor = unsupportedUpdate,
        customCursor = unsupportedUpdate,
        pointerCapture = unsupportedUpdate,
        hitTesting = unsupportedUpdate,
        inputDefaultBehavior = unsupportedUpdate,
        handlerInteractions = Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.InstallInteractionHandler)),
        armedInteractions = Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.ArmInteraction)),
        platformAccess = unsupportedUpdate,
    )
}

private fun exclusivePresentationUnavailable(): KadreFailure.PlatformFailure =
    KadreFailure.PlatformFailure(
        KadrePlatform.AppKit,
        "exclusive-fullscreen",
        "presentation-unavailable",
    )

private class BrokeredAppKitWindowAttentionPort(
    private val commandPort: AppKitWindowCommandPort,
    private val broker: AppKitProcessBroker,
    private val owner: AppKitProcessBroker.AppKitUserAttentionOwner,
) : AppKitWindowAttentionPort {
    private val closed = AtomicBoolean(false)

    init {
        owner.installFailureReporter { failure ->
            commandPort.reportAttentionFailure(KadreException(failure))
        }
        owner.installReleaseDispatcher { release ->
            commandPort.onMainThread(release)
        }
    }

    override suspend fun request(windowId: WindowId, attention: WindowAttention) =
        suspendCancellableCoroutine { continuation ->
            val cancelled = AtomicBoolean(false)
            continuation.invokeOnCancellation { cancelled.set(true) }
            val submitted = commandPort.submitAttention {
                val result = when {
                    cancelled.get() -> null
                    closed.get() -> org.graphiks.kadre.diagnostics.KadreResult.Failure(
                        KadreFailure.Closed(KadreResourceKind.Host),
                    )
                    else -> try {
                        commandPort.onMainThread {
                            when {
                                cancelled.get() -> null
                                closed.get() -> org.graphiks.kadre.diagnostics.KadreResult.Failure(
                                    KadreFailure.Closed(KadreResourceKind.Host),
                                )
                                else -> broker.requestUserAttention(owner, windowId, attention)
                            }
                        }
                    } catch (cause: Exception) {
                        commandPort.reportAttentionFailure(cause)
                        org.graphiks.kadre.diagnostics.KadreResult.Failure(
                            KadreFailure.PlatformFailure(KadrePlatform.AppKit, "user-attention", "main-thread-exception"),
                        )
                    } catch (cause: LinkageError) {
                        commandPort.reportAttentionFailure(cause)
                        org.graphiks.kadre.diagnostics.KadreResult.Failure(
                            KadreFailure.PlatformFailure(KadrePlatform.AppKit, "user-attention", "main-thread-exception"),
                        )
                    }
                }
                if (result != null && continuation.isActive) continuation.resume(result) { _, _, _ -> }
            }
            if (!submitted && continuation.isActive) {
                continuation.resume(
                    org.graphiks.kadre.diagnostics.KadreResult.Failure(
                        KadreFailure.Closed(KadreResourceKind.Host),
                    ),
                ) { _, _, _ -> }
            }
        }

    override fun release(windowId: WindowId) {
        commandPort.submitAttentionCleanup {
            if (broker.hasUserAttention(owner, windowId)) {
                val result = commandPort.onMainThread { broker.releaseUserAttention(owner, windowId) }
                if (result is org.graphiks.kadre.diagnostics.KadreResult.Failure) {
                    commandPort.reportAttentionFailure(KadreException(result.reason))
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        commandPort.submitAttentionCleanup {
            if (broker.hasUserAttention(owner)) {
                commandPort.onMainThread { broker.releaseAllUserAttention(owner) }
                    .forEach { failure -> commandPort.reportAttentionFailure(KadreException(failure)) }
            }
        }
    }
}

private class AppKitWindowCommandPort(
    private val nativePort: AppKitNativeWindowPort,
    private val captureSurfaceRegistry: AppKitCaptureSurfaceRegistry?,
    private val failureReporter: RuntimeFailureReporter,
    private val beforeCommitDelivery: (WindowSpec) -> Unit,
    private val beforeRuntimeSurfaceReadyDrain: () -> Unit,
    private val enabledWindowUpdateCapabilities: Set<WindowProperty>,
    private val surfaceStimulusSink: (SurfaceStimulus) -> Boolean,
    private val geometryStimulusSink: (WindowId, AppKitWindowGeometrySnapshot) -> Boolean,
    private val windowState: (WindowId) -> WindowState?,
    private val fullscreenObservationSink: RuntimeFullscreenObservationSink,
    private val beforeFullscreenFollowUpEnqueue: (AppKitFullscreenCallback) -> Unit,
    private val synchronousInteractionSink: (
        SurfaceId,
        RuntimeSynchronousInteraction,
        Set<InteractionKind>,
        (InteractionAction) -> org.graphiks.kadre.diagnostics.KadreResult<Unit>,
    ) -> Boolean,
    private val synchronousDropSink: (
        SurfaceId,
        DropTransferSource,
        LogicalPoint,
    ) -> DropOfferId?,
) : WindowCommandPort, SurfaceCommandPort, AppKitExclusiveWindowPort {
    private val lock = Any()
    private val nextPeerId = AtomicLong(0L)
    private val byRequest = linkedMapOf<WindowRequestId, PeerEntry>()
    private val byPeer = linkedMapOf<AppKitWindowPeerId, PeerEntry>()
    private val byWindow = linkedMapOf<WindowId, PeerEntry>()
    private val bySurface = linkedMapOf<SurfaceId, PeerEntry>()
    private val mutationCommands = linkedMapOf<org.graphiks.kadre.window.WindowOperationId, PendingWindowMutationCommand>()
    private val commands = AppKitWindowCommandQueue(::reportFailure)
    private var closed = false

    fun submitAttention(task: () -> Unit): Boolean = commands.submit(task)

    fun submitAttentionCleanup(task: () -> Unit): Boolean = commands.submitFollowUp(task)

    fun submitExclusive(task: () -> Unit): Boolean = commands.submitFollowUp(task)

    fun <T> onMainThread(block: () -> T): T = nativePort.onMainThread(block)

    fun reportAttentionFailure(cause: Throwable) = reportFailure(cause)

    override fun prepare(request: AppKitExclusiveWindowRequest): AppKitExclusiveWindowPreparation {
        val entry = synchronized(lock) {
            byWindow[request.windowId]?.takeIf { !closed && !it.removed && it.exclusivePresentation == null }
        } ?: return AppKitExclusiveWindowPreparation.Failed(exclusivePresentationUnavailable(), windowState(request.windowId))
        return when (val opened = entry.peer?.openExclusivePresentation()) {
            is AppKitExclusivePresentationOpenResult.Opened -> {
                synchronized(lock) {
                    if (!entry.removed && entry.exclusivePresentation == null) entry.exclusivePresentation = opened.lease
                }
                AppKitExclusiveWindowPreparation.Prepared
            }
            is AppKitExclusivePresentationOpenResult.Failed ->
                AppKitExclusiveWindowPreparation.Failed(opened.failure, windowState(request.windowId))
            null -> AppKitExclusiveWindowPreparation.Failed(exclusivePresentationUnavailable(), windowState(request.windowId))
        }
    }

    override fun enter(request: AppKitExclusiveWindowRequest): AppKitExclusiveWindowResult {
        val presentation = synchronized(lock) { byWindow[request.windowId]?.exclusivePresentation }
        return presentationResult(
            request,
            presentation?.let { nativePort.onMainThread { it.present(request.displayId) } },
            request.requestedFullscreen,
        )
    }

    override fun exit(request: AppKitExclusiveWindowRequest): AppKitExclusiveWindowResult {
        val entry = synchronized(lock) { byWindow[request.windowId] }
        val presentation = entry?.exclusivePresentation
        val result = presentation?.let {
            nativePort.onMainThread(presentation::restore)
        }
        if (result == AppKitExclusivePresentationResult.Readback) {
            when (val close = closeExclusivePresentation(presentation)) {
                is ExclusivePresentationCloseAttempt.Terminal -> {
                    close.failures.forEach(::reportFailure)
                    clearExclusivePresentation(entry, presentation)
                }
                is ExclusivePresentationCloseAttempt.Incomplete -> {
                    close.failures.forEach(::reportFailure)
                    terminalize(request.windowId)
                    return AppKitExclusiveWindowResult.Failed(
                        presentationCloseFailure(close),
                        null,
                        presentationCloseDiagnostics(close),
                    )
                }
                ExclusivePresentationCloseAttempt.Absent -> Unit
            }
        }
        if (result is AppKitExclusivePresentationResult.Failed) {
            // A partial KFFI restore is not an honest terminal public state, even when it supplied a readback.
            terminalize(request.windowId)
            return AppKitExclusiveWindowResult.Failed(result.failure, null, result.diagnostics)
        }
        return presentationResult(request, result, FullscreenMode.Windowed)
    }

    override fun readback(windowId: WindowId): WindowState? = windowState(windowId)

    override fun terminalize(windowId: WindowId) {
        val entry = synchronized(lock) { byWindow[windowId] } ?: return
        val lease = synchronized(lock) { entry.exclusivePresentation }
        val failures = mutableListOf<Throwable>()
        try {
            when (val close = closeExclusivePresentation(lease)) {
                is ExclusivePresentationCloseAttempt.Terminal -> {
                    failures += close.failures
                    clearExclusivePresentation(entry, lease)
                    entry.peer?.close()
                }
                is ExclusivePresentationCloseAttempt.Incomplete -> failures += close.failures
                ExclusivePresentationCloseAttempt.Absent -> entry.peer?.close()
            }
        } catch (cause: Exception) {
            failures += cause
        } catch (cause: LinkageError) {
            failures += cause
        } finally {
            issueNativeTerminal(entry)
            scheduleCleanup(entry, retryAfterExhaustion = true)
        }
        failures.forEach(::reportFailure)
    }

    override fun reportDiagnostic(failure: KadreFailure.PlatformFailure) {
        reportFailure(KadreException(failure))
    }

    private fun presentationResult(
        request: AppKitExclusiveWindowRequest,
        result: AppKitExclusivePresentationResult?,
        fullscreen: FullscreenMode,
    ): AppKitExclusiveWindowResult = when (result) {
        AppKitExclusivePresentationResult.Readback -> presentationReadback(request.windowId, fullscreen)?.let { state ->
            AppKitExclusiveWindowResult.Read(state)
        } ?: AppKitExclusiveWindowResult.Failed(exclusivePresentationUnavailable(), null)
        is AppKitExclusivePresentationResult.Failed -> AppKitExclusiveWindowResult.Failed(
            result.failure,
            presentationReadback(request.windowId, fullscreen).takeIf { result.hasRepresentableReadback },
            result.diagnostics,
        )
        null -> AppKitExclusiveWindowResult.Failed(exclusivePresentationUnavailable(), null)
    }

    private fun presentationReadback(windowId: WindowId, fullscreen: FullscreenMode): WindowState? {
        val entry = synchronized(lock) { byWindow[windowId] } ?: return null
        val snapshot = entry.peer?.readWindow() ?: return null
        val current = windowState(windowId) ?: return null
        return snapshot.withMutationFrom(current).copy(fullscreen = fullscreen)
    }

    override fun requestOpen(command: WindowOpenCommand) {
        val entry = PeerEntry(command, AppKitWindowPeerId(nextPeerId.getAndIncrement()))
        val admitted = synchronized(lock) {
            if (closed) {
                false
            } else {
                check(byRequest.put(command.requestId, entry) == null) { "duplicate AppKit window request" }
                check(byPeer.put(entry.peerId, entry) == null) { "duplicate AppKit window peer" }
                check(byWindow.put(command.windowId, entry) == null) { "duplicate AppKit window" }
                check(bySurface.put(entry.surfaceId, entry) == null) { "duplicate AppKit window surface" }
                true
            }
        }
        if (!admitted) {
            command.fail(KadreFailure.Closed(KadreResourceKind.Host))
            return
        }
        if (!commands.submit { prepare(entry) }) {
            synchronized(lock) { removeEntryLocked(entry) }
            command.fail(KadreFailure.Closed(KadreResourceKind.Host))
        }
    }

    override fun requestUpdate(command: WindowUpdateCommand) {
        val pending = synchronized(lock) {
            val entry = byWindow[command.windowId]
            if (
                closed ||
                entry == null ||
                entry.removed ||
                entry.closeAdmitted ||
                entry.peer == null
            ) {
                null
            } else {
                PendingWindowMutationCommand(entry, command).also { pending ->
                    check(mutationCommands.put(command.operationId, pending) == null) {
                        "duplicate AppKit window mutation operation"
                    }
                    if (pending.isFullscreenMutation()) {
                        check(entry.fullscreenPending == null) { "duplicate AppKit fullscreen mutation" }
                        entry.fullscreenPending = pending
                        if (entry.pendingExternalFullscreenWills > 0) {
                            pending.claimExternalFullscreenBeforeCommitLocked()
                        }
                    }
                }
            }
        }
        if (pending == null) {
            command.rejected(IllegalStateException("AppKit window geometry peer is unavailable"))
        } else if (!commands.submit { applyWindowMutation(pending) }) {
            synchronized(lock) {
                mutationCommands.remove(command.operationId, pending)
                if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
            }
            command.rejected(IllegalStateException("AppKit window mutation queue is closed"))
        }
    }

    override fun requestUpdateCancellation(
        command: WindowUpdateCancellationCommand,
    ): WindowUpdateCancellationOutcome = synchronized(lock) {
        val pending = mutationCommands[command.operationId] ?: return@synchronized WindowUpdateCancellationOutcome.TooLate
        if (!pending.claimCallerCancellationBeforeCommitLocked()) {
            WindowUpdateCancellationOutcome.TooLate
        } else {
            if (mutationCommands[command.operationId] === pending) {
                mutationCommands.remove(command.operationId)
            }
            pending.removeFullscreenDeferralLocked()
            if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
            WindowUpdateCancellationOutcome.CancelledBeforeCommit
        }
    }

    override fun requestPendingCancellation(
        command: PendingWindowCancellationCommand,
    ): PendingWindowCancellationOutcome {
        var outcome: PendingWindowCancellationOutcome =
            PendingWindowCancellationOutcome.CancellationRequested
        val entry = synchronized(lock) {
            val entry = byRequest[command.requestId]
                ?: return PendingWindowCancellationOutcome.TooLate
            if (entry.nativeTerminalIssued) {
                return PendingWindowCancellationOutcome.TooLate
            }
            if (
                entry.commitIssued &&
                command.intent == PendingWindowCancellationIntent.RequesterCancellation
            ) {
                return PendingWindowCancellationOutcome.TooLate
            }
            entry.cancellationRequested = true
            entry.cleanupCompletion = CleanupCompletion.PendingCancellation
            if (entry.commitIssued) outcome = PendingWindowCancellationOutcome.TooLate
            entry
        }
        scheduleCleanup(entry)
        return outcome
    }

    override fun requestOpenedClose(command: OpenedWindowCloseCommand): OpenedWindowCloseOutcome {
        val entry = synchronized(lock) {
            val entry = byRequest[command.requestId]
                ?: return OpenedWindowCloseOutcome.PlatformFailure(platformFailure("missing-peer"))
            if (entry.closeAdmitted || entry.nativeTerminalIssued) {
                return OpenedWindowCloseOutcome.NativeCloseAlreadyCommitted
            }
            entry.also {
                it.closeRequestPending = false
                it.closeAdmitted = true
                it.cleanupCompletion = CleanupCompletion.ProgrammaticClose
            }
        }
        revokeCaptureSurface(entry)
        revokeInputObservationForCleanup(entry)
        scheduleNativeClose(entry)
        return OpenedWindowCloseOutcome.Accepted
    }

    override fun closeRequestRejected(command: OpenedWindowCloseCommand): CloseRequestRejectionOutcome {
        return synchronized(lock) {
            val entry = byRequest[command.requestId]
                ?: return@synchronized CloseRequestRejectionOutcome.TooLate
            if (entry.removed || entry.closeAdmitted || entry.nativeTerminalIssued) {
                CloseRequestRejectionOutcome.TooLate
            } else {
                entry.closeRequestPending = false
                CloseRequestRejectionOutcome.Rejected
            }
        }
    }

    override fun requestRedraw(command: SurfaceRedrawCommand): org.graphiks.kadre.diagnostics.KadreResult<Unit> {
        val entry = synchronized(lock) {
            bySurface[command.surfaceId]?.takeIf {
                !closed &&
                    !it.removed &&
                    !it.surfaceCleanupReserved &&
                    !it.closeAdmitted &&
                    it.peer != null
            }
        } ?: return closedSurfaceFailure()
        return if (commands.submitFollowUp { entry.peer?.requestRedraw(command.generation.value) }) {
            org.graphiks.kadre.diagnostics.KadreResult.Success(Unit)
        } else {
            closedSurfaceFailure()
        }
    }

    fun textInputPort(surfaceId: SurfaceId): TextInputPort {
        val peerPort = synchronized(lock) {
            bySurface[surfaceId]?.takeIf {
                !closed &&
                    !it.removed &&
                    !it.surfaceCleanupReserved &&
                    !it.closeAdmitted
            }?.peer?.textInputPort()
        } ?: return AppKitUnavailableTextInputPort
        return AppKitQueuedTextInputPort(peerPort, commands::submitFollowUp)
    }

    override suspend fun apply(
        command: SurfaceUpdateCommand,
    ): org.graphiks.kadre.diagnostics.KadreResult<SurfaceUpdateCommandOutcome> =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(
            KadreFailure.TemporarilyUnavailable(retryable = false),
        )

    fun beginClose(): CloseDrainMode {
        synchronized(lock) { closed = true }
        return if (nativePort.isMainThread() && commands.beginMainThreadDrain()) {
            CloseDrainMode.Inline
        } else {
            commands.beginAsynchronousDrain()
            CloseDrainMode.Asynchronous
        }
    }

    fun finishClose(mode: CloseDrainMode) {
        val remaining = synchronized(lock) {
            byRequest.values.toList().asReversed()
        }
        remaining.forEach { entry ->
            scheduleCleanup(entry, retryAfterExhaustion = true)
        }
        when (mode) {
            CloseDrainMode.Inline -> commands.drainInline()
            CloseDrainMode.Asynchronous -> commands.finishAsynchronousDrain()
        }
    }

    private fun prepare(entry: PeerEntry) {
        val skipPreparation = synchronized(lock) {
            entry.removed || closed || entry.cancellationRequested
        }
        if (skipPreparation) {
            finishWithoutPreparedPeer(entry)
            return
        }

        val effectiveSpec = appKitEffectiveSpec(entry.command.spec, enabledWindowUpdateCapabilities)
        val initialWindowReadbackRequired = setOf(
            WindowProperty.OuterPosition,
            WindowProperty.Level,
            WindowProperty.Transparency,
        ).any(enabledWindowUpdateCapabilities::contains)
        val peer = try {
            AppKitWindowPeer.prepare(
                id = entry.peerId,
                spec = effectiveSpec,
                port = nativePort,
                acceptStimulus = ::enqueueStimulus,
                acceptSurfaceStimulus = ::enqueueSurfaceStimulus,
                dispatchSynchronousInteraction = { event, invokeNative ->
                    dispatchSynchronousInteraction(entry, event, invokeNative)
                },
                dispatchSynchronousDrop = { source, position ->
                    dispatchSynchronousDrop(entry, source, position)
                },
                reportCallbackFailure = ::reportFailure,
                readInitialWindowSnapshot = initialWindowReadbackRequired,
            )
        } catch (cause: Exception) {
            rejectPreparation(entry, cause)
            return
        } catch (cause: LinkageError) {
            rejectPreparation(entry, cause)
            return
        }
        val openingSpec = if (initialWindowReadbackRequired) {
            val snapshot = checkNotNull(peer.initialWindowSnapshot)
            effectiveSpec.copy(
                level = if (WindowProperty.Level in enabledWindowUpdateCapabilities) {
                    snapshot.level
                } else {
                    effectiveSpec.level
                },
                transparent = if (WindowProperty.Transparency in enabledWindowUpdateCapabilities) {
                    snapshot.appearance.transparency
                } else {
                    effectiveSpec.transparent
                },
            )
        } else {
            effectiveSpec
        }

        val action = synchronized(lock) {
            entry.peer = peer
            when {
                entry.removed || closed -> PreparationAction.Cleanup
                entry.cancellationRequested -> PreparationAction.Cancel
                else -> {
                    entry.commitIssued = true
                    PreparationAction.Commit
                }
            }
        }
        when (action) {
            PreparationAction.Commit -> {
                registerCaptureSurface(entry, peer)
                beforeCommitDelivery(openingSpec)
                entry.command.commit(
                    entry.owner,
                    openingSpec,
                    peer.initialSurfaceSnapshot?.toRuntimeSnapshot(),
                ) {
                    if (beginRuntimeSurfaceReadiness(entry)) {
                        commands.submitFollowUp {
                            nativePort.onMainThread { markRuntimeSurfaceReady(entry) }
                        }
                    }
                    commands.submitFollowUp { markRuntimeGeometryReady(entry) }
                    commands.submitFollowUp { markRuntimeWindowReady(entry) }
                }
            }
            PreparationAction.Cancel -> scheduleCleanup(entry)
            PreparationAction.Cleanup -> scheduleCleanup(entry)
        }
    }

    private fun finishWithoutPreparedPeer(entry: PeerEntry) {
        val completion = synchronized(lock) {
            if (entry.removed) return
            entry.cleanupFinished = true
            entry.cleanupCompletion
        }
        when (completion) {
            CleanupCompletion.PendingCancellation -> entry.command.fail(CANCELLATION_COMPLETION)
            CleanupCompletion.ProgrammaticClose -> issueNativeTerminal(entry)
            CleanupCompletion.None -> Unit
        }
        val heldMutations = synchronized(lock) { removeEntryLocked(entry) }
        heldMutations.forEach { pending ->
            pending.command.failed(KadreFailure.Closed(KadreResourceKind.Window))
        }
    }

    private fun enqueueStimulus(stimulus: AppKitWindowStimulus) {
        var deliverGeometryThroughSerializer = false
        val accepted = synchronized(lock) {
            val entry = byPeer[stimulus.peerId]
            when {
                closed || entry == null || entry.removed -> false
                stimulus is AppKitWindowStimulus.CloseRequested -> {
                    if (entry.closeAdmitted || entry.closeRequestPending) {
                        false
                    } else {
                        entry.closeRequestPending = true
                        true
                    }
                }

                stimulus is AppKitWindowStimulus.NativeClosed -> {
                    entry.closeRequestPending = false
                    entry.closeAdmitted = true
                    true
                }

                stimulus is AppKitWindowStimulus.GeometryChanged -> if (
                    entry.surfaceCleanupReserved || entry.closeAdmitted
                ) {
                    false
                } else {
                    if (entry.runtimeGeometryReady) {
                        deliverGeometryThroughSerializer = true
                    } else {
                        entry.bufferedGeometryStimuli.addLast(stimulus)
                    }
                    true
                }

                stimulus is AppKitWindowStimulus.FullscreenCallback -> if (
                    entry.surfaceCleanupReserved || entry.closeAdmitted
                ) {
                    false
                } else {
                    if (
                        stimulus.callback == AppKitFullscreenCallback.WillEnter ||
                        stimulus.callback == AppKitFullscreenCallback.WillExit
                    ) {
                        entry.fullscreenTransitionGateActive = true
                        entry.pendingExternalFullscreenWills += 1
                        entry.fullscreenPending?.claimExternalFullscreenBeforeCommitLocked()
                    }
                    if (entry.runtimeWindowReady) {
                        true
                    } else {
                        entry.bufferedFullscreenStimuli.addLast(stimulus)
                        false
                    }
                }

                else -> false
            }
        }
        if (accepted && (stimulus !is AppKitWindowStimulus.GeometryChanged || deliverGeometryThroughSerializer)) {
            if (stimulus is AppKitWindowStimulus.FullscreenCallback) {
                beforeFullscreenFollowUpEnqueue(stimulus.callback)
            }
            commands.submitFollowUp { acceptStimulus(stimulus) }
        }
    }

    private fun enqueueSurfaceStimulus(stimulus: AppKitSurfaceStimulus) {
        var deliverThroughSerializer = false
        var deliverInputInline = false
        var drainBufferedInputInline = false
        var entryToDrain: PeerEntry? = null
        val cleanupWithdrawal = stimulus is AppKitSurfaceStimulus.InputObservationRevoked
        val accepted = synchronized(lock) {
            val entry = byPeer[stimulus.peerId]
            if (
                entry != null &&
                !entry.removed &&
                (
                    (cleanupWithdrawal && entry.commitIssued && entry.surfaceReadiness != RuntimeSurfaceReadiness.Closed) ||
                        (!closed && !entry.surfaceCleanupReserved && !entry.closeAdmitted)
                )
            ) {
                when (entry.surfaceReadiness) {
                    RuntimeSurfaceReadiness.Buffering -> entry.bufferedSurfaceStimuli.addLast(stimulus)
                    RuntimeSurfaceReadiness.Draining -> {
                        entry.bufferedSurfaceStimuli.addLast(stimulus)
                        if (
                            stimulus.affectsSurfaceInput() &&
                            (entry.surfaceDrainOwner == null || entry.surfaceDrainOwner === Thread.currentThread())
                        ) {
                            drainBufferedInputInline = true
                            entryToDrain = entry
                        }
                    }
                    RuntimeSurfaceReadiness.Live -> if (stimulus.affectsSurfaceInput()) {
                        deliverInputInline = true
                    } else {
                        deliverThroughSerializer = true
                    }
                    RuntimeSurfaceReadiness.Closed -> return@synchronized false
                }
                true
            } else {
                false
            }
        }
        if (accepted && deliverThroughSerializer) {
            commands.submitFollowUp { acceptSurfaceStimulus(stimulus) }
        }
        if (accepted && drainBufferedInputInline) {
            drainBufferedSurfaceStimuli(entryToDrain)
        }
        if (accepted && deliverInputInline) {
            // Live input callbacks enter the runtime synchronously so a later callback cannot
            // overtake them while the command queue is occupied.
            acceptSurfaceStimulus(stimulus)
        }
    }

    private fun markRuntimeSurfaceReady(entry: PeerEntry) {
        val completeDrain = synchronized(lock) {
            if (
                entry.removed ||
                entry.surfaceCleanupReserved ||
                entry.closeAdmitted ||
                closed
            ) {
                entry.surfaceReadiness = RuntimeSurfaceReadiness.Closed
                entry.surfaceDrainOwner = null
                entry.bufferedSurfaceStimuli.clear()
                false
            } else {
                entry.surfaceReadiness == RuntimeSurfaceReadiness.Draining
            }
        }
        if (!completeDrain) return
        beforeRuntimeSurfaceReadyDrain()
        drainBufferedSurfaceStimuli(entry)
    }

    private fun beginRuntimeSurfaceReadiness(entry: PeerEntry): Boolean = synchronized(lock) {
        when {
            closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted -> {
                entry.surfaceReadiness = RuntimeSurfaceReadiness.Closed
                entry.surfaceDrainOwner = null
                entry.bufferedSurfaceStimuli.clear()
                false
            }
            entry.surfaceReadiness == RuntimeSurfaceReadiness.Buffering -> {
                entry.surfaceReadiness = RuntimeSurfaceReadiness.Draining
                true
            }
            else -> false
        }
    }

    /**
     * Completes the pre-commit to live handoff without exposing a ready flag before its FIFO.
     *
     * AppKit invokes surface and input callbacks on its main thread. Readiness is marshalled to
     * that same owner thread, so a synchronous pointer-down can take over an unowned drain
     * reentrantly without waiting for the command queue. No runtime or application code runs
     * while [lock] is held.
     */
    private fun drainBufferedSurfaceStimuli(entry: PeerEntry?): Boolean {
        entry ?: return false
        val owner = Thread.currentThread()
        val claimed = synchronized(lock) {
            when {
                closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted -> {
                    entry.surfaceReadiness = RuntimeSurfaceReadiness.Closed
                    entry.surfaceDrainOwner = null
                    entry.bufferedSurfaceStimuli.clear()
                    false
                }
                entry.surfaceReadiness == RuntimeSurfaceReadiness.Live -> true
                entry.surfaceReadiness != RuntimeSurfaceReadiness.Draining -> false
                entry.surfaceDrainOwner == null || entry.surfaceDrainOwner === owner -> {
                    entry.surfaceDrainOwner = owner
                    true
                }
                else -> false
            }
        }
        if (!claimed) return false

        while (true) {
            var live = false
            val stimulus = synchronized(lock) {
                when {
                    closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted -> {
                        entry.surfaceReadiness = RuntimeSurfaceReadiness.Closed
                        entry.surfaceDrainOwner = null
                        entry.bufferedSurfaceStimuli.clear()
                        null
                    }
                    entry.surfaceReadiness == RuntimeSurfaceReadiness.Live -> {
                        live = true
                        null
                    }
                    entry.surfaceReadiness != RuntimeSurfaceReadiness.Draining ||
                        entry.surfaceDrainOwner !== owner -> null
                    entry.bufferedSurfaceStimuli.isEmpty() -> {
                        entry.surfaceReadiness = RuntimeSurfaceReadiness.Live
                        entry.surfaceDrainOwner = null
                        live = true
                        null
                    }
                    else -> entry.bufferedSurfaceStimuli.removeFirst()
                }
            }
            if (stimulus == null) return live
            acceptSurfaceStimulus(stimulus)
        }
    }

    private fun markRuntimeGeometryReady(entry: PeerEntry) {
        val readyGeometry = synchronized(lock) {
            if (entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted || closed) {
                entry.bufferedGeometryStimuli.clear()
                null
            } else {
                entry.runtimeGeometryReady = true
                entry.peer?.initialWindowSnapshot?.geometry to
                    entry.bufferedGeometryStimuli.toList().also { entry.bufferedGeometryStimuli.clear() }
            }
        } ?: return
        readyGeometry.first?.let { geometryStimulusSink(entry.command.windowId, it) }
        readyGeometry.second.forEach(::acceptStimulus)
    }

    private fun markRuntimeWindowReady(entry: PeerEntry) {
        val buffered = synchronized(lock) {
            if (entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted || closed) {
                entry.bufferedFullscreenStimuli.clear()
                emptyList()
            } else {
                entry.runtimeWindowReady = true
                entry.bufferedFullscreenStimuli.toList().also { entry.bufferedFullscreenStimuli.clear() }
            }
        }
        buffered.forEach(::acceptStimulus)
    }

    private fun acceptSurfaceStimulus(stimulus: AppKitSurfaceStimulus) {
        val cleanupWithdrawal = stimulus is AppKitSurfaceStimulus.InputObservationRevoked
        val surfaceId = synchronized(lock) {
            byPeer[stimulus.peerId]?.takeIf {
                !it.removed && it.commitIssued && (cleanupWithdrawal || !it.surfaceCleanupReserved)
            }?.surfaceId
        } ?: return
        surfaceStimulusSink(stimulus.toRuntime(surfaceId))
    }

    private fun AppKitSurfaceStimulus.affectsSurfaceInput(): Boolean = when (this) {
        is AppKitSurfaceStimulus.FocusChanged,
        is AppKitSurfaceStimulus.InputObservationChanged,
        is AppKitSurfaceStimulus.InputObservationRevoked,
        is AppKitSurfaceStimulus.KeyChanged,
        is AppKitSurfaceStimulus.PointerInput,
        is AppKitSurfaceStimulus.TouchInput,
        is AppKitSurfaceStimulus.GestureInput,
        is AppKitSurfaceStimulus.DropMoved,
        is AppKitSurfaceStimulus.DropExited,
        is AppKitSurfaceStimulus.DropPerformed,
        -> true

        else -> false
    }

    private fun dispatchSynchronousInteraction(
        entry: PeerEntry,
        event: RuntimeSynchronousInteraction,
        invokeNative: (InteractionAction) -> org.graphiks.kadre.diagnostics.KadreResult<Unit>,
    ): Boolean {
        val readiness = synchronized(lock) {
            when {
                closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted ->
                    RuntimeSurfaceReadiness.Closed
                else -> entry.surfaceReadiness
            }
        }
        val ready = when (readiness) {
            RuntimeSurfaceReadiness.Buffering,
            RuntimeSurfaceReadiness.Closed,
            -> false
            RuntimeSurfaceReadiness.Draining -> drainBufferedSurfaceStimuli(entry)
            RuntimeSurfaceReadiness.Live -> true
        }
        if (!ready) return false
        val surfaceId = synchronized(lock) {
            byPeer[entry.peerId]?.takeIf {
                it === entry &&
                    !closed &&
                    !it.removed &&
                    !it.surfaceCleanupReserved &&
                    !it.closeAdmitted &&
                    it.surfaceReadiness == RuntimeSurfaceReadiness.Live
            }?.surfaceId
        } ?: return false
        return synchronousInteractionSink(surfaceId, event, APPKIT_HANDLER_INTERACTIONS, invokeNative)
    }

    private fun dispatchSynchronousDrop(
        entry: PeerEntry,
        source: DropTransferSource,
        position: LogicalPoint,
    ): DropOfferId? {
        val readiness = synchronized(lock) {
            when {
                closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted ->
                    RuntimeSurfaceReadiness.Closed

                else -> entry.surfaceReadiness
            }
        }
        val ready = when (readiness) {
            RuntimeSurfaceReadiness.Draining -> drainBufferedSurfaceStimuli(entry)
            RuntimeSurfaceReadiness.Live -> true
            RuntimeSurfaceReadiness.Buffering,
            RuntimeSurfaceReadiness.Closed,
            -> false
        }
        if (!ready) {
            source.close()
            return null
        }
        val surfaceId = synchronized(lock) {
            byPeer[entry.peerId]?.takeIf {
                it === entry &&
                    !closed &&
                    !it.removed &&
                    !it.surfaceCleanupReserved &&
                    !it.closeAdmitted &&
                    it.surfaceReadiness == RuntimeSurfaceReadiness.Live
            }?.surfaceId
        }
        if (surfaceId == null) {
            source.close()
            return null
        }
        return synchronousDropSink(surfaceId, source, position)
    }

    private fun acceptStimulus(stimulus: AppKitWindowStimulus) {
        val entry = synchronized(lock) {
            byPeer[stimulus.peerId]?.takeUnless(PeerEntry::removed)
        } ?: return
        when (stimulus) {
            is AppKitWindowStimulus.CloseRequested -> {
                val pending = synchronized(lock) {
                    entry.closeRequestPending && !entry.closeAdmitted
                }
                if (pending) entry.command.closeRequested()
            }

            is AppKitWindowStimulus.NativeClosed -> {
                synchronized(lock) { entry.surfaceCleanupReserved = true }
                revokeCaptureSurface(entry)
                revokeInputObservationForCleanup(entry)
                entry.peer?.markNativeClosed()
                issueNativeTerminal(entry)
                scheduleCleanup(entry)
            }

            is AppKitWindowStimulus.GeometryChanged -> {
                val fresh = synchronized(lock) {
                    stimulus.generation > entry.managedGeometryGeneration
                }
                if (fresh) geometryStimulusSink(entry.command.windowId, stimulus.snapshot)
            }

            is AppKitWindowStimulus.FullscreenCallback -> acceptFullscreenCallback(entry, stimulus.callback)
        }
    }

    private fun applyWindowMutation(pending: PendingWindowMutationCommand) {
        val admission = synchronized(lock) {
            when {
                pending.nativeCommitPrevented || mutationCommands[pending.command.operationId] !== pending ->
                    WindowMutationCommandAdmission.Cancelled

                closed || pending.entry.removed || pending.entry.closeAdmitted -> {
                    mutationCommands.remove(pending.command.operationId, pending)
                    if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
                    WindowMutationCommandAdmission.Rejected
                }

                pending.entry.peer == null -> {
                    mutationCommands.remove(pending.command.operationId, pending)
                    if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
                    WindowMutationCommandAdmission.Rejected
                }

                pending.deferOrdinaryBehindFullscreenTransitionLocked() ->
                    WindowMutationCommandAdmission.Deferred

                else -> WindowMutationCommandAdmission.Ready(checkNotNull(pending.entry.peer))
            }
        }
        when (admission) {
            WindowMutationCommandAdmission.Cancelled -> {
                synchronized(lock) {
                    if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
                    if (mutationCommands[pending.command.operationId] === pending) {
                        mutationCommands.remove(pending.command.operationId)
                    }
                }
                return
            }
            WindowMutationCommandAdmission.Deferred -> return
            WindowMutationCommandAdmission.Rejected -> {
                pending.command.rejected(IllegalStateException("AppKit window mutation command closed before native commit"))
                return
            }

            is WindowMutationCommandAdmission.Ready -> Unit
        }
        val fullscreen = (pending.command.update.fullscreen as? PropertyChange.Set)?.value
        if (fullscreen == FullscreenMode.Borderless || fullscreen == FullscreenMode.Windowed) {
            applyFullscreenMutation(pending, admission.peer, fullscreen)
            return
        }
        val expectedRevision = pending.command.expectedRevision
        val currentRevision = expectedRevision?.let {
            windowState(pending.command.windowId)?.revision
        }
        if (expectedRevision != null && currentRevision != null && expectedRevision != currentRevision) {
            val fail = synchronized(lock) {
                pending.claimExpectedRevisionFailureLocked()
            }
            if (fail) {
                pending.command.failed(
                    KadreFailure.StaleRevision(expectedRevision.value, currentRevision.value),
                )
            }
            return
        }
        val mutation = try {
            admission.peer.updateWindow(pending.command.toMutationTarget(), pending)
        } catch (cause: Throwable) {
            val reject = synchronized(lock) {
                mutationCommands.remove(pending.command.operationId, pending) && !pending.nativeCommitPrevented
            }
            if (reject) pending.command.rejected(cause)
            return
        }
        if (mutation == null) {
            val reject = synchronized(lock) {
                if (pending.isDeferredBehindFullscreenTransitionLocked()) {
                    false
                } else {
                    mutationCommands.remove(pending.command.operationId, pending) && !pending.nativeCommitPrevented
                }
            }
            if (reject) {
                pending.command.rejected(IllegalStateException("AppKit window mutation peer closed before commit"))
            }
            return
        }
        synchronized(lock) {
            mutationCommands.remove(pending.command.operationId, pending)
            pending.entry.managedGeometryGeneration = maxOf(
                pending.entry.managedGeometryGeneration,
                mutation.generation,
            )
        }
        val current = windowState(pending.command.windowId)
        if (current == null) {
            pending.command.rejected(IllegalStateException("AppKit window runtime is unavailable"))
            return
        }
        val effective = mutation.snapshot.withMutationFrom(current)
        val failure = mutation.failure
        if (failure == null) {
            val rejectedTransparency = pending.command.rejectedMutationFields(
                mutation.snapshot,
                platformFailure("window-update-rejected"),
            ).filter { it.field == WindowProperty.Transparency }
            if (rejectedTransparency.isEmpty()) {
                pending.command.applied(effective)
            } else {
                pending.command.partiallyApplied(effective, rejectedTransparency)
            }
            return
        }
        reportFailure(failure)
        val rejected = pending.command.rejectedMutationFields(
            mutation.snapshot,
            platformFailure("window-update-rejected"),
            forcedFields = mutation.failureFields,
        )
        if (rejected.isEmpty()) {
            pending.command.applied(effective)
        } else {
            pending.command.partiallyApplied(effective, rejected)
        }
    }

    private fun applyFullscreenMutation(
        pending: PendingWindowMutationCommand,
        peer: AppKitWindowPeer,
        target: FullscreenMode,
    ) {
        peer.beginFullscreenToggleArbitration()
        if (!pending.beginFullscreenCommitArbitration()) {
            synchronized(lock) {
                if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
                if (mutationCommands[pending.command.operationId] === pending) {
                    mutationCommands.remove(pending.command.operationId)
                }
            }
            return
        }
        val toggled = try {
            peer.toggleFullscreen(
                AppKitWindowFullscreenTarget(target),
                pending,
                arbitrationAlreadyStarted = true,
            )
        } catch (failure: Throwable) {
            commands.submitFollowUp {
                finishFullscreenSelectorInvocation(
                    pending.entry,
                    pending,
                    peer,
                    target,
                    fullscreenFailure("selector-threw"),
                )
            }
            return
        }
        if (toggled == true) {
            commands.submitFollowUp {
                finishFullscreenSelectorInvocation(pending.entry, pending, peer, target, selectorFailure = null)
            }
            return
        }
        if (pending.nativeCommitPrevented || peer.fullscreenWillObservedSinceToggle()) return
        val reject = synchronized(lock) {
            if (pending.entry.fullscreenPending === pending) pending.entry.fullscreenPending = null
            if (mutationCommands[pending.command.operationId] === pending) {
                mutationCommands.remove(pending.command.operationId)
                true
            } else {
                false
            }
        }
        if (reject) {
            pending.command.rejected(IllegalStateException("AppKit fullscreen peer closed before native commit"))
        }
    }

    private fun finishFullscreenSelectorInvocation(
        entry: PeerEntry,
        pending: PendingWindowMutationCommand,
        peer: AppKitWindowPeer,
        target: FullscreenMode,
        selectorFailure: KadreFailure?,
    ) {
        val stillPending = synchronized(lock) {
            entry.fullscreenPending === pending &&
                mutationCommands[pending.command.operationId] === pending
        }
        val terminalSubmitted = if (
            selectorFailure != null &&
            stillPending &&
            !peer.fullscreenWillObservedSinceToggle()
        ) {
            completeSelectorFailure(entry, pending, target)
        } else {
            false
        }
        pending.command.fullscreenSelectorReturned(
            if (terminalSubmitted) null else selectorFailure,
        )
    }

    private fun acceptFullscreenCallback(entry: PeerEntry, callback: AppKitFullscreenCallback) {
        val target = when (callback) {
            AppKitFullscreenCallback.WillEnter,
            AppKitFullscreenCallback.DidEnter,
            AppKitFullscreenCallback.DidFailEnter,
            -> FullscreenMode.Borderless
            AppKitFullscreenCallback.WillExit,
            AppKitFullscreenCallback.DidExit,
            AppKitFullscreenCallback.DidFailExit,
            -> FullscreenMode.Windowed
        }
        val terminalKind = when (callback) {
            AppKitFullscreenCallback.DidEnter,
            AppKitFullscreenCallback.DidExit,
            -> AppKitFullscreenTerminalKind.Did
            AppKitFullscreenCallback.DidFailEnter,
            AppKitFullscreenCallback.DidFailExit,
            -> AppKitFullscreenTerminalKind.DidFail
            AppKitFullscreenCallback.WillEnter,
            AppKitFullscreenCallback.WillExit,
            -> null
        }
        val correlated = synchronized(lock) {
            if (terminalKind == null) {
                entry.fullscreenTerminalTombstone = null
                check(entry.pendingExternalFullscreenWills > 0) {
                    "AppKit fullscreen Will claim is missing"
                }
                entry.pendingExternalFullscreenWills -= 1
            } else {
                if (entry.fullscreenTerminalTombstone?.matches(target, terminalKind) == true) return
                entry.fullscreenTerminalTombstone = AppKitFullscreenTerminalTombstone(target, terminalKind)
            }
            val pending = entry.fullscreenPending ?: return@synchronized null
            if (pending.nativeCommitStarted) {
                if (terminalKind == null) pending.observeFullscreenWillLocked(target)
                pending
            } else {
                if (
                    callback != AppKitFullscreenCallback.DidFailEnter &&
                    callback != AppKitFullscreenCallback.DidFailExit
                ) {
                    pending.claimExternalFullscreenBeforeCommitLocked()
                    if (mutationCommands[pending.command.operationId] === pending) {
                        mutationCommands.remove(pending.command.operationId)
                    }
                    if (entry.fullscreenPending === pending) entry.fullscreenPending = null
                }
                null
            }
        }
        when (callback) {
            AppKitFullscreenCallback.WillEnter,
            AppKitFullscreenCallback.WillExit,
            -> if (correlated != null) {
                correlated.command.fullscreenWill(target)
            } else {
                fullscreenObservationSink.accept(
                    entry.command.windowId,
                    RuntimeFullscreenObservation.Will(target),
                )
            }

            AppKitFullscreenCallback.DidEnter,
            AppKitFullscreenCallback.DidExit,
            -> completeFullscreen(entry, correlated, target)

            AppKitFullscreenCallback.DidFailEnter,
            AppKitFullscreenCallback.DidFailExit,
            -> {
                if (correlated != null) {
                    completeFullscreenFailure(entry, correlated, target)
                } else {
                    fullscreenObservationSink.accept(
                        entry.command.windowId,
                        RuntimeFullscreenObservation.DidFail(target),
                    )
                }
            }
        }
        if (
            callback == AppKitFullscreenCallback.DidEnter ||
            callback == AppKitFullscreenCallback.DidExit ||
            callback == AppKitFullscreenCallback.DidFailEnter ||
            callback == AppKitFullscreenCallback.DidFailExit
        ) {
            releaseMutationsHeldBehindFullscreenTransition(entry)
        }
    }

    private fun releaseMutationsHeldBehindFullscreenTransition(entry: PeerEntry) {
        val held = synchronized(lock) {
            if (entry.pendingExternalFullscreenWills > 0 || entry.nativeCloseScheduled) {
                return@synchronized emptyList()
            }
            entry.fullscreenTransitionGateActive = false
            entry.mutationsHeldBehindFullscreenTransition.toList().also { commands ->
                entry.mutationsHeldBehindFullscreenTransition.clear()
                commands.forEach(PendingWindowMutationCommand::releaseFullscreenDeferralLocked)
            }
        }
        held.forEach { pending ->
            if (!commands.submitFollowUp { applyWindowMutation(pending) }) {
                val reject = synchronized(lock) {
                    pending.removeFullscreenDeferralLocked()
                    mutationCommands.remove(pending.command.operationId, pending) &&
                        !pending.nativeCommitPrevented
                }
                if (reject) {
                    pending.command.rejected(
                        IllegalStateException("AppKit window mutation queue closed during fullscreen deferral"),
                    )
                }
            }
        }
    }

    private fun completeFullscreen(
        entry: PeerEntry,
        pending: PendingWindowMutationCommand?,
        target: FullscreenMode,
    ) {
        val peer = synchronized(lock) { entry.peer } ?: return
        val terminalResolvesPending = pending?.let {
            synchronized(lock) { it.resolvesFullscreenTerminalLocked(target) }
        } ?: false
        val desiredLevel = pending?.fullscreenDesiredLevel
            ?: fullscreenObservationSink.desiredLevel(entry.command.windowId)
            ?: return
        val completion = try {
            peer.completeFullscreen(desiredLevel)
        } catch (failure: Throwable) {
            if (pending != null && terminalResolvesPending) {
                finishFullscreenPending(entry, pending)
                pending.command.failed(
                    fullscreenFailure("level-readback-failed"),
                    diagnosticCause = failure,
                )
            } else {
                reportFullscreenTerminalFailure("level-readback-failed", failure)
            }
            scheduleNativeClose(entry)
            return
        }
        val snapshot = completion.snapshot
        val current = windowState(entry.command.windowId) ?: return
        val effective = snapshot.withMutationFrom(current).copy(fullscreen = target)
        if (pending != null) {
            if (terminalResolvesPending) finishFullscreenPending(entry, pending)
            val requestedTarget = (pending.command.update.fullscreen as? PropertyChange.Set)?.value
            if (target != requestedTarget) {
                pending.command.fullscreenDid(effective)
                if (completion.restoreFailure != null || snapshot.level != desiredLevel) {
                    reportFullscreenTerminalFailure("level-restore-failed", completion.restoreFailure)
                }
            } else if (completion.restoreFailure == null && snapshot.level == desiredLevel) {
                pending.command.fullscreenDid(effective)
            } else {
                pending.command.committedFailure(
                    effectiveState = effective,
                    publicationOperationId = pending.command.operationId,
                    failure = fullscreenFailure("level-restore-failed"),
                    diagnosticCause = completion.restoreFailure,
                )
            }
        } else {
            fullscreenObservationSink.accept(
                entry.command.windowId,
                RuntimeFullscreenObservation.Did(effective),
            )
            if (completion.restoreFailure != null || snapshot.level != desiredLevel) {
                reportFullscreenTerminalFailure("level-restore-failed", completion.restoreFailure)
            }
        }
    }

    private fun completeFullscreenFailure(
        entry: PeerEntry,
        pending: PendingWindowMutationCommand,
        target: FullscreenMode,
    ) {
        val terminalResolvesPending = synchronized(lock) {
            pending.resolvesFullscreenTerminalLocked(target)
        }
        val effective = readFullscreenFailureState(entry, pending, terminalResolvesPending) ?: return
        if (terminalResolvesPending) finishFullscreenPending(entry, pending)
        pending.command.fullscreenDidFail(target, effective)
    }

    private fun completeSelectorFailure(
        entry: PeerEntry,
        pending: PendingWindowMutationCommand,
        target: FullscreenMode,
    ): Boolean {
        val effective = readFullscreenFailureState(
            entry,
            pending,
            terminalResolvesPending = true,
        ) ?: return false
        finishFullscreenPending(entry, pending)
        pending.command.fullscreenDidFail(
            target = target,
            effectiveState = effective,
            terminalFailure = fullscreenFailure("selector-threw"),
        )
        return true
    }

    private fun readFullscreenFailureState(
        entry: PeerEntry,
        pending: PendingWindowMutationCommand,
        terminalResolvesPending: Boolean,
    ): WindowState? {
        val peer = synchronized(lock) { entry.peer } ?: return null
        val desiredLevel = pending.fullscreenDesiredLevel
        val completion = try {
            peer.completeFullscreen(desiredLevel)
        } catch (failure: Throwable) {
            if (terminalResolvesPending) {
                finishFullscreenPending(entry, pending)
                pending.command.failed(
                    fullscreenFailure("level-readback-failed"),
                    diagnosticCause = failure,
                )
            } else {
                reportFullscreenTerminalFailure("level-readback-failed", failure)
            }
            scheduleNativeClose(entry)
            return null
        }
        val snapshot = completion.snapshot
        val current = windowState(entry.command.windowId) ?: return null
        return snapshot.withMutationFrom(current)
    }

    private fun finishFullscreenPending(entry: PeerEntry, pending: PendingWindowMutationCommand) {
        synchronized(lock) {
            if (entry.fullscreenPending === pending) entry.fullscreenPending = null
            mutationCommands.remove(pending.command.operationId, pending)
        }
    }

    private fun scheduleNativeClose(entry: PeerEntry) {
        val submit = synchronized(lock) {
            if (entry.removed || entry.nativeCloseScheduled || entry.nativeTerminalIssued) {
                false
            } else {
                entry.nativeCloseScheduled = true
                true
            }
        }
        if (submit) commands.submitFollowUp { performNativeClose(entry) }
    }

    private fun performNativeClose(entry: PeerEntry) {
        val (peer, presentation) = synchronized(lock) {
            if (entry.removed || entry.nativeTerminalIssued) return
            entry.peer to entry.exclusivePresentation
        }
        val failures = mutableListOf<Throwable>()
        try {
            peer?.revokeInputObservationForCleanup()
        } catch (cause: Exception) {
            failures += cause
        } catch (cause: LinkageError) {
            failures += cause
        }
        try {
            when (val close = closeExclusivePresentation(presentation)) {
                is ExclusivePresentationCloseAttempt.Terminal -> {
                    failures += close.failures
                    clearExclusivePresentation(entry, presentation)
                    peer?.commitNativeClose()
                }
                is ExclusivePresentationCloseAttempt.Incomplete -> failures += close.failures
                ExclusivePresentationCloseAttempt.Absent -> peer?.commitNativeClose()
            }
        } catch (cause: Exception) {
            failures += cause
        } catch (cause: LinkageError) {
            failures += cause
        }
        failures.forEach(::reportFailure)
        issueNativeTerminal(entry)
        scheduleCleanup(entry, retryAfterExhaustion = true)
    }

    private fun revokeInputObservationForCleanup(entry: PeerEntry) {
        try {
            entry.peer?.revokeInputObservationForCleanup()
        } catch (cause: Exception) {
            reportFailure(cause)
        } catch (cause: LinkageError) {
            reportFailure(cause)
        }
    }

    private suspend fun <R> withDesktopHandle(
        entry: PeerEntry,
        block: (RuntimeDesktopNativeWindowHandle) -> R,
    ): org.graphiks.kadre.diagnostics.KadreResult<R> = suspendCancellableCoroutine { continuation ->
        val admission = HandleLeaseAdmission()
        continuation.invokeOnCancellation { admission.cancel() }
        val submitted = synchronized(lock) {
            if (closed || entry.removed || entry.closeAdmitted || entry.peer == null) {
                false
            } else {
                commands.submit {
                    val peer = synchronized(lock) { entry.peer }
                    if (peer == null) {
                        if (continuation.isActive) {
                            continuation.resume(closedHandleFailure()) { _, _, _ -> }
                        }
                        return@submit
                    }
                    try {
                        val result = peer.withDesktopHandle(
                            admitCallback = {
                                synchronized(lock) {
                                    !closed && !entry.removed && !entry.closeAdmitted && admission.admit()
                                }
                            },
                            block = block,
                        )
                        if (result == null) {
                            if (continuation.isActive) {
                                continuation.resume(closedHandleFailure()) { _, _, _ -> }
                            }
                        } else {
                            if (continuation.isActive) continuation.resume(result) { _, _, _ -> }
                        }
                    } catch (cause: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(cause)
                    }
                }
            }
        }
        if (!submitted) {
            continuation.resume(closedHandleFailure()) { _, _, _ -> }
        }
    }

    private fun <R> closedHandleFailure(): org.graphiks.kadre.diagnostics.KadreResult<R> =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(
            KadreFailure.Closed(KadreResourceKind.Window),
        )

    private fun rejectPreparation(
        entry: PeerEntry,
        cause: Throwable,
    ) {
        val cancelled = synchronized(lock) {
            entry.cleanupFinished = true
            entry.cancellationRequested
        }
        reportFailure(cause)
        if (cancelled) {
            issueNativeTerminal(entry)
        } else {
            entry.command.fail(platformFailure("open-exception"))
        }
        synchronized(lock) { removeEntryLocked(entry) }
    }

    /**
     * Publishes an identity only after AppKit has presented the peer and immediately before the
     * runtime can hand its surface to application code. Failure to obtain this optional capture
     * identity never compromises ordinary window ownership.
     */
    private fun registerCaptureSurface(entry: PeerEntry, peer: AppKitWindowPeer) {
        val registry = captureSurfaceRegistry ?: return
        val windowNumber = try {
            peer.captureWindowNumber()
        } catch (cause: Exception) {
            reportFailure(cause)
            null
        } catch (cause: LinkageError) {
            reportFailure(cause)
            null
        } ?: return
        val registration = try {
            registry.register(entry.surfaceId, windowNumber)
        } catch (cause: Exception) {
            reportFailure(cause)
            return
        } catch (cause: LinkageError) {
            reportFailure(cause)
            return
        }
        val retained = synchronized(lock) {
            if (closed || entry.removed || entry.surfaceCleanupReserved || entry.closeAdmitted) {
                false
            } else {
                check(entry.captureSurfaceRegistration == null) {
                    "AppKit capture surface registration is already installed"
                }
                entry.captureSurfaceRegistration = registration
                true
            }
        }
        if (!retained) registration.close()
    }

    /** Withdraws future surface capture admissions before native peer teardown begins. */
    private fun revokeCaptureSurface(entry: PeerEntry) {
        val registration = synchronized(lock) {
            entry.captureSurfaceRegistration.also { entry.captureSurfaceRegistration = null }
        }
        registration?.close()
    }

    private fun scheduleCleanup(
        entry: PeerEntry,
        retryAfterExhaustion: Boolean = false,
    ) {
        val (submit, registration) = synchronized(lock) {
            if (
                entry.removed ||
                entry.cleanupScheduled ||
                entry.cleanupFinished ||
                (entry.cleanupRetryExhausted && !retryAfterExhaustion)
            ) {
                false to null
            } else {
                if (retryAfterExhaustion) entry.cleanupRetryExhausted = false
                entry.surfaceCleanupReserved = true
                entry.cleanupScheduled = true
                entry.cleanupRetrySubmitted = false
                true to entry.captureSurfaceRegistration.also { entry.captureSurfaceRegistration = null }
            }
        }
        registration?.close()
        if (submit) commands.submitFollowUp { performCleanup(entry) }
    }

    private fun performCleanup(entry: PeerEntry) {
        val (peer, presentation) = synchronized(lock) {
            if (entry.removed && entry.cleanupFinished) return
            entry.peer to entry.exclusivePresentation
        }
        val failures = mutableListOf<Throwable>()
        var retryPresentationClose = false
        try {
            when (val close = closeExclusivePresentation(presentation)) {
                is ExclusivePresentationCloseAttempt.Terminal -> {
                    failures += close.failures
                    clearExclusivePresentation(entry, presentation)
                    peer?.close()
                }
                is ExclusivePresentationCloseAttempt.Incomplete -> {
                    failures += close.failures
                    retryPresentationClose = true
                }
                ExclusivePresentationCloseAttempt.Absent -> peer?.close()
            }
        } catch (cause: Exception) {
            failures += cause
        } catch (cause: LinkageError) {
            failures += cause
        }
        failures.forEach(::reportFailure)
        if (retryPresentationClose) {
            val retry = synchronized(lock) {
                if (entry.removed || entry.cleanupFinished) {
                    entry.cleanupScheduled = false
                    false
                } else if (entry.cleanupRetrySubmitted) {
                    entry.cleanupScheduled = false
                    entry.cleanupRetryExhausted = true
                    false
                } else {
                    entry.cleanupRetrySubmitted = true
                    true
                }
            }
            if (retry && commands.submitFollowUp { performCleanup(entry) }) return
            synchronized(lock) { entry.cleanupScheduled = false }
            return
        }
        val failure = failures.firstOrNull()
        val completion = synchronized(lock) {
            entry.peer = null
            entry.cleanupFinished = true
            entry.cleanupCompletion
        }
        when (completion) {
            CleanupCompletion.PendingCancellation -> if (failure == null) {
                entry.command.fail(CANCELLATION_COMPLETION)
            } else {
                issueNativeTerminal(entry)
            }

            CleanupCompletion.ProgrammaticClose -> issueNativeTerminal(entry)
            CleanupCompletion.None -> Unit
        }
        val heldMutations = synchronized(lock) { removeEntryLocked(entry) }
        heldMutations.forEach { pending ->
            pending.command.failed(KadreFailure.Closed(KadreResourceKind.Window))
        }
    }

    private fun clearExclusivePresentation(entry: PeerEntry?, presentation: AppKitExclusivePresentationLease?) {
        if (entry == null || presentation == null) return
        synchronized(lock) {
            if (entry.exclusivePresentation === presentation) entry.exclusivePresentation = null
        }
    }

    private fun closeExclusivePresentation(
        presentation: AppKitExclusivePresentationLease?,
    ): ExclusivePresentationCloseAttempt {
        if (presentation == null) return ExclusivePresentationCloseAttempt.Absent
        val close: AppKitExclusivePresentationCloseResult = try {
            nativePort.onMainThread(presentation::close)
        } catch (cause: Exception) {
            return ExclusivePresentationCloseAttempt.Incomplete(listOf(cause))
        } catch (cause: LinkageError) {
            return ExclusivePresentationCloseAttempt.Incomplete(listOf(cause))
        }
        val failures = close.result.failures()
        return when (close) {
            is AppKitExclusivePresentationCloseResult.Terminal -> ExclusivePresentationCloseAttempt.Terminal(failures)
            is AppKitExclusivePresentationCloseResult.Incomplete -> ExclusivePresentationCloseAttempt.Incomplete(failures)
        }
    }

    private fun presentationCloseFailure(
        close: ExclusivePresentationCloseAttempt.Incomplete,
    ): KadreFailure.PlatformFailure =
        (close.failures.firstOrNull() as? KadreException)
            ?.failure as? KadreFailure.PlatformFailure
            ?: platformFailure("presentation-close-exception")

    private fun presentationCloseDiagnostics(
        close: ExclusivePresentationCloseAttempt.Incomplete,
    ): List<KadreFailure.PlatformFailure> = close.failures.drop(1)
        .mapNotNull { (it as? KadreException)?.failure as? KadreFailure.PlatformFailure }

    private fun AppKitExclusivePresentationResult.failures(): List<Throwable> = when (this) {
        AppKitExclusivePresentationResult.Readback -> emptyList()
        is AppKitExclusivePresentationResult.Failed -> buildList {
            add(KadreException(failure))
            diagnostics.filter { it != failure }.forEach { add(KadreException(it)) }
        }
    }

    private sealed interface ExclusivePresentationCloseAttempt {
        data object Absent : ExclusivePresentationCloseAttempt

        data class Terminal(
            val failures: List<Throwable>,
        ) : ExclusivePresentationCloseAttempt

        data class Incomplete(
            val failures: List<Throwable>,
        ) : ExclusivePresentationCloseAttempt
    }

    private fun issueNativeTerminal(entry: PeerEntry) {
        val issue = synchronized(lock) {
            if (entry.nativeTerminalIssued) {
                false
            } else {
                entry.nativeTerminalIssued = true
                true
            }
        }
        if (issue) entry.command.nativeClosed()
    }

    private fun removeEntryLocked(entry: PeerEntry): List<PendingWindowMutationCommand> {
        entry.removed = true
        entry.captureSurfaceRegistration?.close()
        entry.captureSurfaceRegistration = null
        entry.surfaceReadiness = RuntimeSurfaceReadiness.Closed
        entry.surfaceDrainOwner = null
        entry.bufferedSurfaceStimuli.clear()
        entry.bufferedGeometryStimuli.clear()
        entry.bufferedFullscreenStimuli.clear()
        entry.fullscreenTransitionGateActive = false
        entry.pendingExternalFullscreenWills = 0
        val heldMutations = entry.mutationsHeldBehindFullscreenTransition.toList()
        mutationCommands.values.filter { pending -> pending.entry === entry }.forEach { pending ->
            pending.cancelFullscreenDeferralForTeardownLocked()
            mutationCommands.remove(pending.command.operationId, pending)
        }
        entry.mutationsHeldBehindFullscreenTransition.clear()
        entry.fullscreenPending = null
        if (byRequest[entry.command.requestId] === entry) byRequest.remove(entry.command.requestId)
        if (byPeer[entry.peerId] === entry) byPeer.remove(entry.peerId)
        if (byWindow[entry.command.windowId] === entry) byWindow.remove(entry.command.windowId)
        if (bySurface[entry.surfaceId] === entry) bySurface.remove(entry.surfaceId)
        return heldMutations
    }

    private fun reportFailure(cause: Throwable) {
        try {
            failureReporter.report(cause)
        } catch (_: Exception) {
            // Diagnostics cannot destabilise AppKit ownership cleanup.
        } catch (_: LinkageError) {
            // Diagnostics cannot destabilise AppKit ownership cleanup.
        }
    }

    private fun reportFullscreenTerminalFailure(code: String, cause: Throwable?) {
        val diagnostic = KadreException(fullscreenFailure(code))
        cause?.let(diagnostic::addSuppressed)
        reportFailure(diagnostic)
    }

    private fun platformFailure(code: String): KadreFailure.PlatformFailure =
        KadreFailure.PlatformFailure(KadrePlatform.AppKit, "appkit-window", code)

    private fun closedSurfaceFailure(): org.graphiks.kadre.diagnostics.KadreResult<Unit> =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(
            KadreFailure.Closed(KadreResourceKind.Surface),
        )

    private inner class PeerEntry(
        val command: WindowOpenCommand,
        val peerId: AppKitWindowPeerId,
    ) {
        val surfaceId: SurfaceId = command.surfaceId
        var peer: AppKitWindowPeer? = null
        var exclusivePresentation: AppKitExclusivePresentationLease? = null
        var cancellationRequested: Boolean = false
        var commitIssued: Boolean = false
        var surfaceReadiness: RuntimeSurfaceReadiness = RuntimeSurfaceReadiness.Buffering
        var surfaceDrainOwner: Thread? = null
        val bufferedSurfaceStimuli = ArrayDeque<AppKitSurfaceStimulus>()
        var runtimeGeometryReady: Boolean = false
        var managedGeometryGeneration: Long = 0L
        val bufferedGeometryStimuli = ArrayDeque<AppKitWindowStimulus.GeometryChanged>()
        var runtimeWindowReady: Boolean = false
        val bufferedFullscreenStimuli = ArrayDeque<AppKitWindowStimulus.FullscreenCallback>()
        var pendingExternalFullscreenWills: Int = 0
        var fullscreenTransitionGateActive: Boolean = false
        val mutationsHeldBehindFullscreenTransition = ArrayDeque<PendingWindowMutationCommand>()
        var fullscreenPending: PendingWindowMutationCommand? = null
        var fullscreenTerminalTombstone: AppKitFullscreenTerminalTombstone? = null
        var cleanupScheduled: Boolean = false
        var cleanupRetrySubmitted: Boolean = false
        var cleanupRetryExhausted: Boolean = false
        var cleanupFinished: Boolean = false
        var cleanupCompletion: CleanupCompletion = CleanupCompletion.None
        var nativeTerminalIssued: Boolean = false
        var nativeCloseScheduled: Boolean = false
        var closeRequestPending: Boolean = false
        var closeAdmitted: Boolean = false
        var surfaceCleanupReserved: Boolean = false
        var captureSurfaceRegistration: AutoCloseable? = null
        var removed: Boolean = false
        val owner: WindowPeerOwner = object : WindowPeerOwner, RuntimeDesktopWindowHandleAccess {
            override fun close() {
                scheduleCleanup(this@PeerEntry)
            }

            override suspend fun <R> withDesktopHandle(
                block: (RuntimeDesktopNativeWindowHandle) -> R,
            ): org.graphiks.kadre.diagnostics.KadreResult<R> =
                this@AppKitWindowCommandPort.withDesktopHandle(this@PeerEntry, block)
        }
    }

    private enum class PreparationAction {
        Commit,
        Cancel,
        Cleanup,
    }

    private enum class RuntimeSurfaceReadiness {
        Buffering,
        Draining,
        Live,
        Closed,
    }

    private enum class CleanupCompletion {
        None,
        PendingCancellation,
        ProgrammaticClose,
    }

    private enum class AppKitFullscreenTerminalKind {
        Did,
        DidFail,
    }

    private data class AppKitFullscreenTerminalTombstone(
        val target: FullscreenMode,
        val kind: AppKitFullscreenTerminalKind,
    ) {
        fun matches(candidate: FullscreenMode, candidateKind: AppKitFullscreenTerminalKind): Boolean =
            target == candidate && kind == candidateKind
    }

    private class HandleLeaseAdmission {
        private val state = AtomicReference(HandleLeaseState.Queued)

        fun cancel() {
            state.compareAndSet(HandleLeaseState.Queued, HandleLeaseState.Cancelled)
        }

        fun admit(): Boolean = state.compareAndSet(HandleLeaseState.Queued, HandleLeaseState.Admitted)
    }

    private inner class PendingWindowMutationCommand(
        val entry: PeerEntry,
        val command: WindowUpdateCommand,
        val fullscreenDesiredLevel: WindowLevel = command.desiredLevel,
    ) : AppKitWindowMutationCommit {
        private var commitState: WindowMutationCommitState = WindowMutationCommitState.Queued
        private var deferredBehindFullscreenTransition: Boolean = false
        private var fullscreenConflictTarget: FullscreenMode? = null

        val nativeCommitPrevented: Boolean
            get() = synchronized(lock) {
                commitState == WindowMutationCommitState.Cancelled ||
                    commitState == WindowMutationCommitState.ExternalClaimed
            }

        val nativeCommitStarted: Boolean
            get() = synchronized(lock) { commitState == WindowMutationCommitState.Committed }

        override val started: Boolean
            get() = nativeCommitStarted

        fun beginFullscreenCommitArbitration(): Boolean = synchronized(lock) {
            when {
                commitState == WindowMutationCommitState.Committed -> true
                commitState == WindowMutationCommitState.Cancelled ||
                    commitState == WindowMutationCommitState.ExternalClaimed -> false
                mutationCommands[command.operationId] !== this || entry.fullscreenPending !== this -> {
                    commitState = WindowMutationCommitState.Cancelled
                    false
                }
                closed || entry.removed || entry.closeAdmitted || entry.peer == null -> {
                    commitState = WindowMutationCommitState.Cancelled
                    false
                }
                else -> {
                    check(commitState == WindowMutationCommitState.Queued) {
                        "AppKit fullscreen commit arbitration is already in progress"
                    }
                    commitState = WindowMutationCommitState.Arbitrating
                    true
                }
            }
        }

        fun claimCallerCancellationBeforeCommitLocked(): Boolean = when (commitState) {
            WindowMutationCommitState.Committed,
            WindowMutationCommitState.ExternalClaimed,
            -> false
            WindowMutationCommitState.Cancelled -> true
            WindowMutationCommitState.Queued,
            WindowMutationCommitState.Arbitrating,
            -> {
                commitState = WindowMutationCommitState.Cancelled
                true
            }
        }

        fun claimExternalFullscreenBeforeCommitLocked(): Boolean = when (commitState) {
            WindowMutationCommitState.Committed,
            WindowMutationCommitState.Cancelled,
            -> false
            WindowMutationCommitState.ExternalClaimed -> true
            WindowMutationCommitState.Queued,
            WindowMutationCommitState.Arbitrating,
            -> {
                commitState = WindowMutationCommitState.ExternalClaimed
                true
            }
        }

        fun claimExpectedRevisionFailureLocked(): Boolean {
            if (
                commitState != WindowMutationCommitState.Queued ||
                mutationCommands[command.operationId] !== this
            ) {
                return false
            }
            commitState = WindowMutationCommitState.Cancelled
            removeFullscreenDeferralLocked()
            return mutationCommands.remove(command.operationId, this)
        }

        fun observeFullscreenWillLocked(target: FullscreenMode) {
            if (target != fullscreenTarget()) fullscreenConflictTarget = target
        }

        fun resolvesFullscreenTerminalLocked(target: FullscreenMode): Boolean =
            target == fullscreenTarget() || target == fullscreenConflictTarget

        fun deferOrdinaryBehindFullscreenTransitionLocked(): Boolean {
            if (isFullscreenMutation() || !entry.fullscreenTransitionGateActive) return false
            return when (commitState) {
                WindowMutationCommitState.Queued -> {
                    if (!deferredBehindFullscreenTransition) {
                        deferredBehindFullscreenTransition = true
                        entry.mutationsHeldBehindFullscreenTransition.addLast(this)
                    }
                    true
                }
                WindowMutationCommitState.Arbitrating,
                WindowMutationCommitState.Committed,
                WindowMutationCommitState.ExternalClaimed,
                WindowMutationCommitState.Cancelled,
                -> false
            }
        }

        fun isDeferredBehindFullscreenTransitionLocked(): Boolean = deferredBehindFullscreenTransition

        fun releaseFullscreenDeferralLocked() {
            deferredBehindFullscreenTransition = false
        }

        fun removeFullscreenDeferralLocked() {
            if (!deferredBehindFullscreenTransition) return
            deferredBehindFullscreenTransition = false
            entry.mutationsHeldBehindFullscreenTransition.remove(this)
        }

        fun cancelFullscreenDeferralForTeardownLocked() {
            deferredBehindFullscreenTransition = false
            if (commitState != WindowMutationCommitState.Committed) {
                commitState = WindowMutationCommitState.Cancelled
            }
        }

        override fun beforeFirstSetter(): Boolean {
            if (!isFullscreenMutation()) {
                return synchronized(lock) {
                    when {
                        commitState == WindowMutationCommitState.Committed -> true
                        commitState == WindowMutationCommitState.Cancelled ||
                            commitState == WindowMutationCommitState.ExternalClaimed -> false
                        mutationCommands[command.operationId] !== this -> false
                        closed || entry.removed || entry.closeAdmitted || entry.peer == null -> false
                        deferOrdinaryBehindFullscreenTransitionLocked() -> false
                        else -> {
                            commitState = WindowMutationCommitState.Committed
                            true
                        }
                    }
                }
            }
            val arbitrate = synchronized(lock) {
                when {
                    commitState == WindowMutationCommitState.Committed -> return true
                    commitState == WindowMutationCommitState.Cancelled ||
                        commitState == WindowMutationCommitState.ExternalClaimed -> false
                    mutationCommands[command.operationId] !== this -> false
                    closed || entry.removed || entry.closeAdmitted || entry.peer == null -> false
                    else -> {
                        check(commitState == WindowMutationCommitState.Arbitrating) {
                            "AppKit fullscreen setter reached before commit arbitration"
                        }
                        true
                    }
                }
            }
            if (!arbitrate) return false
            val admitted = command.fullscreenSelectorInvoking()
            return synchronized(lock) {
                if (admitted) {
                    commitState = WindowMutationCommitState.Committed
                    entry.fullscreenTerminalTombstone = null
                    true
                } else {
                    if (commitState == WindowMutationCommitState.Arbitrating) {
                        commitState = WindowMutationCommitState.Cancelled
                    }
                    false
                }
            }
        }

        private fun fullscreenTarget(): FullscreenMode? =
            (command.update.fullscreen as? PropertyChange.Set)?.value

        fun isFullscreenMutation(): Boolean =
            fullscreenTarget().let { target ->
                target == FullscreenMode.Borderless || target == FullscreenMode.Windowed
            }
    }

    private enum class WindowMutationCommitState {
        Queued,
        Arbitrating,
        Committed,
        ExternalClaimed,
        Cancelled,
    }

    private sealed interface WindowMutationCommandAdmission {
        data object Cancelled : WindowMutationCommandAdmission
        data object Deferred : WindowMutationCommandAdmission
        data object Rejected : WindowMutationCommandAdmission
        data class Ready(val peer: AppKitWindowPeer) : WindowMutationCommandAdmission
    }

    private enum class HandleLeaseState {
        Queued,
        Admitted,
        Cancelled,
    }

    enum class CloseDrainMode {
        Inline,
        Asynchronous,
    }

    private companion object {
        val CANCELLATION_COMPLETION: KadreFailure = KadreFailure.TemporarilyUnavailable(retryable = false)
    }
}

/** Queues immutable text observations before they can re-enter the portable runtime. */
private class AppKitQueuedTextInputPort(
    private val delegate: TextInputPort,
    private val submitObservation: (() -> Unit) -> Boolean,
) : TextInputPort {
    override val capability = delegate.capability

    override fun open(command: TextInputOpenCommand): org.graphiks.kadre.diagnostics.KadreResult<TextInputOwner> =
        delegate.open(
            command.copy(
                onObservation = { observation ->
                    submitObservation { command.onObservation(observation) }
                },
            ),
        )

    override suspend fun updateCursor(command: TextInputCursorCommand) = delegate.updateCursor(command)

    override suspend fun updateDocument(command: TextInputDocumentCommand) = delegate.updateDocument(command)
}

private object AppKitUnavailableTextInputPort : TextInputPort {
    override val capability: Capability<Unit> = Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.TextInput))

    override fun open(command: TextInputOpenCommand): org.graphiks.kadre.diagnostics.KadreResult<TextInputOwner> =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.TextInput))

    override suspend fun updateCursor(command: TextInputCursorCommand) =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.TextInput))

    override suspend fun updateDocument(command: TextInputDocumentCommand) =
        org.graphiks.kadre.diagnostics.KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.TextInput))
}

private fun fullscreenFailure(code: String): KadreFailure.PlatformFailure =
    KadreFailure.PlatformFailure(KadrePlatform.AppKit, "fullscreen", code)

private val APPKIT_WINDOW_ATTENTION: Set<WindowAttention> = setOf(
    WindowAttention.None,
    WindowAttention.Informational,
    WindowAttention.Critical,
)

private class DeferredRuntimeFullscreenObservationSink : RuntimeFullscreenObservationSink {
    private val delegate = AtomicReference<RuntimeFullscreenObservationSink?>()

    fun install(sink: RuntimeFullscreenObservationSink) {
        check(delegate.compareAndSet(null, sink)) { "AppKit fullscreen observation sink is already installed" }
    }

    override fun accept(windowId: WindowId, observation: RuntimeFullscreenObservation): Boolean =
        checkNotNull(delegate.get()) { "AppKit fullscreen observation sink is not installed" }
            .accept(windowId, observation)

    override fun desiredLevel(windowId: WindowId): WindowLevel? =
        checkNotNull(delegate.get()) { "AppKit fullscreen observation sink is not installed" }
            .desiredLevel(windowId)
}

private fun AppKitSurfaceStimulus.toRuntime(surfaceId: SurfaceId): SurfaceStimulus = when (this) {
    is AppKitSurfaceStimulus.MetricsChanged -> SurfaceStimulus.MetricsChanged(surfaceId, metrics)
    is AppKitSurfaceStimulus.FocusChanged -> SurfaceStimulus.FocusChanged(surfaceId, focus)
    is AppKitSurfaceStimulus.VisibilityChanged -> SurfaceStimulus.VisibilityChanged(surfaceId, visibility, occlusion)
    is AppKitSurfaceStimulus.AppearanceChanged -> SurfaceStimulus.AppearanceChanged(surfaceId, appearance)
    is AppKitSurfaceStimulus.RedrawConsumed -> SurfaceStimulus.RedrawConsumed(
        surfaceId,
        SurfaceRedrawGeneration.fromNative(generation),
    )
    is AppKitSurfaceStimulus.InputObservationChanged -> SurfaceStimulus.InputObservationChanged(
        surfaceId,
        keyboardInstalled,
        pointerInstalled,
        touchInstalled,
        gestureKinds,
    )
    is AppKitSurfaceStimulus.InputObservationRevoked -> SurfaceStimulus.InputObservationChanged(
        surfaceId,
        keyboardInstalled = false,
        pointerInstalled = false,
        touchInstalled = false,
        gestureKinds = emptySet(),
    )
    is AppKitSurfaceStimulus.KeyChanged -> SurfaceStimulus.KeyChanged(
        surfaceId,
        input.physicalKey,
        input.logicalKey,
        input.location,
        input.keyState,
        input.repeat,
        input.modifiers,
    )
    is AppKitSurfaceStimulus.PointerInput -> when (val input = input) {
        is AppKitInput.PointerEntered -> SurfaceStimulus.PointerEntered(
            surfaceId,
            org.graphiks.kadre.input.PointerKind.Mouse,
            input.position,
        )
        is AppKitInput.PointerMoved -> SurfaceStimulus.PointerMoved(
            surfaceId,
            org.graphiks.kadre.input.PointerKind.Mouse,
            input.position,
            input.delta,
            input.pressure,
            null,
        )
        is AppKitInput.PointerButtonChanged -> SurfaceStimulus.PointerButtonChanged(
            surfaceId,
            org.graphiks.kadre.input.PointerKind.Mouse,
            input.button,
            input.buttonState,
            input.position,
            input.pressure,
            null,
        )
        AppKitInput.PointerLeft -> SurfaceStimulus.PointerLeft(
            surfaceId,
            org.graphiks.kadre.input.PointerKind.Mouse,
        )
        is AppKitInput.KeyChanged -> error("key input must not use a pointer stimulus")
        is AppKitInput.Scrolled -> error("scroll input must not use a pointer stimulus")
        is AppKitInput.TouchChanged -> error("touch input must not use a pointer stimulus")
        is AppKitInput.Gesture -> error("gesture input must not use a pointer stimulus")
    }
    is AppKitSurfaceStimulus.ScrollInput -> SurfaceStimulus.Scroll(
        surfaceId = surfaceId,
        delta = input.delta,
        coalescingBoundary = input.coalescingBoundary,
    )
    is AppKitSurfaceStimulus.TouchInput -> SurfaceStimulus.TouchChanged(
        surfaceId = surfaceId,
        nativeIdentity = input.nativeIdentity,
        phase = input.phase,
        position = input.position,
        pressure = input.pressure,
    )
    is AppKitSurfaceStimulus.GestureInput -> SurfaceStimulus.Gesture(
        surfaceId = surfaceId,
        kind = input.kind,
        phase = input.phase,
        delta = input.delta,
        scale = input.scale,
        rotationRadians = input.rotationRadians,
        pressure = input.pressure,
    )
    is AppKitSurfaceStimulus.DropMoved -> SurfaceStimulus.DropMoved(surfaceId, offerId, position)
    is AppKitSurfaceStimulus.DropExited -> SurfaceStimulus.DropExited(surfaceId, offerId)
    is AppKitSurfaceStimulus.DropPerformed -> SurfaceStimulus.DropPerformed(surfaceId, offerId, position)
}

private fun AppKitSurfaceSnapshot.toRuntimeSnapshot(): SurfaceInitialSnapshot = SurfaceInitialSnapshot(
    metrics = metrics,
    focus = focus,
    visibility = visibility,
    occlusion = occlusion,
    appearance = appearance,
)

private fun appKitEffectiveSpec(
    requested: WindowSpec,
    enabledWindowUpdateCapabilities: Set<WindowProperty>,
): WindowSpec = requested.copy(
    minimumSize = requested.minimumSize.takeIf {
        WindowProperty.MinimumSize in enabledWindowUpdateCapabilities
    },
    maximumSize = requested.maximumSize.takeIf {
        WindowProperty.MaximumSize in enabledWindowUpdateCapabilities
    },
    outerPosition = requested.outerPosition.takeIf {
        WindowProperty.OuterPosition in enabledWindowUpdateCapabilities
    },
    fullscreen = FullscreenMode.Windowed,
    level = requested.level.takeIf { WindowProperty.Level in enabledWindowUpdateCapabilities }
        ?: WindowLevel.Normal,
    transparent = requested.transparent,
    blurBehind = false,
    icon = null,
    contentProtection = requested.contentProtection,
).let { effective ->
    if (effective.decorations == WindowDecorations.Borderless) {
        effective.copy(systemButtons = WindowSystemButtons.None)
    } else {
        effective
    }
}

private fun WindowUpdateCommand.toMutationTarget(): AppKitWindowMutationTarget = AppKitWindowMutationTarget(
    title = update.title,
    geometry = AppKitWindowGeometryTarget(
        contentSize = update.contentSize,
        minimumSize = update.minimumSize,
        maximumSize = update.maximumSize,
        resizable = update.resizable,
        outerPosition = update.outerPosition,
    ),
    chrome = AppKitWindowChromeTarget(
        decorations = update.decorations,
        systemButtons = update.systemButtons,
    ),
    level = AppKitWindowLevelTarget(update.level),
    appearance = AppKitWindowAppearanceTarget(
        transparency = update.transparency,
    ),
)

private fun WindowUpdateCommand.rejectedMutationFields(
    snapshot: AppKitWindowMutationSnapshot,
    failure: KadreFailure,
    forcedFields: Set<WindowProperty> = emptySet(),
): List<RejectedWindowField> = buildList {
    when (val change = update.title) {
        is PropertyChange.Set -> if (snapshot.title != change.value) {
            add(RejectedWindowField(WindowProperty.Title, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.Title, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.contentSize) {
        is PropertyChange.Set -> if (snapshot.geometry.contentSize != change.value) {
            add(RejectedWindowField(WindowProperty.ContentSize, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.ContentSize, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.outerPosition) {
        is PropertyChange.Set -> if (snapshot.geometry.outerBounds?.origin != change.value) {
            add(RejectedWindowField(WindowProperty.OuterPosition, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.OuterPosition, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.minimumSize) {
        is PropertyChange.Set -> if (snapshot.geometry.minimumSize != change.value) {
            add(RejectedWindowField(WindowProperty.MinimumSize, failure))
        }
        PropertyChange.Clear -> if (snapshot.geometry.minimumSize != null) {
            add(RejectedWindowField(WindowProperty.MinimumSize, failure))
        }
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.maximumSize) {
        is PropertyChange.Set -> if (snapshot.geometry.maximumSize != change.value) {
            add(RejectedWindowField(WindowProperty.MaximumSize, failure))
        }
        PropertyChange.Clear -> if (snapshot.geometry.maximumSize != null) {
            add(RejectedWindowField(WindowProperty.MaximumSize, failure))
        }
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.resizable) {
        is PropertyChange.Set -> if (snapshot.geometry.resizable != change.value) {
            add(RejectedWindowField(WindowProperty.Resizable, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.Resizable, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.decorations) {
        is PropertyChange.Set -> if (snapshot.chrome.decorations != change.value) {
            add(RejectedWindowField(WindowProperty.Decorations, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.Decorations, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.systemButtons) {
        is PropertyChange.Set -> if (snapshot.chrome.systemButtons != change.value) {
            add(RejectedWindowField(WindowProperty.SystemButtons, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.SystemButtons, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.level) {
        is PropertyChange.Set -> if (snapshot.level != change.value) {
            add(RejectedWindowField(WindowProperty.Level, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.Level, failure))
        PropertyChange.Unchanged -> Unit
    }
    when (val change = update.transparency) {
        is PropertyChange.Set -> if (
            WindowProperty.Transparency in forcedFields ||
            snapshot.appearance.transparency != change.value
        ) {
            add(RejectedWindowField(WindowProperty.Transparency, failure))
        }
        PropertyChange.Clear -> add(RejectedWindowField(WindowProperty.Transparency, failure))
        PropertyChange.Unchanged -> Unit
    }
}

private fun AppKitWindowMutationSnapshot.withMutationFrom(
    current: WindowState,
): WindowState = current.copy(
    title = title,
    outerBounds = geometry.outerBounds,
    contentSize = geometry.contentSize,
    minimumSize = geometry.minimumSize,
    maximumSize = geometry.maximumSize,
    resizable = geometry.resizable,
    decorations = chrome.decorations,
    systemButtons = chrome.systemButtons,
    level = level,
    transparent = appearance.transparency,
    revision = current.revision,
)

private fun AppKitWindowGeometrySnapshot.withGeometryFrom(
    current: WindowState,
): WindowState = current.copy(
    outerBounds = outerBounds,
    contentSize = contentSize,
    minimumSize = minimumSize,
    maximumSize = maximumSize,
    resizable = resizable,
    revision = current.revision,
)

internal class AppKitWindowCommandQueue(
    private val reportFailure: (Throwable) -> Unit,
) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val tasks = ArrayDeque<() -> Unit>()
    private var accepting = true
    private var draining = false
    private var inlineDrain = false
    private var workerRunningTask = false
    private var stopped = false
    private val worker = Thread.ofPlatform()
        .daemon()
        .name("kadre-appkit-window-driver")
        .unstarted(::run)

    init {
        worker.start()
    }

    fun submit(task: () -> Unit): Boolean = enqueue(task, requireAccepting = true)

    fun submitFollowUp(task: () -> Unit): Boolean = enqueue(task, requireAccepting = false)

    fun beginMainThreadDrain(): Boolean = synchronized(lock) {
        accepting = false
        if (workerRunningTask) {
            lock.notifyAll()
            false
        } else {
            inlineDrain = true
            lock.notifyAll()
            true
        }
    }

    fun beginAsynchronousDrain() {
        synchronized(lock) {
            accepting = false
            lock.notifyAll()
        }
    }

    fun finishAsynchronousDrain() {
        synchronized(lock) {
            check(!inlineDrain) { "inline drain cannot be sealed asynchronously" }
            draining = true
            lock.notifyAll()
        }
    }

    fun drainInline() {
        check(Thread.currentThread() !== worker) { "worker cannot inline-drain itself" }
        while (true) {
            val task = synchronized(lock) {
                check(inlineDrain) { "inline drain was not reserved" }
                tasks.removeFirstOrNull()?.also { return@synchronized it } ?: run {
                    inlineDrain = false
                    stopped = true
                    lock.notifyAll()
                    return
                }
            }
            runTask(task)
        }
    }

    private fun enqueue(task: () -> Unit, requireAccepting: Boolean): Boolean = synchronized(lock) {
        if (stopped || (requireAccepting && !accepting)) return@synchronized false
        tasks.addLast(task)
        lock.notifyAll()
        true
    }

    private fun run() {
        try {
            while (true) {
                val task = synchronized(lock) {
                    while (!stopped && (inlineDrain || (tasks.isEmpty() && !draining))) lock.wait()
                    if (stopped) return
                    if (tasks.isEmpty()) {
                        stopped = true
                        return
                    }
                    workerRunningTask = true
                    tasks.removeFirst()
                }
                runTask(task)
                synchronized(lock) {
                    workerRunningTask = false
                    lock.notifyAll()
                }
            }
        } finally {
            synchronized(lock) {
                stopped = true
                lock.notifyAll()
            }
        }
    }

    private fun runTask(task: () -> Unit) {
        try {
            task()
        } catch (cause: Throwable) {
            reportFailure(cause)
        }
    }
}

/** Port de saisie de texte d'un backend qui ne livre pas ce domaine : `Unsupported`, jamais un faux succès. */
private object UnavailableAppKitTextInputPort : TextInputPort {
    private val failure = KadreFailure.Unsupported(KadreOperation.TextInput)

    override val capability: Capability<Unit> = Capability.Unsupported(failure)

    override fun open(command: TextInputOpenCommand): KadreResult<TextInputOwner> = KadreResult.Failure(failure)

    override suspend fun updateCursor(command: TextInputCursorCommand): KadreResult<Unit> = KadreResult.Failure(failure)

    override suspend fun updateDocument(command: TextInputDocumentCommand): KadreResult<Unit> = KadreResult.Failure(failure)
}
