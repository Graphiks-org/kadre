@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.graphiks.kadre.application.EventDeliverySpan
import org.graphiks.kadre.application.EventStamp
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.DelicateKadreApi
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreException
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResourceKind
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.input.DropOfferId
import org.graphiks.kadre.input.DropOfferTerminationReason
import org.graphiks.kadre.input.GestureKind
import org.graphiks.kadre.input.InputCapabilities
import org.graphiks.kadre.input.InputEvent
import org.graphiks.kadre.input.InputStateResetReason
import org.graphiks.kadre.input.InputStateRevision
import org.graphiks.kadre.input.KeyboardModifiers
import org.graphiks.kadre.input.KeyboardState
import org.graphiks.kadre.input.KeyState
import org.graphiks.kadre.input.KeyLocation
import org.graphiks.kadre.input.LogicalKey
import org.graphiks.kadre.input.PointerButton
import org.graphiks.kadre.input.PointerKind
import org.graphiks.kadre.input.PointerButtonState
import org.graphiks.kadre.input.PointerId
import org.graphiks.kadre.input.PointerState
import org.graphiks.kadre.input.RawInputAccess
import org.graphiks.kadre.input.ScrollDelta
import org.graphiks.kadre.input.SurfaceInput
import org.graphiks.kadre.input.SurfaceInputState
import org.graphiks.kadre.input.TextInputConfig
import org.graphiks.kadre.input.TextInputSession
import org.graphiks.kadre.input.TouchId
import org.graphiks.kadre.input.TouchPhase
import org.graphiks.kadre.input.TouchState
import org.graphiks.kadre.interaction.InteractionAction
import org.graphiks.kadre.interaction.InteractionArmOptions
import org.graphiks.kadre.interaction.ArmedInteraction
import org.graphiks.kadre.interaction.InteractionEvent
import org.graphiks.kadre.interaction.InteractionHandler
import org.graphiks.kadre.interaction.InteractionKind
import org.graphiks.kadre.interaction.InteractionRegistration
import org.graphiks.kadre.policy.CollectorOverflowAction
import org.graphiks.kadre.policy.ContinuousDelivery
import org.graphiks.kadre.policy.ContinuousOverflowAction
import org.graphiks.kadre.policy.IngressOverflowAction
import org.graphiks.kadre.policy.InputDeliveryPolicy
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.policy.ResourceBudgetPolicy
import org.graphiks.kadre.policy.SlowCollectorCancellationException
import org.graphiks.kadre.policy.WindowDeliveryPolicy
import org.graphiks.kadre.surface.CursorIcon
import org.graphiks.kadre.surface.CursorStyle
import org.graphiks.kadre.surface.HitTestingMode
import org.graphiks.kadre.surface.HostSurface
import org.graphiks.kadre.surface.InputDefaultBehavior
import org.graphiks.kadre.surface.LogicalDelta
import org.graphiks.kadre.surface.LogicalPoint
import org.graphiks.kadre.surface.PointerCaptureMode
import org.graphiks.kadre.surface.PropertyChange
import org.graphiks.kadre.surface.RejectedSurfaceField
import org.graphiks.kadre.surface.SurfaceAttachmentState
import org.graphiks.kadre.surface.SurfaceCapabilities
import org.graphiks.kadre.surface.SurfaceAppearance
import org.graphiks.kadre.surface.SurfaceEvent
import org.graphiks.kadre.surface.SurfaceFocus
import org.graphiks.kadre.surface.SurfaceId
import org.graphiks.kadre.surface.SurfaceOcclusion
import org.graphiks.kadre.surface.SurfaceProperty
import org.graphiks.kadre.surface.SurfaceRevision
import org.graphiks.kadre.surface.SurfaceState
import org.graphiks.kadre.surface.SurfaceUpdate
import org.graphiks.kadre.surface.SurfaceUpdateOutcome
import org.graphiks.kadre.surface.SurfaceVisibility
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

