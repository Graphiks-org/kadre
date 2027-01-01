package org.graphiks.kadre.win32

import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32ExclusiveWindowPresentationLease
import org.graphiks.kffi.win32.managed.Win32WindowPresentationCloseResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationFailure
import org.graphiks.kffi.win32.managed.Win32WindowPresentationOpenResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationReadback
import org.graphiks.kffi.win32.managed.Win32WindowPresentationReadbackResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationRestoreResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationSnapshot
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTarget
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTerminalRestoration
import org.graphiks.kffi.win32.managed.Win32WindowRect

/** Builds the complete HWND policy from the display target and the opening window snapshot. */
internal fun interface Win32ExclusivePresentationTargetFactory {
    fun create(
        target: Win32ExclusiveTarget,
        initial: Win32WindowPresentationSnapshot,
        visible: Boolean,
    ): Win32WindowPresentationTarget
}

/** The display session and HWND lease factory shared by one owner-thread controller. */
internal class Win32ExclusiveServices(
    val session: Win32ExclusiveSession,
    val windowLeases: Win32ExclusivePresentationLeaseFactory,
    val presentationTargets: Win32ExclusivePresentationTargetFactory =
        Win32ExclusivePresentationTargetFactory(::win32ExclusivePresentationTarget),
)

/** Allocates one window's exclusive services, or null when public exclusive requests are unsupported. */
internal fun interface Win32ExclusiveServicesFactory {
    fun create(
        displayTracker: Win32DisplayTracker,
        recoveries: Win32ExclusiveRecoveryRegistry,
    ): Win32ExclusiveServices?
}

/**
 * Wires the real KFFI services for one window: a display-mode session that resolves its target
 * from the shared display tracker and opens KFFI display-mode leases, plus the KFFI HWND
 * presentation lease opener. Construction performs no native call; every lease opens lazily on
 * the owner thread when a request actually runs.
 */
internal fun win32KffiExclusiveServices(
    displayTracker: Win32DisplayTracker,
    recoveries: Win32ExclusiveRecoveryRegistry,
): Win32ExclusiveServices = Win32ExclusiveServices(
    session = Win32ExclusiveSession(
        resolver = Win32ExclusiveDisplayResolver(displayTracker),
        recoveries = recoveries,
    ),
    windowLeases = Win32ExclusivePresentationLeaseFactory(::openWin32ExclusivePresentation),
)

/**
 * Composes one display-mode session and one HWND presentation lease.
 *
 * Entry opens the window lease first, then lets the display session resolve and open its exact
 * target, and finally presents the bounds carried by that active target. The display session is
 * certified again after presentation. Exit restores the HWND, releases the display even after a
 * partial window restoration, and closes the window lease only when both restorations are
 * terminal. A lease whose cleanup is not certified remains owned by the controller or by the
 * display session for the next request.
 *
 * Every call is confined to the HWND owner thread. The controller does not resolve a second
 * target: [Win32ExclusiveSession.activeTarget] is the only source of presentation bounds and mode
 * identity.
 */