internal class RuntimeWindowSurface(
    override val id: SurfaceId,
    initialSnapshot: SurfaceInitialSnapshot,
    private val commandPort: SurfaceCommandPort,
    private val textInputPort: TextInputPort = UnsupportedTextInputPort,
    private val commandsEnabled: Boolean,
    enabledCapabilities: SurfaceCapabilities,
    private val eventStampSource: () -> EventStamp,
    private val platform: KadrePlatform = KadrePlatform.Fake,
    private val failureReporter: RuntimeFailureReporter = RuntimeFailureReporter { },
    private val deliveryPolicy: WindowDeliveryPolicy = KadrePolicies.Default.window,
    private val inputDeliveryPolicy: InputDeliveryPolicy = KadrePolicies.Default.input,
    private val resources: ResourceBudgetPolicy = KadrePolicies.Default.resources,
    private val payloadBudget: RuntimePayloadBudget = RuntimeRetainedPayloadBudget(resources.maxRetainedPayloadBytesPerSession),
    private val imageBudget: RuntimeImageBudget = RuntimeImageBudget(resources, payloadBudget),
    private val dropTransferBudget: RuntimeDropTransferBudget = RuntimeDropTransferBudget(
        resources.maxConcurrentDropTransfers,
    ),
    private val dropTransferScope: kotlinx.coroutines.CoroutineScope? = null,
    private val maxCollectorsPerFlow: Int = KadrePolicies.Default.resources.maxEventCollectorsPerFlow,
    private val collectorAllocator: RuntimeEventCollectorAllocator = RuntimeEventCollectorAllocator(
        KadrePolicies.Default.resources.maxEventCollectorsPerSession,
    ),
    private val sessionFailureHandler: (KadreFailure) -> Unit = {},
) : HostSurface {
    private val lock = RuntimeLock()
    private val updateMutex = Mutex()
    private var currentState = initialState(initialSnapshot)
    private var inputFocusGeneration = 0L
    private var captureGeneration = 0L
    private var cursorImageLease: RuntimeImageLease? = null
    private var redrawTicket: SurfaceRedrawGeneration? = null
    private var nextRedrawTicket = 0L
    private val publications = BoundedSurfaceScheduler(
        discreteCapacity = deliveryPolicy.discreteEvents.ingressCapacity,
        geometryDelivery = deliveryPolicy.geometryChanges,
        redrawDelivery = deliveryPolicy.redrawRequests,
        classify = { checkNotNull(it.event).lane() },
        stamp = { checkNotNull(it.event).stamp },
        coalesce = ::coalescePublication,
    )
    private var publicationDrainActive = false
    private var terminalPublication: SurfacePublication? = null
    private val mutableState = MutableStateFlow(currentState)
    private val liveCapabilities = if (commandsEnabled) {
        enabledCapabilities.normalisedInteractionCapabilities()
    } else {
        unsupportedSurfaceCapabilities()
    }
    private val mutableCapabilities = MutableStateFlow(liveCapabilities)
    private val eventCollectorGate = collectorAllocator.newGate(maxCollectorsPerFlow)
    private val surfaceInput = RuntimeSurfaceInput(
        surfaceId = id,
        deliveryPolicy = inputDeliveryPolicy,
        eventStampSource = eventStampSource,
        eventCollectorGate = collectorAllocator.newGate(maxCollectorsPerFlow),
        textInputPort = textInputPort,
        dragAndDropAvailable = enabledCapabilities.supportsDropInteraction(),
        resources = resources,
        dropTransferBudget = dropTransferBudget,
        dropTransferScope = dropTransferScope,
        textInputEventCollectorGate = collectorAllocator.newGate(maxCollectorsPerFlow),
        failureReporter = ::safeReport,
        sessionFailureHandler = sessionFailureHandler,
        payloadBudget = payloadBudget,
        platform = platform,
        initialTextFocus = initialSnapshot.focus.takeIf { platform == KadrePlatform.Win32 },
    )
    private val interactionHandler = (liveCapabilities.handlerInteractions as? Capability.Supported<Set<InteractionKind>>)
        ?.constraints
        ?.takeIf(Set<InteractionKind>::isNotEmpty)
        ?.let {
            RuntimeInteractionHandler(
                surfaceId = id,
                advertised = it,
                deliveryPolicy = deliveryPolicy,
                eventCollectorGate = collectorAllocator.newGate(maxCollectorsPerFlow),
                failureReporter = failureReporter,
                sessionFailureHandler = sessionFailureHandler,
                maxPendingInteractionRequests = resources.maxPendingInteractionRequests,
            )
        }
    private val interactionDispatchLock = RuntimeLock()
    private var interactionDispatchActive = false
    private val deferredNestedInteractions = ArrayDeque<DeferredInteraction>()
    private val eventSubscribersLock = RuntimeLock()
    private val eventSubscribers = linkedMapOf<SurfaceEventSubscriber, RuntimeEventCollectorLease>()
    private var eventsTerminal: FlowTerminal? = null

    override val state: StateFlow<SurfaceState> = mutableState.asStateFlow()
    override val capabilities: StateFlow<SurfaceCapabilities> = mutableCapabilities.asStateFlow()
    override val events: Flow<SurfaceEvent> = flow {
        val subscriber = SurfaceEventSubscriber(deliveryPolicy)
        when (val registration = registerEventSubscriber(subscriber)) {
            SubscriberRegistration.Registered -> Unit
            SubscriberRegistration.Closed -> return@flow
            is SubscriberRegistration.Failed -> throw KadreException(registration.failure)
        }
        try {
            while (true) {
                val event = subscriber.next() ?: break
                emit(event)
            }
        } finally {
            unregisterEventSubscriber(subscriber)
        }
    }
    override val input: SurfaceInput = surfaceInput


    @OptIn(DelicateKadreApi::class)
    override fun installInteractionHandler(
        handler: InteractionHandler,
    ): KadreResult<InteractionRegistration> = lock.withLock {
        if (currentState.attachment == SurfaceAttachmentState.Detached) {
            KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface))
        } else {
            interactionHandler?.install(handler)
                ?: KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.InstallInteractionHandler))
        }
    }

    override suspend fun armInteraction(
        action: InteractionAction,
        options: InteractionArmOptions,
    ): KadreResult<ArmedInteraction> =
        KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.ArmInteraction))

    override fun requestRedraw(): KadreResult<Unit> {
        var admittedTicket: SurfaceRedrawGeneration? = null
        val immediate = lock.withLock {
            when {
                currentState.attachment == SurfaceAttachmentState.Detached ->
                    KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface))

                !commandsEnabled -> KadreResult.Failure(KadreFailure.TemporarilyUnavailable(retryable = false))
                redrawTicket != null -> KadreResult.Success(Unit)
                else -> {
                    check(nextRedrawTicket < Long.MAX_VALUE) { "surface redraw ticket space exhausted" }
                    val ticket = SurfaceRedrawGeneration(nextRedrawTicket++)
                    redrawTicket = ticket
                    admittedTicket = ticket
                    null
                }
            }
        }
        if (immediate != null) return immediate

        val portOutcome = try {
            commandPort.requestRedraw(SurfaceRedrawCommand(id, checkNotNull(admittedTicket)))
        } catch (cause: Exception) {
            portFailure("redraw-exception", cause)
        } catch (cause: Throwable) {
            if (cause.isLinkageFailure()) portFailure("redraw-exception", cause) else throw cause
        }
        var adapterFailure: KadreFailure.PlatformFailure? = null
        val outcome = when (portOutcome) {
            is KadreResult.Success -> portOutcome
            is KadreResult.Failure -> {
                val normalised = normaliseRedrawFailure(portOutcome.reason)
                adapterFailure = normalised.adapterFailure
                KadreResult.Failure(normalised.failure)
            }
        }
        if (outcome is KadreResult.Failure) {
            lock.withLock {
                if (redrawTicket == admittedTicket) redrawTicket = null
            }
        }
        adapterFailure?.let(::reportAdapterFailure)
        return outcome
    }

    override suspend fun apply(update: SurfaceUpdate): KadreResult<SurfaceUpdateOutcome> {
        currentCoroutineContext().ensureActive()
        val lease = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached)
                return KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface))
            update.expectedRevision?.let { expected ->
                if (expected != currentState.revision) return KadreResult.Failure(KadreFailure.StaleRevision(expected.value, currentState.revision.value))
            }
            invalidClearField(update)?.let { return KadreResult.Failure(KadreFailure.InvalidRequest(it)) }
            val image = ((update.cursor as? PropertyChange.Set)?.value as? CursorStyle.Custom)?.image?.image
            when (val retained = imageBudget.retain(image)) {
                is KadreResult.Success -> retained.value
                is KadreResult.Failure -> return retained
            }
        }
        return try { applySerialized(update) } finally { lease.close() }
    }

    private suspend fun applySerialized(update: SurfaceUpdate): KadreResult<SurfaceUpdateOutcome> = updateMutex.withLock surfaceApply@{
        val admission = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached) {
                return@surfaceApply KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface))
            }
            update.expectedRevision?.let { expected ->
                if (expected != currentState.revision) {
                    return@surfaceApply KadreResult.Failure(
                        KadreFailure.StaleRevision(expected.value, currentState.revision.value),
                    )
                }
            }
            invalidClearField(update)?.let { field ->
                return@surfaceApply KadreResult.Failure(KadreFailure.InvalidRequest(field))
            }
            prepareUpdateLocked(update)
        }
        if (admission.command == null) {
            val snapshot = currentStateSnapshot()
            publishStateAtLeast(snapshot)
            return@surfaceApply successfulUpdateOutcome(snapshot, admission.rejected)
        }

        val portResult = try {
            commandPort.apply(admission.command)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            portFailure("update-exception", cause)
        } catch (cause: Throwable) {
            if (cause.isLinkageFailure()) portFailure("update-exception", cause) else throw cause
        }
        val backend = when (val result = portResult) {
            is KadreResult.Failure -> {
                val normalised = normaliseUpdateFailure(result.reason)
                normalised.adapterFailure?.let(::reportAdapterFailure)
                return@surfaceApply KadreResult.Failure(normalised.failure)
            }
            is KadreResult.Success -> result.value
        }

        var stateToPublish: SurfaceState? = null
        var adapterFailures: List<KadreFailure.PlatformFailure> = emptyList()
        val result = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached) {
                return@withLock KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface))
            }
            val committed = commitUpdateLocked(admission, backend)
            val nextImage = (committed.state.cursor as? CursorStyle.Custom)?.image?.image
            val oldImage = (currentState.cursor as? CursorStyle.Custom)?.image?.image
            if(nextImage !== oldImage) {
                val lease = when(val retained = imageBudget.retain(nextImage)) {
                    is KadreResult.Success -> retained.value
                    is KadreResult.Failure -> {
                        val failure = KadreFailure.PlatformFailure(platform, "surface-command-port", "image-readback-over-budget")
                        adapterFailures = listOf(failure)
                        return@withLock KadreResult.Failure(failure)
                    }
                }
                cursorImageLease?.close(); cursorImageLease = lease
            }
            if (committed.state != currentState) {
                currentState = committed.state
            }
            stateToPublish = currentState
            adapterFailures = committed.adapterFailures
            successfulUpdateOutcome(currentState, committed.rejected)
        }
        stateToPublish?.let(::publishStateAtLeast)
        adapterFailures.forEach(::reportAdapterFailure)
        result
    }

    internal fun accept(stimulus: SurfaceStimulus): Boolean {
        if (stimulus.surfaceId != id) return false
        if (stimulus is SurfaceStimulus.Detached) return detach()
        if(stimulus is SurfaceStimulus.PointerCaptureChanged) {
            val snapshot = lock.withLock {
                if(currentState.attachment == SurfaceAttachmentState.Detached) return false
                val supported = (liveCapabilities.pointerCapture as? Capability.Supported)?.constraints.orEmpty()
                if(stimulus.mode != PointerCaptureMode.None && stimulus.mode !in supported) return false
                captureGeneration++
                if(currentState.pointerCapture != stimulus.mode) currentState = currentState.copy(pointerCapture = stimulus.mode, revision = currentState.revision.next())
                currentState
            }
            publishStateAtLeast(snapshot)
            return true
        }
        if (stimulus.isInputStimulus()) {
            return lock.withLock {
                currentState.attachment != SurfaceAttachmentState.Detached && surfaceInput.accept(stimulus)
            }
        }

        var admission: PublicationAdmission? = null
        var resetInputForFocusLoss = false
        var textInputFocus: SurfaceFocus? = null
        val accepted = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached) return@withLock false
            val publication = when (stimulus) {
                is SurfaceStimulus.MetricsChanged -> metricsPublicationLocked(stimulus.metrics)
                is SurfaceStimulus.FocusChanged -> focusPublicationLocked(stimulus.focus).also { publication ->
                    resetInputForFocusLoss = publication != null && stimulus.focus == SurfaceFocus.Unfocused
                    if (publication != null) textInputFocus = stimulus.focus
                }
                is SurfaceStimulus.VisibilityChanged -> visibilityPublicationLocked(
                    stimulus.visibility,
                    stimulus.occlusion,
                )

                is SurfaceStimulus.AppearanceChanged -> appearancePublicationLocked(stimulus.appearance)
                is SurfaceStimulus.PointerCaptureChanged -> null // handled before publication admission
                is SurfaceStimulus.RedrawConsumed -> redrawPublicationLocked(stimulus.generation)
                is SurfaceStimulus.KeyChanged,
                is SurfaceStimulus.InputObservationChanged,
                is SurfaceStimulus.PointerEntered,
                is SurfaceStimulus.PointerMoved,
                is SurfaceStimulus.PointerButtonChanged,
                is SurfaceStimulus.PointerLeft,
                is SurfaceStimulus.Scroll,
                is SurfaceStimulus.TouchChanged,
                is SurfaceStimulus.Gesture,
                is SurfaceStimulus.DropMoved,
                is SurfaceStimulus.DropExited,
                is SurfaceStimulus.DropPerformed,
                -> error("input stimuli are handled before surface publication")
                is SurfaceStimulus.Detached -> error("handled before lock")
            } ?: return@withLock false
            admission = enqueuePublicationLocked(publication)
            true
        }
        if (resetInputForFocusLoss) surfaceInput.focusLost()
        when (textInputFocus) {
            SurfaceFocus.Focused -> surfaceInput.resumeTextInput()
            SurfaceFocus.Unfocused -> surfaceInput.suspendTextInput()
            null -> Unit
        }
        admission?.let(::finishPublicationAdmission)
        return accepted
    }

    internal fun dispatchSynchronousInteraction(
        event: InteractionEvent,
        supported: Set<InteractionKind>,
        invokeNative: (InteractionAction) -> KadreResult<Unit>,
    ) {
        dispatchSynchronousInteraction(
            eventFactory = { stamp -> DeferredInteraction(event.withStamp(stamp), null) },
            supported = supported,
            invokeNative = invokeNative,
        )
    }

    /**
     * Creates one runtime-owned offer before invoking the synchronous native handler.
     *
     * The backend receives the opaque ID only after an `AcceptDrop` action commits, which keeps
     * later move/exit/drop stimuli tied to a runtime-issued offer.
     */
    internal fun dispatchSynchronousDrop(
        source: DropTransferSource,
        position: LogicalPoint,
        invokeNative: (DropOfferId) -> KadreResult<Unit>,
    ): DropOfferId? {
        val stamp = eventStampSource()
        val offer = surfaceInput.presentDrop(source, position, stamp) ?: return null
        var accepted = false
        val supported = (liveCapabilities.handlerInteractions as? Capability.Supported<Set<InteractionKind>>)
            ?.constraints
            .orEmpty()
        dispatchSynchronousInteraction(
            eventFactory = {
                DeferredInteraction(InteractionEvent.DropEntered(offer, position, stamp), null)
            },
            stamp = stamp,
            supported = supported,
            invokeNative = { action ->
                when {
                    action !is InteractionAction.AcceptDrop ->
                        KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.Interaction))

                    action.offerId != offer.id -> KadreResult.Failure(KadreFailure.InvalidRequest("offerId"))

                    else -> when (val acceptedResult = surfaceInput.acceptDrop(offer.id)) {
                        is KadreResult.Failure -> acceptedResult
                        is KadreResult.Success -> when (val result = invokeNative(offer.id)) {
                            is KadreResult.Failure -> {
                                surfaceInput.rejectDrop(offer.id)
                                result
                            }

                            is KadreResult.Success -> {
                                accepted = true
                                result
                            }
                        }
                    }
                }
            },
        )
        if (!accepted) surfaceInput.rejectDrop(offer.id)
        return offer.id.takeIf { accepted }
    }

    private fun dispatchSynchronousInteraction(
        eventFactory: (EventStamp) -> DeferredInteraction?,
        stamp: EventStamp = eventStampSource(),
        supported: Set<InteractionKind>,
        invokeNative: (InteractionAction) -> KadreResult<Unit>,
    ) {
        val admitted = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached || surfaceInput.isClosed) return
            (eventFactory(stamp) ?: return).copy(focusGeneration = inputFocusGeneration)
        }
        val stamped = admitted.event
        interactionDispatchLock.withLock {
            if (interactionDispatchActive) {
                // Re-entry while this thread holds the dispatch: the mutex is exclusive, so an
                // active dispatch observed inside the critical section can only be this thread's
                // outer dispatch — defer instead of re-entering the handler, and the outer
                // dispatch drains the queue after its handler returns.
                if (deferredNestedInteractions.size >= minOf(
                        inputDeliveryPolicy.discreteEvents.ingressCapacity, resources.maxCollectionElementsPerValue)) {
                    surfaceInput.interactionOverflow()
                } else {
                    deferredNestedInteractions += admitted
                }
            } else {
                interactionDispatchActive = true
                try {
                    interactionHandler?.dispatch(stamped, supported) { action ->
                        NativeInteractionOutcome.Now(invokeNative(action))
                    }
                } finally {
                    publishInteractionInput(admitted)
                    while (true) {
                        val nested = deferredNestedInteractions.removeFirstOrNull() ?: break
                        publishInteractionInput(nested)
                    }
                    interactionDispatchActive = false
                }
            }
        }
    }

    internal fun invalidateDeferredInteractionInput() {
        lock.withLock { inputFocusGeneration++ }
    }

    internal fun nativeInputFailure(failure: KadreFailure) { surfaceInput.nativeIngressFailure(failure) }

    private fun publishInteractionInput(admitted: DeferredInteraction) {
        lock.withLock {
            // A callback can transfer focus while opening another native window. Its later
            // ordinary press belongs to the old focus epoch, even if focus has since returned.
            val published = if (currentState.attachment != SurfaceAttachmentState.Detached && admitted.focusGeneration == inputFocusGeneration) {
                surfaceInput.acceptInteraction(admitted.event, admitted.pointerPressure, admitted.keyInput, admitted.nativeInput)
            } else false
            if (!published) {
                val contact = admitted.nativeInput as? RuntimeSynchronousInteraction.TouchContactStarted
                val event = admitted.event as? InteractionEvent.TouchStarted
                if (contact != null && event != null) surfaceInput.abandonTouch(contact.nativeIdentity, event.touchId)
            }
        }
    }

    internal fun dispatchSynchronousInteraction(
        event: RuntimeSynchronousInteraction,
        supported: Set<InteractionKind>,
        invokeNative: (InteractionAction) -> KadreResult<Unit>,
    ) {
        dispatchSynchronousInteraction(
            eventFactory = factory@ { stamp ->
                val touchId = (event as? RuntimeSynchronousInteraction.TouchContactStarted)?.let {
                    surfaceInput.reserveTouch(it.nativeIdentity) ?: return@factory null
                }
                DeferredInteraction(
                    event.toInteractionEvent(stamp, touchId),
                    (event as? RuntimeSynchronousInteraction.PointerPressed)?.pressure,
                    event as? RuntimeSynchronousInteraction.KeyPressed,
                    nativeInput = event,
                )
            },
            supported = supported,
            invokeNative = invokeNative,
        )
    }

    internal fun detach(): Boolean {
        var admission: PublicationAdmission? = null
        val detached = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached) return@withLock false
            admission = terminaliseLocked(failure = null, failSession = false)
            true
        }
        admission?.let(::finishPublicationAdmission)
        if (detached) interactionHandler?.close()
        return detached
    }

    private fun prepareUpdateLocked(update: SurfaceUpdate): UpdateAdmission {
        val rejected = mutableListOf<RejectedSurfaceField>()
        val cursor = admitCursor(update.cursor, rejected)
        val pointerCapture = admitField(
            update.pointerCapture,
            SurfaceProperty.PointerCapture,
            liveCapabilities.pointerCapture,
            rejected,
        )
        val hitTesting = admitField(
            update.hitTesting,
            SurfaceProperty.HitTesting,
            liveCapabilities.hitTesting,
            rejected,
        )
        val inputDefaultBehavior = admitField(
            update.inputDefaultBehavior,
            SurfaceProperty.InputDefaultBehavior,
            liveCapabilities.inputDefaultBehavior,
            rejected,
        )
        val command = SurfaceUpdateCommand(id, cursor, pointerCapture, hitTesting, inputDefaultBehavior)
            .takeUnless(SurfaceUpdateCommand::isEmpty)
        return UpdateAdmission(command, rejected, captureGeneration)
    }

    private fun admitCursor(
        change: PropertyChange<CursorStyle>,
        rejected: MutableList<RejectedSurfaceField>,
    ): PropertyChange<CursorStyle> {
        if (change is PropertyChange.Unchanged) return change
        val capability = if (change is PropertyChange.Set && change.value is CursorStyle.Custom) {
            liveCapabilities.customCursor
        } else {
            liveCapabilities.cursor
        }
        val failure = capabilityFailure(capability)
        if (failure != null) {
            rejected += RejectedSurfaceField(SurfaceProperty.Cursor, failure)
            return PropertyChange.Unchanged
        }
        if(change is PropertyChange.Set && change.value is CursorStyle.Custom) {
            val constraints = (liveCapabilities.customCursor as? Capability.Supported)?.constraints
            imageConstraintFailure(change.value.image.image, constraints, "cursor")?.let {
                rejected += RejectedSurfaceField(SurfaceProperty.Cursor, it)
                return PropertyChange.Unchanged
            }
        }
        if (
            change is PropertyChange.Set &&
            change.value is CursorStyle.System &&
            capability is Capability.Supported<*> &&
            capability.constraints is Set<*> &&
            change.value.icon !in capability.constraints
        ) {
            rejected += RejectedSurfaceField(
                SurfaceProperty.Cursor,
                KadreFailure.Unsupported(KadreOperation.UpdateSurface),
            )
            return PropertyChange.Unchanged
        }
        return change
    }

    private fun commitUpdateLocked(
        admission: UpdateAdmission,
        backend: SurfaceUpdateCommandOutcome,
    ): CommittedUpdate {
        val command = checkNotNull(admission.command)
        val rejected = admission.rejected.toMutableList()
        val adapterFailures = mutableListOf<KadreFailure.PlatformFailure>()
        var next = currentState
        next = commitField(
            command.cursor,
            backend.cursor,
            SurfaceProperty.Cursor,
            rejected,
            adapterFailures,
            next,
        ) { state, value -> state.copy(cursor = value) }
        next = commitField(
            command.pointerCapture,
            if(admission.captureGeneration != captureGeneration && backend.pointerCapture is SurfaceFieldOutcome.Applied &&
                backend.pointerCapture.value != PointerCaptureMode.None)
                SurfaceFieldOutcome.Rejected(KadreFailure.TemporarilyUnavailable(retryable = true)) else backend.pointerCapture,
            SurfaceProperty.PointerCapture,
            rejected,
            adapterFailures,
            next,
        ) { state, value -> state.copy(pointerCapture = value) }
        next = commitField(
            command.hitTesting,
            backend.hitTesting,
            SurfaceProperty.HitTesting,
            rejected,
            adapterFailures,
            next,
        ) { state, value -> state.copy(hitTesting = value) }
        next = commitField(
            command.inputDefaultBehavior,
            backend.inputDefaultBehavior,
            SurfaceProperty.InputDefaultBehavior,
            rejected,
            adapterFailures,
            next,
        ) { state, value -> state.copy(inputDefaultBehavior = value) }
        if (next != currentState) next = next.copy(revision = currentState.revision.next())
        return CommittedUpdate(next, rejected, adapterFailures)
    }

    private fun <T> commitField(
        requested: PropertyChange<T>,
        outcome: SurfaceFieldOutcome<T>,
        property: SurfaceProperty,
        rejected: MutableList<RejectedSurfaceField>,
        adapterFailures: MutableList<KadreFailure.PlatformFailure>,
        state: SurfaceState,
        applyValue: (SurfaceState, T) -> SurfaceState,
    ): SurfaceState {
        if (requested is PropertyChange.Unchanged) return state
        return when (outcome) {
            is SurfaceFieldOutcome.Applied -> applyValue(state, outcome.value)
            is SurfaceFieldOutcome.Rejected -> state.also {
                val normalised = normaliseFieldFailure(platform, property, outcome.failure)
                rejected += RejectedSurfaceField(
                    property,
                    normalised.failure,
                )
                normalised.adapterFailure?.let(adapterFailures::add)
            }

            SurfaceFieldOutcome.Unchanged -> state.also {
                rejected += RejectedSurfaceField(property, KadreFailure.Unsupported(KadreOperation.UpdateSurface))
            }
        }
    }

    private fun metricsPublicationLocked(metrics: SurfaceMetrics): SurfacePublication? {
        if (
            currentState.logicalSize == metrics.logicalSize &&
            currentState.physicalSize == metrics.physicalSize &&
            currentState.scaleFactor == metrics.scaleFactor &&
            currentState.safeAreaInsets == metrics.safeAreaInsets
        ) return null
        currentState = currentState.copy(
            logicalSize = metrics.logicalSize,
            physicalSize = metrics.physicalSize,
            scaleFactor = metrics.scaleFactor,
            safeAreaInsets = metrics.safeAreaInsets,
            revision = currentState.revision.next(),
        )
        return SurfacePublication(
            state = currentState,
            event = SurfaceEvent.MetricsChanged(currentState, eventStampSource()),
        )
    }

    private fun focusPublicationLocked(focus: SurfaceFocus): SurfacePublication? {
        if (currentState.focus == focus) return null
        if (focus == SurfaceFocus.Unfocused) inputFocusGeneration++
        currentState = currentState.copy(focus = focus, revision = currentState.revision.next())
        return SurfacePublication(
            state = currentState,
            event = SurfaceEvent.FocusChanged(currentState, eventStampSource()),
        )
    }

    private fun visibilityPublicationLocked(
        visibility: SurfaceVisibility,
        occlusion: SurfaceOcclusion,
    ): SurfacePublication? {
        if (currentState.visibility == visibility && currentState.occlusion == occlusion) return null
        currentState = currentState.copy(
            visibility = visibility,
            occlusion = occlusion,
            revision = currentState.revision.next(),
        )
        return SurfacePublication(
            state = currentState,
            event = SurfaceEvent.VisibilityChanged(currentState, eventStampSource()),
        )
    }

    private fun appearancePublicationLocked(appearance: SurfaceAppearance): SurfacePublication? {
        if (currentState.appearance == appearance) return null
        currentState = currentState.copy(appearance = appearance, revision = currentState.revision.next())
        return SurfacePublication(
            state = currentState,
            event = SurfaceEvent.AppearanceChanged(currentState, eventStampSource()),
        )
    }

    private fun redrawPublicationLocked(generation: SurfaceRedrawGeneration): SurfacePublication? {
        if (redrawTicket != generation) return null
        redrawTicket = null
        return SurfacePublication(
            state = currentState,
            event = SurfaceEvent.RedrawRequested(currentState.revision, eventStampSource()),
        )
    }

    private fun enqueuePublicationLocked(publication: SurfacePublication): PublicationAdmission {
        return when (val offered = publications.offer(publication)) {
            QueueOfferResult.Accepted -> PublicationAdmission(shouldDrain = ensurePublicationDrainLocked())
            is QueueOfferResult.Dropped -> PublicationAdmission(
                shouldDrain = ensurePublicationDrainLockedIfNeeded(),
                stateToPublish = if (offered.latestWasDropped) publication.state else null,
                reportOverflow = true,
            )

            QueueOfferResult.DiscreteOverflow -> terminaliseLocked(
                failure = KadreFailure.SourceOverflow(KadreResourceKind.Surface),
                failSession = deliveryPolicy.discreteEvents.ingressOverflow ==
                    org.graphiks.kadre.policy.IngressOverflowAction.FailSession,
            )

            is QueueOfferResult.ContinuousOverflow -> when (offered.action) {
                ContinuousOverflowAction.DropOldestAndReport -> error("drop handled by scheduler")
                ContinuousOverflowAction.DropLatestAndReport -> error("drop handled by scheduler")
                ContinuousOverflowAction.CloseSource -> terminaliseLocked(
                    failure = KadreFailure.SourceOverflow(KadreResourceKind.Surface),
                    failSession = false,
                )

                ContinuousOverflowAction.FailSession -> terminaliseLocked(
                    failure = KadreFailure.SourceOverflow(KadreResourceKind.Surface),
                    failSession = true,
                )
            }
        }
    }

    private fun drainPublications() {
        while (true) {
            val publication = lock.withLock {
                publications.poll() ?: terminalPublication?.also { terminalPublication = null } ?: run {
                    publicationDrainActive = false
                    return
                }
            }
            publication.capabilities?.let { mutableCapabilities.value = it }
            publication.state?.let(::publishStateAtLeast)
            publication.event?.let(::publishEvent)
            if (publication.terminal) {
                surfaceInput.close(publication.failure)
                closeEvents(publication.failure)
            }
        }
    }

    private fun publishEvent(event: SurfaceEvent) {
        val subscribers = eventSubscribersLock.withLock {
            if (eventsTerminal != null) emptyList() else eventSubscribers.keys.toList()
        }
        var closeSource = false
        var failSession = false
        subscribers.forEach { subscriber ->
            when (subscriber.offer(event.copyForDelivery())) {
                SubscriberOfferResult.Accepted -> Unit
                SubscriberOfferResult.Dropped -> safeReport(
                    KadreException(KadreFailure.SourceOverflow(KadreResourceKind.Surface)),
                )
                SubscriberOfferResult.CloseSource -> closeSource = true
                SubscriberOfferResult.FailSession -> failSession = true
            }
        }
        if (closeSource || failSession) closeFromDeliveryOverflow(failSession)
    }

    private fun closeEvents(failure: KadreFailure?) {
        val subscribers = eventSubscribersLock.withLock {
            if (eventsTerminal != null) return
            eventsTerminal = failure?.let(FlowTerminal::Failed) ?: FlowTerminal.Closed
            eventSubscribers.keys.toList()
        }
        subscribers.forEach { subscriber -> subscriber.terminate(failure?.let(::KadreException), drain = true) }
    }

    private fun registerEventSubscriber(subscriber: SurfaceEventSubscriber): SubscriberRegistration =
        eventSubscribersLock.withLock {
            when (val terminal = eventsTerminal) {
                FlowTerminal.Closed -> SubscriberRegistration.Closed
                is FlowTerminal.Failed -> SubscriberRegistration.Failed(terminal.failure)
                null -> when (val admission = eventCollectorGate.tryAcquire()) {
                    is KadreResult.Failure -> SubscriberRegistration.Failed(admission.reason)
                    is KadreResult.Success -> {
                        check(eventSubscribers.put(subscriber, admission.value) == null)
                        SubscriberRegistration.Registered
                    }
                }
            }
        }

    private fun unregisterEventSubscriber(subscriber: SurfaceEventSubscriber) {
        val lease = eventSubscribersLock.withLock { eventSubscribers.remove(subscriber) }
        lease?.close()
        subscriber.dispose()
    }

    private fun terminaliseLocked(
        failure: KadreFailure?,
        failSession: Boolean,
    ): PublicationAdmission {
        interactionHandler?.close()
        cursorImageLease?.close(); cursorImageLease = null
        redrawTicket = null
        currentState = currentState.copy(
            attachment = SurfaceAttachmentState.Detached,
            revision = currentState.revision.next(),
        )
        terminalPublication = SurfacePublication(
            state = currentState,
            capabilities = unsupportedSurfaceCapabilities(),
            terminal = true,
            failure = failure,
        )
        return PublicationAdmission(
            shouldDrain = ensurePublicationDrainLocked(),
            capabilitiesToPublish = unsupportedSurfaceCapabilities(),
            stateToPublish = currentState,
            reportOverflow = failure != null,
            failSession = if (failSession) failure else null,
        )
    }

    private fun ensurePublicationDrainLocked(): Boolean {
        if (publicationDrainActive) return false
        publicationDrainActive = true
        return true
    }

    private fun ensurePublicationDrainLockedIfNeeded(): Boolean =
        if (publications.isEmpty() && terminalPublication == null) false else ensurePublicationDrainLocked()

    private fun finishPublicationAdmission(admission: PublicationAdmission) {
        admission.capabilitiesToPublish?.let { mutableCapabilities.value = it }
        admission.stateToPublish?.let(::publishStateAtLeast)
        if (admission.reportOverflow) {
            safeReport(KadreException(KadreFailure.SourceOverflow(KadreResourceKind.Surface)))
        }
        if (admission.shouldDrain) drainPublications()
        admission.failSession?.let(::safeFailSession)
    }

    private fun closeFromDeliveryOverflow(failSession: Boolean) {
        val admission = lock.withLock {
            if (currentState.attachment == SurfaceAttachmentState.Detached) return
            terminaliseLocked(
                failure = KadreFailure.SourceOverflow(KadreResourceKind.Surface),
                failSession = failSession,
            )
        }
        finishPublicationAdmission(admission)
    }

    private fun safeFailSession(failure: KadreFailure) {
        try {
            sessionFailureHandler(failure)
        } catch (cause: Exception) {
            safeReport(cause)
        } catch (cause: Throwable) {
            if (cause.isLinkageFailure()) safeReport(cause) else throw cause
        }
    }

    private fun currentStateSnapshot(): SurfaceState = lock.withLock { currentState }

    private fun publishStateAtLeast(snapshot: SurfaceState) {
        while (true) {
            val visible = mutableState.value
            if (visible.revision.value >= snapshot.revision.value) return
            if (mutableState.compareAndSet(visible, snapshot)) return
        }
    }

    private fun <T> portFailure(code: String, cause: Throwable): KadreResult<T> {
        safeReport(cause)
        return KadreResult.Failure(
            KadreFailure.PlatformFailure(platform, "surface-command-port", code),
        )
    }

    private fun normaliseRedrawFailure(failure: KadreFailure): NormalisedPortFailure =
        if (
            failure == KadreFailure.Closed(KadreResourceKind.Surface) ||
            failure is KadreFailure.TemporarilyUnavailable ||
            failure is KadreFailure.PlatformFailure
        ) {
            NormalisedPortFailure(failure)
        } else {
            invalidPortFailure(platform, "invalid-redraw-failure")
        }

    private fun normaliseUpdateFailure(failure: KadreFailure): NormalisedPortFailure =
        if (
            failure is KadreFailure.InvalidRequest && failure.field in SURFACE_UPDATE_FIELDS ||
            failure == KadreFailure.Closed(KadreResourceKind.Surface) ||
            failure is KadreFailure.StaleRevision ||
            failure is KadreFailure.ResourceLimitExceeded &&
            failure.resource in SURFACE_UPDATE_LIMIT_RESOURCES ||
            failure is KadreFailure.TemporarilyUnavailable ||
            failure is KadreFailure.PlatformFailure
        ) {
            NormalisedPortFailure(failure)
        } else {
            invalidPortFailure(platform, "invalid-update-failure")
        }

    private fun reportAdapterFailure(failure: KadreFailure.PlatformFailure) {
        safeReport(KadreException(failure))
    }

    private fun safeReport(cause: Throwable) {
        try {
            failureReporter.report(cause)
        } catch (_: Exception) {
            // Diagnostics cannot destabilise the surface command boundary.
        } catch (cause: Throwable) {
            if (cause.isLinkageFailure()) {
                // Diagnostics cannot destabilise the surface command boundary.
            } else {
                throw cause
            }
        }
    }

    private fun coalescePublication(
        previous: SurfacePublication,
        latest: SurfacePublication,
    ): SurfacePublication = latest.copy(
        event = coalesceSurfaceEvent(checkNotNull(previous.event), checkNotNull(latest.event)),
    )

    private data class UpdateAdmission(
        val command: SurfaceUpdateCommand?,
        val rejected: List<RejectedSurfaceField>,
        val captureGeneration: Long,
    )

    private data class CommittedUpdate(
        val state: SurfaceState,
        val rejected: List<RejectedSurfaceField>,
        val adapterFailures: List<KadreFailure.PlatformFailure>,
    )

    private data class SurfacePublication(
        val state: SurfaceState? = null,
        val event: SurfaceEvent? = null,
        val capabilities: SurfaceCapabilities? = null,
        val terminal: Boolean = false,
        val failure: KadreFailure? = null,
    )

    private data class PublicationAdmission(
        val shouldDrain: Boolean,
        val capabilitiesToPublish: SurfaceCapabilities? = null,
        val stateToPublish: SurfaceState? = null,
        val reportOverflow: Boolean = false,
        val failSession: KadreFailure? = null,
    )

    private companion object {
        // Derived from the enum so this set cannot drift from the common `SurfaceProperty.fieldName`
        // `when`. A fifth property would break that `when` at compile time, and this derivation then
        // picks the new field up in the same move; a hand-written literal set would not, and would
        // disagree with the Web target about which `InvalidRequest` field names are legitimate.
        val SURFACE_UPDATE_FIELDS: Set<String> =
            SurfaceProperty.entries.mapTo(mutableSetOf()) { it.fieldName }
    }
}

private enum class SurfaceEventLane { Discrete, Geometry, Redraw }

private class BoundedSurfaceScheduler<T>(
    private val discreteCapacity: Int,
    private val geometryDelivery: ContinuousDelivery,
    private val redrawDelivery: ContinuousDelivery,
    private val classify: (T) -> SurfaceEventLane,
    private val stamp: (T) -> EventStamp,
    private val coalesce: (T, T) -> T,
) {
    private val entries = mutableListOf<T>()

    fun offer(value: T): QueueOfferResult = when (val lane = classify(value)) {
        SurfaceEventLane.Discrete -> {
            if (entries.count { classify(it) == SurfaceEventLane.Discrete } >= discreteCapacity) {
                QueueOfferResult.DiscreteOverflow
            } else {
                entries += value
                QueueOfferResult.Accepted
            }
        }

        SurfaceEventLane.Geometry,
        SurfaceEventLane.Redraw,
        -> offerContinuous(value, lane, if (lane == SurfaceEventLane.Geometry) geometryDelivery else redrawDelivery)
    }

    fun poll(): T? {
        if (entries.isEmpty()) return null
        var nextIndex = 0
        var nextSequence = stamp(entries[0]).sequence.value
        for (index in 1 until entries.size) {
            val sequence = stamp(entries[index]).sequence.value
            if (sequence < nextSequence) {
                nextIndex = index
                nextSequence = sequence
            }
        }
        return entries.removeAt(nextIndex)
    }

    fun isEmpty(): Boolean = entries.isEmpty()

    fun clear() {
        entries.clear()
    }

    private fun offerContinuous(
        value: T,
        lane: SurfaceEventLane,
        delivery: ContinuousDelivery,
    ): QueueOfferResult = when (delivery) {
        ContinuousDelivery.Latest,
        ContinuousDelivery.Coalesced,
        -> {
            val lastBarrier = entries.asSequence()
                .filter { classify(it) == SurfaceEventLane.Discrete }
                .maxOfOrNull { stamp(it).sequence.value }
                ?: -1L
            val existingIndex = entries.indexOfFirst {
                classify(it) == lane && stamp(it).sequence.value > lastBarrier
            }
            if (existingIndex >= 0) {
                entries[existingIndex] = coalesce(entries[existingIndex], value)
            } else {
                entries += value
            }
            QueueOfferResult.Accepted
        }

        is ContinuousDelivery.Buffered -> {
            val matching = entries.indices.filter { classify(entries[it]) == lane }
            if (matching.size < delivery.capacity) {
                entries += value
                QueueOfferResult.Accepted
            } else {
                when (delivery.onOverflow) {
                    ContinuousOverflowAction.DropOldestAndReport -> {
                        val oldest = matching.minBy { stamp(entries[it]).sequence.value }
                        entries.removeAt(oldest)
                        entries += value
                        QueueOfferResult.Dropped(latestWasDropped = false)
                    }

                    ContinuousOverflowAction.DropLatestAndReport ->
                        QueueOfferResult.Dropped(latestWasDropped = true)

                    ContinuousOverflowAction.CloseSource,
                    ContinuousOverflowAction.FailSession,
                    -> QueueOfferResult.ContinuousOverflow(delivery.onOverflow)
                }
            }
        }
    }
}