internal class Win32ExclusiveController(
    private val hwnd: () -> Long,
    private val services: Win32ExclusiveServices,
    private val windowBounds: () -> Win32WindowRect?,
    private val visible: () -> Boolean,
    private val borderlessActive: () -> Boolean = { false },
) {
    private sealed interface State {
        data object Idle : State

        data class Active(
            val target: Win32ExclusiveTarget,
            val windowLease: Win32ExclusiveWindowPresentationLease,
            val presented: Win32WindowPresentationReadback,
        ) : State

        data class Recovery(
            val windowLease: Win32ExclusiveWindowPresentationLease?,
        ) : State
    }

    private class CleanupOutcome(
        val failures: List<String>,
        val windowLease: Win32ExclusiveWindowPresentationLease?,
        val displayPending: Boolean,
    ) {
        val retained: Boolean get() = windowLease != null || displayPending
    }

    private var state: State = State.Idle
    private var closed: Boolean = false

    val isActive: Boolean
        get() = state is State.Active && services.session.isActive

    val isRecovery: Boolean
        get() = state is State.Recovery || services.session.isRecovery

    fun enter(request: FullscreenMode.Exclusive): RequestResult<Unit> {
        if (closed) {
            return RequestResult.Failure(RequestError.Invalid(WINDOW_CLOSED))
        }
        val isVisible = try {
            visible()
        } catch (failure: RuntimeException) {
            return controllerPlatform(failure.message ?: failure.toString())
        }
        if (!isVisible) {
            return RequestResult.Failure(RequestError.Invalid(VISIBLE_REQUIRED))
        }
        if (borderlessActive()) {
            return RequestResult.Failure(RequestError.Invalid(BORDERLESS_ACTIVE))
        }

        val current = state
        if (current is State.Active && services.session.isActive) {
            return reenter(current, request)
        }
        if (current !is State.Idle || services.session.isActive || services.session.isRecovery) {
            val restored = exit()
            if (restored is RequestResult.Failure) return restored
            // Cleanup can restore the opening visibility. Check the live value before new work.
            val visibleAfterCleanup = try {
                visible()
            } catch (failure: RuntimeException) {
                return controllerPlatform(failure.message ?: failure.toString())
            }
            if (!visibleAfterCleanup) {
                return RequestResult.Failure(RequestError.Invalid(VISIBLE_REQUIRED))
            }
            return open(request, visibleAfterCleanup)
        }
        return open(request, isVisible)
    }

    fun exit(): RequestResult<Unit> {
        if (closed) return RequestResult.Success(Unit)
        val windowLease = when (val current = state) {
            is State.Active -> current.windowLease
            is State.Recovery -> current.windowLease
            State.Idle -> null
        }
        if (windowLease == null && !services.session.isActive && !services.session.isRecovery) {
            state = State.Idle
            return RequestResult.Success(Unit)
        }
        val outcome = cleanup(windowLease)
        applyCleanup(outcome)
        return if (!outcome.retained && outcome.failures.isEmpty()) {
            RequestResult.Success(Unit)
        } else {
            controllerPlatform(cleanupMessage(outcome))
        }
    }

    /** Terminally closes both owners, transferring an unconfirmed display lease to its registry. */
    fun close(): List<String> {
        if (closed) return emptyList()
        closed = true
        val windowLease = when (val current = state) {
            is State.Active -> current.windowLease
            is State.Recovery -> current.windowLease
            State.Idle -> null
        }
        state = State.Idle
        val failures = mutableListOf<String>()
        if (windowLease != null) {
            closeWindowLease(windowLease, failures)
        }
        val displayFailures = try {
            services.session.close()
        } catch (failure: RuntimeException) {
            listOf(failure.message ?: failure.toString())
        }
        failures += displayFailures
        return failures
    }

    private fun reenter(
        active: State.Active,
        request: FullscreenMode.Exclusive,
    ): RequestResult<Unit> {
        val entered = enterDisplay(request)
        if (entered is RequestResult.Failure) return entered
        val target = services.session.activeTarget
        if (target != active.target) {
            return RequestResult.Failure(
                RequestError.Invalid("another exclusive display target is already active"),
            )
        }
        val readback = try {
            active.windowLease.readback()
        } catch (failure: RuntimeException) {
            return controllerPlatform(failure.message ?: failure.toString())
        }
        val certified = readback is Win32WindowPresentationReadbackResult.Readback &&
            readback.value == active.presented
        return if (certified) {
            RequestResult.Success(Unit)
        } else {
            controllerPlatform(
                "the exclusive HWND presentation on display ${target.deviceName} no longer " +
                    "reads back as presented: $readback",
            )
        }
    }

    private fun open(
        request: FullscreenMode.Exclusive,
        isVisible: Boolean,
    ): RequestResult<Unit> {
        val opened = try {
            services.windowLeases.open(hwnd())
        } catch (failure: RuntimeException) {
            return controllerPlatform(failure.message ?: failure.toString())
        }
        if (opened !is Win32WindowPresentationOpenResult.Opened) {
            return windowOpenError(opened)
        }
        val windowLease = opened.lease
        val entered = enterDisplay(request)
        if (entered is RequestResult.Failure) {
            return rollback(windowLease, entered)
        }
        val target = services.session.activeTarget
        if (target == null) {
            return rollback(
                windowLease,
                controllerPlatform("the display session opened without an active target"),
            )
        }
        val presentationTarget = try {
            services.presentationTargets.create(target, windowLease.initial, isVisible)
        } catch (failure: IllegalArgumentException) {
            return rollback(
                windowLease,
                RequestResult.Failure(
                    RequestError.Invalid(failure.message ?: "invalid Win32 presentation target"),
                ),
            )
        } catch (failure: RuntimeException) {
            return rollback(
                windowLease,
                controllerPlatform(failure.message ?: failure.toString()),
            )
        }
        val presented = try {
            windowLease.present(presentationTarget)
        } catch (failure: RuntimeException) {
            return rollback(
                windowLease,
                controllerPlatform(failure.message ?: failure.toString()),
            )
        }
        if (presented !is Win32WindowPresentationResult.Presented) {
            return rollback(windowLease, presentationError(presented))
        }
        val certified = try {
            services.session.certifyActive()
        } catch (failure: RuntimeException) {
            return rollback(
                windowLease,
                controllerPlatform(failure.message ?: failure.toString()),
            )
        }
        if (certified is RequestResult.Failure) {
            return rollback(windowLease, certified)
        }
        state = State.Active(target, windowLease, presented.readback)
        return RequestResult.Success(Unit)
    }

    private fun enterDisplay(request: FullscreenMode.Exclusive): RequestResult<Unit> = try {
        services.session.enter(windowBounds(), request)
    } catch (failure: RuntimeException) {
        controllerPlatform(failure.message ?: failure.toString())
    }

    private fun rollback(
        windowLease: Win32ExclusiveWindowPresentationLease,
        original: RequestResult.Failure,
    ): RequestResult.Failure {
        val outcome = cleanup(windowLease)
        applyCleanup(outcome)
        return if (outcome.retained || outcome.failures.isNotEmpty()) {
            controllerPlatform(
                (listOf(original.error.message) + outcome.failures).joinToString("; "),
            )
        } else {
            original
        }
    }

    /** Restores the window, releases the display, then closes the window lease when possible. */
    private fun cleanup(
        windowLease: Win32ExclusiveWindowPresentationLease?,
    ): CleanupOutcome {
        val failures = mutableListOf<String>()
        var retainedWindow = windowLease
        var windowCertified = windowLease == null
        if (windowLease != null) {
            val restored = try {
                windowLease.restore()
            } catch (failure: RuntimeException) {
                failures += failure.message ?: failure.toString()
                null
            }
            when (restored) {
                is Win32WindowPresentationRestoreResult.Restored -> windowCertified = true
                is Win32WindowPresentationRestoreResult.PartiallyRestored -> {
                    failures += restored.failures.map(::formatWindowFailure)
                    if (restored.failures.isEmpty()) {
                        failures += "restoreWindow: restoration was not certified"
                    }
                }
                Win32WindowPresentationRestoreResult.WindowGone -> windowCertified = true
                Win32WindowPresentationRestoreResult.Closed -> {
                    failures += "restoreWindow: the window presentation lease is already closed"
                    windowCertified = true
                }
                Win32WindowPresentationRestoreResult.WrongThread -> {
                    failures += "restoreWindow: not on the HWND owner thread"
                }
                null -> windowCertified = false
            }
        }

        val displayResult = try {
            services.session.exit()
        } catch (failure: RuntimeException) {
            failures += failure.message ?: failure.toString()
            null
        }
        if (displayResult is RequestResult.Failure) {
            failures += displayResult.error.message
        }
        val displayPending = services.session.isActive || services.session.isRecovery
        if (displayPending && displayResult is RequestResult.Success) {
            failures += RECOVERY_INCOMPLETE
        }

        val leaseToClose = retainedWindow
        if (windowCertified && !displayPending && leaseToClose != null) {
            if (closeWindowLease(leaseToClose, failures)) {
                retainedWindow = null
            }
        }
        return CleanupOutcome(failures.toList(), retainedWindow, displayPending)
    }

    /** Returns true only for a cached terminal close; retryable close outcomes retain the lease. */
    private fun closeWindowLease(
        lease: Win32ExclusiveWindowPresentationLease,
        failures: MutableList<String>,
    ): Boolean {
        val result = try {
            lease.close()
        } catch (failure: RuntimeException) {
            failures += failure.message ?: failure.toString()
            return false
        }
        return when (result) {
            is Win32WindowPresentationCloseResult.Terminated -> {
                failures += terminalRestorationFailures(result.restoration)
                failures += result.cleanupFailures.map(::formatWindowFailure)
                true
            }
            Win32WindowPresentationCloseResult.Closing -> {
                failures += "closeWindow: terminal close is already in progress"
                false
            }
            Win32WindowPresentationCloseResult.WrongThread -> {
                failures += "closeWindow: not on the HWND owner thread; the window lease is still open"
                false
            }
        }
    }

    private fun applyCleanup(outcome: CleanupOutcome) {
        state = if (outcome.retained) {
            State.Recovery(outcome.windowLease)
        } else {
            State.Idle
        }
    }

    private fun cleanupMessage(outcome: CleanupOutcome): String =
        outcome.failures.joinToString("; ").ifEmpty { RECOVERY_INCOMPLETE }
}