private sealed interface SubscriberRegistration {
    data object Registered : SubscriberRegistration
    data object Closed : SubscriberRegistration
    data class Failed(val failure: KadreFailure) : SubscriberRegistration
}

private sealed interface SubscriberOfferResult {
    data object Accepted : SubscriberOfferResult
    data object Dropped : SubscriberOfferResult
    data object CloseSource : SubscriberOfferResult
    data object FailSession : SubscriberOfferResult
}

private sealed interface SubscriberTerminal {
    data object Closed : SubscriberTerminal
    data class Failed(val cause: Throwable) : SubscriberTerminal
}

private class SurfaceEventSubscriber(
    private val policy: WindowDeliveryPolicy,
) {
    private val lock = RuntimeLock()
    private val signal = Channel<Unit>(capacity = 1)
    private val scheduler = BoundedSurfaceScheduler(
        discreteCapacity = policy.discreteEvents.collectorCapacity,
        geometryDelivery = policy.geometryChanges,
        redrawDelivery = policy.redrawRequests,
        classify = SurfaceEvent::lane,
        stamp = SurfaceEvent::stamp,
        coalesce = ::coalesceSurfaceEvent,
    )
    private var terminal: SubscriberTerminal? = null

    fun offer(event: SurfaceEvent): SubscriberOfferResult {
        val result = lock.withLock {
            if (terminal != null) return SubscriberOfferResult.Accepted
            when (val offered = scheduler.offer(event)) {
                QueueOfferResult.Accepted -> SubscriberOfferResult.Accepted
                is QueueOfferResult.Dropped -> SubscriberOfferResult.Dropped
                QueueOfferResult.DiscreteOverflow -> when (policy.discreteEvents.collectorOverflow) {
                    CollectorOverflowAction.CancelSlowCollector -> {
                        scheduler.clear()
                        terminal = SubscriberTerminal.Failed(
                            SlowCollectorCancellationException("surface event collector exceeded its policy capacity"),
                        )
                        SubscriberOfferResult.Accepted
                    }

                    CollectorOverflowAction.CloseSource -> SubscriberOfferResult.CloseSource
                    CollectorOverflowAction.FailSession -> SubscriberOfferResult.FailSession
                }

                is QueueOfferResult.ContinuousOverflow -> when (offered.action) {
                    ContinuousOverflowAction.DropOldestAndReport,
                    ContinuousOverflowAction.DropLatestAndReport,
                    -> SubscriberOfferResult.Dropped

                    ContinuousOverflowAction.CloseSource -> SubscriberOfferResult.CloseSource
                    ContinuousOverflowAction.FailSession -> SubscriberOfferResult.FailSession
                }
            }
        }
        signal.trySend(Unit)
        return result
    }

    suspend fun next(): SurfaceEvent? {
        while (true) {
            val terminalSnapshot = lock.withLock {
                scheduler.poll()?.let { return it }
                terminal
            }
            when (terminalSnapshot) {
                SubscriberTerminal.Closed -> return null
                is SubscriberTerminal.Failed -> throw terminalSnapshot.cause
                null -> signal.receive()
            }
        }
    }

    fun terminate(cause: Throwable?, drain: Boolean) {
        lock.withLock {
            if (terminal != null) return
            if (!drain) scheduler.clear()
            terminal = cause?.let(SubscriberTerminal::Failed) ?: SubscriberTerminal.Closed
        }
        signal.trySend(Unit)
    }

    fun dispose() {
        lock.withLock { scheduler.clear() }
        signal.cancel()
    }
}