/** Uses the resolved monitor rectangle and the same popup/frame policy as borderless fullscreen. */
internal fun win32ExclusivePresentationTarget(
    target: Win32ExclusiveTarget,
    initial: Win32WindowPresentationSnapshot,
    visible: Boolean,
): Win32WindowPresentationTarget {
    val extendedStyle = win32BorderlessExtendedStyle(initial.properties.extendedStyle)
    val popupStyle = win32BorderlessStyle(initial.properties.style)
    val style = if (visible) {
        popupStyle or WIN32_WS_VISIBLE
    } else {
        popupStyle and WIN32_WS_VISIBLE.inv()
    }
    return Win32WindowPresentationTarget(
        bounds = target.presentationBounds,
        style = style,
        extendedStyle = extendedStyle,
        visible = visible,
        topmost = (extendedStyle and WS_EX_TOPMOST) != 0,
    )
}

private fun windowOpenError(
    result: Win32WindowPresentationOpenResult,
): RequestResult.Failure = when (result) {
    is Win32WindowPresentationOpenResult.Opened ->
        error("an opened window lease is not an error")
    Win32WindowPresentationOpenResult.UnavailablePlatform ->
        RequestResult.Failure(RequestError.Unsupported(WINDOW_LEASE_UNAVAILABLE))
    Win32WindowPresentationOpenResult.WrongThread ->
        RequestResult.Failure(RequestError.Invalid(WINDOW_LEASE_WRONG_THREAD))
    Win32WindowPresentationOpenResult.DuplicateWindowLease ->
        controllerPlatform(DUPLICATE_WINDOW_LEASE)
    Win32WindowPresentationOpenResult.WindowGone -> controllerPlatform(WINDOW_GONE)
    is Win32WindowPresentationOpenResult.Failed ->
        controllerPlatform(
            result.failure.code.toUInt().toLong(),
            formatWindowFailure(result.failure),
        )
}