private fun SurfaceEvent.lane(): SurfaceEventLane = when (this) {
    is SurfaceEvent.MetricsChanged -> SurfaceEventLane.Geometry
    is SurfaceEvent.RedrawRequested -> SurfaceEventLane.Redraw
    is SurfaceEvent.FocusChanged,
    is SurfaceEvent.VisibilityChanged,
    is SurfaceEvent.AppearanceChanged,
    -> SurfaceEventLane.Discrete
}

private fun SurfaceEvent.copyForDelivery(): SurfaceEvent = withStamp(stamp.copy())

private fun coalesceSurfaceEvent(previous: SurfaceEvent, latest: SurfaceEvent): SurfaceEvent {
    check(previous.lane() == latest.lane() && latest.lane() != SurfaceEventLane.Discrete)
    return latest.withStamp(coalescedStamp(previous.stamp, latest.stamp))
}

private fun SurfaceEvent.withStamp(value: EventStamp): SurfaceEvent = when (this) {
    is SurfaceEvent.MetricsChanged -> copy(stamp = value)
    is SurfaceEvent.FocusChanged -> copy(stamp = value)
    is SurfaceEvent.VisibilityChanged -> copy(stamp = value)
    is SurfaceEvent.AppearanceChanged -> copy(stamp = value)
    is SurfaceEvent.RedrawRequested -> copy(stamp = value)
}