private fun presentationError(
    result: Win32WindowPresentationResult,
): RequestResult.Failure = when (result) {
    is Win32WindowPresentationResult.Presented -> error("a presented result is not an error")
    Win32WindowPresentationResult.WindowGone -> controllerPlatform(WINDOW_GONE)
    Win32WindowPresentationResult.Closed -> controllerPlatform(LEASE_CLOSED)
    Win32WindowPresentationResult.WrongThread ->
        RequestResult.Failure(RequestError.Invalid(PRESENT_WRONG_THREAD))
    is Win32WindowPresentationResult.TargetReadbackMismatch -> controllerPlatform(
        "TargetReadbackMismatch: expected ${result.expected}, read back ${result.actual}",
    )
    is Win32WindowPresentationResult.Failed -> controllerPlatform(
        result.failure.code.toUInt().toLong(),
        formatWindowFailure(result.failure),
    )
}

private fun terminalRestorationFailures(
    restoration: Win32WindowPresentationTerminalRestoration,
): List<String> = when (restoration) {
    Win32WindowPresentationTerminalRestoration.NotRequired,
    is Win32WindowPresentationTerminalRestoration.Restored,
    -> emptyList()
    is Win32WindowPresentationTerminalRestoration.PartiallyRestored -> {
        val failures = restoration.failures.map(::formatWindowFailure)
        if (failures.isEmpty()) {
            listOf("closeWindow: restoration was not certified")
        } else {
            failures
        }
    }
    Win32WindowPresentationTerminalRestoration.WindowGone ->
        listOf("closeWindow: the window no longer exists")
}

private fun formatWindowFailure(failure: Win32WindowPresentationFailure): String =
    "${failure.operation}: ${failure.message} (0x${failure.code.toUInt().toString(16)})"

private fun controllerPlatform(
    message: String,
): RequestResult.Failure = controllerPlatform(0L, message)

private fun controllerPlatform(
    code: Long,
    message: String,
): RequestResult.Failure = RequestResult.Failure(RequestError.Platform(code, message))

private const val WIN32_WS_VISIBLE: Int = 0x10000000
private const val WINDOW_CLOSED: String = "the Win32 window is closed"
private const val VISIBLE_REQUIRED: String = "exclusive fullscreen requires a visible window"
private const val BORDERLESS_ACTIVE: String =
    "borderless fullscreen is active; call setFullscreen(null) before requesting exclusive fullscreen"
private const val RECOVERY_INCOMPLETE: String =
    "exclusive cleanup from an earlier request is still incomplete"
private const val WINDOW_LEASE_UNAVAILABLE: String =
    "exclusive window presentation is unavailable on this platform"
private const val WINDOW_LEASE_WRONG_THREAD: String =
    "exclusive window presentation must be opened on the HWND owner thread"
private const val DUPLICATE_WINDOW_LEASE: String =
    "DuplicateWindowLease: an exclusive window presentation lease already exists for this HWND"
private const val WINDOW_GONE: String = "WindowGone: the HWND no longer exists"
private const val LEASE_CLOSED: String = "Closed: the window presentation lease is already closed"
private const val PRESENT_WRONG_THREAD: String =
    "exclusive presentation must run on the HWND owner thread"