private fun InteractionEvent.withStamp(stamp: EventStamp): InteractionEvent = when (this) {
    is InteractionEvent.PointerPressed -> copy(stamp = stamp)
    is InteractionEvent.KeyPressed -> copy(stamp = stamp)
    is InteractionEvent.TouchStarted -> copy(stamp = stamp)
    is InteractionEvent.DropEntered -> copy(stamp = stamp)
}

private fun SurfaceCapabilities.normalisedInteractionCapabilities(): SurfaceCapabilities {
    val interactions = handlerInteractions as? Capability.Supported<Set<InteractionKind>>
    return if (interactions == null || interactions.constraints.isNotEmpty()) {
        this
    } else {
        copy(handlerInteractions = unsupported(KadreOperation.InstallInteractionHandler))
    }
}

private fun RuntimeSynchronousInteraction.toInteractionEvent(stamp: EventStamp, reservedTouchId: TouchId? = null): InteractionEvent = when (this) {
    is RuntimeSynchronousInteraction.PointerPressed -> InteractionEvent.PointerPressed(button, position, stamp)
    is RuntimeSynchronousInteraction.KeyPressed -> InteractionEvent.KeyPressed(physicalKey, stamp)
    is RuntimeSynchronousInteraction.TouchStarted -> InteractionEvent.TouchStarted(touchId, position, stamp)
    is RuntimeSynchronousInteraction.TouchContactStarted -> InteractionEvent.TouchStarted(checkNotNull(reservedTouchId), position, stamp)
}

private data class DeferredInteraction(
    val event: InteractionEvent,
    val pointerPressure: Double?,
    val keyInput: RuntimeSynchronousInteraction.KeyPressed? = null,
    val focusGeneration: Long = 0L,
    val nativeInput: RuntimeSynchronousInteraction? = null,
)

private fun initialState(snapshot: SurfaceInitialSnapshot): SurfaceState = SurfaceState(
    attachment = SurfaceAttachmentState.Attached,
    logicalSize = snapshot.metrics.logicalSize,
    physicalSize = snapshot.metrics.physicalSize,
    scaleFactor = snapshot.metrics.scaleFactor,
    safeAreaInsets = snapshot.metrics.safeAreaInsets,
    visibility = snapshot.visibility,
    occlusion = snapshot.occlusion,
    focus = snapshot.focus,
    appearance = snapshot.appearance,
    cursor = CursorStyle.System(CursorIcon.Default),
    pointerCapture = PointerCaptureMode.None,
    hitTesting = HitTestingMode.Enabled,
    inputDefaultBehavior = InputDefaultBehavior.HostDefault,
    revision = SurfaceRevision(0L),
)

private fun SurfaceUpdateCommand.isEmpty(): Boolean =
    cursor is PropertyChange.Unchanged &&
        pointerCapture is PropertyChange.Unchanged &&
        hitTesting is PropertyChange.Unchanged &&
        inputDefaultBehavior is PropertyChange.Unchanged

private fun SurfaceRevision.next(): SurfaceRevision {
    check(value < Long.MAX_VALUE) { "surface revision space exhausted" }
    return SurfaceRevision(value + 1L)
}

private fun SurfaceStimulus.isInputStimulus(): Boolean = when (this) {
    is SurfaceStimulus.KeyChanged,
    is SurfaceStimulus.InputObservationChanged,
    is SurfaceStimulus.PointerEntered,
    is SurfaceStimulus.PointerMoved,
    is SurfaceStimulus.PointerButtonChanged,
    is SurfaceStimulus.PointerLeft,
    is SurfaceStimulus.Scroll,
    is SurfaceStimulus.TouchChanged,
    is SurfaceStimulus.Gesture,
    is SurfaceStimulus.DropMoved,
    is SurfaceStimulus.DropExited,
    is SurfaceStimulus.DropPerformed,
    -> true

    is SurfaceStimulus.MetricsChanged,
    is SurfaceStimulus.FocusChanged,
    is SurfaceStimulus.PointerCaptureChanged,
    is SurfaceStimulus.VisibilityChanged,
    is SurfaceStimulus.AppearanceChanged,
    is SurfaceStimulus.RedrawConsumed,
    is SurfaceStimulus.Detached,
    -> false
}

private fun SurfaceCapabilities.supportsDropInteraction(): Boolean =
    (handlerInteractions as? Capability.Supported<Set<InteractionKind>>)
        ?.constraints
        ?.contains(InteractionKind.AcceptDrop)
        ?: false

private fun successfulUpdateOutcome(
    state: SurfaceState,
    rejected: List<RejectedSurfaceField>,
): KadreResult<SurfaceUpdateOutcome> = KadreResult.Success(
    if (rejected.isEmpty()) {
        SurfaceUpdateOutcome.Applied(state)
    } else {
        SurfaceUpdateOutcome.PartiallyApplied(state, rejected)
    },
)

private fun invalidClearField(update: SurfaceUpdate): String? = when {
    update.cursor is PropertyChange.Clear -> "cursor"
    update.pointerCapture is PropertyChange.Clear -> "pointerCapture"
    update.hitTesting is PropertyChange.Clear -> "hitTesting"
    update.inputDefaultBehavior is PropertyChange.Clear -> "inputDefaultBehavior"
    else -> null
}
