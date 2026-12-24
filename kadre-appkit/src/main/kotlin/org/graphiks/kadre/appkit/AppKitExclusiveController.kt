@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.appkit.AppKitDisplayServices
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLease
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLeaseOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeFailure
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayTerminal
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationCloseResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationFailure
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationLease
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadback
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadbackResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationRestoreResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationServices
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationTerminalRestoration

/** Opens the kffi window-presentation lease for one window; a seam so tests can supply fakes. */
internal fun interface AppKitWindowLeaseFactory {
    fun openWindow(window: NSWindow): ExclusiveWindowPresentationOpenResult
}

/** Opens the kffi exclusive display lease for one display and native mode identity. */
internal fun interface AppKitDisplayLeaseFactory {
    fun openDisplay(
        displayId: Int,
        modeIdentity: Long,
    ): ExclusiveDisplayLeaseOpenResult
}

/** The production factories: both delegate straight to the published kffi snapshot. */
internal object AppKitKffiExclusiveLeaseFactory : AppKitWindowLeaseFactory, AppKitDisplayLeaseFactory {
    override fun openWindow(window: NSWindow): ExclusiveWindowPresentationOpenResult =
        ExclusiveWindowPresentationServices.open(window)

    override fun openDisplay(displayId: Int, modeIdentity: Long): ExclusiveDisplayLeaseOpenResult =
        AppKitDisplayServices.openExclusiveLease(displayId, modeIdentity)
}

/** Everything one window's exclusive controller needs, with the platform gate injectable for tests. */
internal class AppKitExclusiveServices(
    val targets: AppKitExclusiveTargetResolver,
    val windowLeases: AppKitWindowLeaseFactory,
    val displayLeases: AppKitDisplayLeaseFactory,
    val recoveries: AppKitExclusiveRecoveryRegistry,
    val isMacOs26OrLater: () -> Boolean = ::appKitIsMacOs26OrLater,
)

/**
 * Composes the kffi window-presentation lease and the exclusive display lease of one window into a
 * single exclusive-fullscreen session with explicit entry, exit, rollback and recovery ordering.
 *
 * The states are `Idle` (nothing outstanding), `Active` (both leases owned and the presentation
 * certified current) and `Recovery` (a previous entry or exit failed and at least one lease still
 * needs restoration or release; no new presentation may start until cleanup succeeds). Entry
 * resolves the target before any mutation, then opens the window lease, then the display lease,
 * then presents; `Active` is stored only after the presented readback and a display readback
 * certifying `Captured(target.modeIdentity)`. Every failure after mutation rolls back in
 * window-then-display order and never discards a lease whose release is unconfirmed.
 *
 * Not thread-safe: every call must be made on the AppKit main thread, matching the event loop that
 * owns the window, like the recovery registry it feeds.
 */
internal class AppKitExclusiveController(
    private val window: NSWindow,
    private val services: AppKitExclusiveServices,
    private val borderlessActive: () -> Boolean,
) {
    private sealed interface State {
        data object Idle : State

        data class Active(
            val target: AppKitExclusiveTarget,
            val windowLease: ExclusiveWindowPresentationLease,
            val displayLease: ExclusiveDisplayLease,
            val presented: ExclusiveWindowPresentationReadback,
        ) : State

        data class Recovery(
            val windowLease: ExclusiveWindowPresentationLease?,
            val displayLease: ExclusiveDisplayLease?,
        ) : State
    }

    /** The outcome of one cleanup pass: every observed failure and the leases still owned. */
    private class CleanupOutcome(
        val failures: List<String>,
        val windowLease: ExclusiveWindowPresentationLease?,
        val displayLease: ExclusiveDisplayLease?,
    ) {
        val retained: Boolean
            get() = windowLease != null || displayLease != null
    }

    private var state: State = State.Idle
    private var closed: Boolean = false

    val isActive: Boolean
        get() = state is State.Active

    val isRecovery: Boolean
        get() = state is State.Recovery

    fun enter(request: FullscreenMode.Exclusive, visible: Boolean): RequestResult<Unit> {
        if (closed) {
            return RequestResult.Failure(RequestError.Invalid(WINDOW_CLOSED))
        }
        if (!services.isMacOs26OrLater()) {
            return RequestResult.Failure(RequestError.Unsupported(MAC_OS_26_REQUIRED))
        }
        if (!visible) {
            return RequestResult.Failure(RequestError.Invalid(VISIBLE_REQUIRED))
        }
        if (borderlessActive()) {
            return RequestResult.Failure(RequestError.Invalid(BORDERLESS_ACTIVE))
        }
        when (val current = state) {
            is State.Recovery -> {
                // A later request retries the outstanding cleanup before any new work; a new
                // presentation is forbidden while recovery is incomplete.
                val outcome = cleanup(current.windowLease, current.displayLease)
                applyCleanup(outcome)
                if (outcome.retained || outcome.failures.isNotEmpty()) {
                    return RequestResult.Failure(RequestError.Platform(0L, cleanupMessage(outcome)))
                }
            }
            is State.Active -> return reenter(current, request)
            State.Idle -> Unit
        }
        val target = when (val resolved = services.targets.resolve(window.screen(), request)) {
            is RequestResult.Failure -> return resolved
            is RequestResult.Success -> resolved.value
        }
        return open(target)
    }

    /**
     * Leaves the exclusive session: restore the window, release the display even when the
     * restoration is partial, and terminally close the window lease only after certified
     * restoration and terminal display release. Returns `Success` only when no presentation or
     * retryable lease remains and every outcome is clean; otherwise every retryable lease is
     * preserved in `Recovery` and the aggregated failures are returned as `Platform`.
     */
    fun exit(): RequestResult<Unit> {
        if (closed) {
            return RequestResult.Success(Unit)
        }
        val current = state
        val windowLease = when (current) {
            is State.Active -> current.windowLease
            is State.Recovery -> current.windowLease
            State.Idle -> null
        }
        val displayLease = when (current) {
            is State.Active -> current.displayLease
            is State.Recovery -> current.displayLease
            State.Idle -> null
        }
        if (windowLease == null && displayLease == null) {
            return RequestResult.Success(Unit)
        }
        val outcome = cleanup(windowLease, displayLease)
        applyCleanup(outcome)
        return if (!outcome.retained && outcome.failures.isEmpty()) {
            RequestResult.Success(Unit)
        } else {
            RequestResult.Failure(RequestError.Platform(0L, cleanupMessage(outcome)))
        }
    }

    /**
     * Best-effort terminal cleanup for window destruction: terminally close the window lease,
     * attempt the display release once, and transfer a still-unreleased display lease to the host
     * recovery registry rather than dropping it. Ownership is cleared either way, every observed
     * failure is aggregated into the returned list, and later calls do no work.
     */
    fun close(): List<String> {
        closed = true
        val current = state
        // Clearing ownership is what makes later calls no-ops: with no leases held there is
        // nothing left to close, release or transfer, so close stays idempotent.
        state = State.Idle
        val failures = mutableListOf<String>()
        val windowLease = when (current) {
            is State.Active -> current.windowLease
            is State.Recovery -> current.windowLease
            State.Idle -> null
        }
        val displayLease = when (current) {
            is State.Active -> current.displayLease
            is State.Recovery -> current.displayLease
            State.Idle -> null
        }
        if (windowLease != null) {
            when (val closeResult = windowLease.close()) {
                is ExclusiveWindowPresentationCloseResult.Terminated -> {
                    failures += terminalRestorationFailures(closeResult.restoration)
                    failures += closeResult.cleanupFailures.map(::formatWindowFailure)
                }
                ExclusiveWindowPresentationCloseResult.Closing -> {
                    failures += "closeWindow: terminal close is already in progress"
                }
                ExclusiveWindowPresentationCloseResult.WrongThread -> {
                    failures += "closeWindow: not on the AppKit main thread; the window lease is still open"
                }
            }
        }
        if (displayLease != null) {
            val released = displayLease.release()
            failures += released.failures.map(::formatDisplayFailure)
            if (released.terminal !is ExclusiveDisplayTerminal.Released) {
                services.recoveries.add(displayLease)
            }
        }
        return failures
    }

    /** A request while `Active`: the same target is a certified no-op, a different one is refused. */
    private fun reenter(active: State.Active, request: FullscreenMode.Exclusive): RequestResult<Unit> {
        val target = when (val resolved = services.targets.resolve(window.screen(), request)) {
            is RequestResult.Failure -> return resolved
            is RequestResult.Success -> resolved.value
        }
        if (target != active.target) {
            return RequestResult.Failure(RequestError.Invalid(alreadyActiveMessage(active.target)))
        }
        val windowReadback = active.windowLease.readback()
        val displayTerminal = active.displayLease.readback().terminal
        val windowCertifies = windowReadback is ExclusiveWindowPresentationReadbackResult.Readback &&
            windowReadback.value == active.presented
        val displayCertifies = displayTerminal == ExclusiveDisplayTerminal.Captured(active.target.modeIdentity)
        return if (windowCertifies && displayCertifies) {
            RequestResult.Success(Unit)
        } else {
            RequestResult.Failure(
                RequestError.Platform(0L, divergedMessage(active.target, windowReadback, displayTerminal)),
            )
        }
    }

    /** A fresh entry: open the window lease, then the display lease, then present. */
    private fun open(target: AppKitExclusiveTarget): RequestResult<Unit> {
        val windowLease = when (val opened = services.windowLeases.openWindow(window)) {
            is ExclusiveWindowPresentationOpenResult.Opened -> opened.lease
            ExclusiveWindowPresentationOpenResult.UnavailablePlatform ->
                return RequestResult.Failure(RequestError.Unsupported(WINDOW_LEASE_UNAVAILABLE))
            ExclusiveWindowPresentationOpenResult.WrongThread ->
                return RequestResult.Failure(RequestError.Invalid(WINDOW_LEASE_WRONG_THREAD))
            ExclusiveWindowPresentationOpenResult.DuplicateWindowLease ->
                return RequestResult.Failure(RequestError.Platform(0L, DUPLICATE_WINDOW_LEASE))
            ExclusiveWindowPresentationOpenResult.WindowGone ->
                return RequestResult.Failure(RequestError.Platform(0L, WINDOW_GONE))
            is ExclusiveWindowPresentationOpenResult.Failed ->
                return RequestResult.Failure(RequestError.Platform(0L, formatWindowFailure(opened.failure)))
        }
        val displayLease = when (val opened = services.displayLeases.openDisplay(target.displayId, target.modeIdentity)) {
            is ExclusiveDisplayLeaseOpenResult.Opened -> opened.lease
            is ExclusiveDisplayLeaseOpenResult.FailedBeforeCapture ->
                return rollback(
                    windowLease,
                    null,
                    RequestResult.Failure(RequestError.Platform(0L, formatDisplayFailure(opened.failure))),
                )
            is ExclusiveDisplayLeaseOpenResult.FailedAfterCapture ->
                return rollback(
                    windowLease,
                    opened.recovery,
                    RequestResult.Failure(RequestError.Platform(0L, failedAfterCaptureMessage(opened))),
                )
        }
        return present(target, windowLease, displayLease)
    }

    private fun present(
        target: AppKitExclusiveTarget,
        windowLease: ExclusiveWindowPresentationLease,
        displayLease: ExclusiveDisplayLease,
    ): RequestResult<Unit> = when (val presented = windowLease.present(target.displayId)) {
        is ExclusiveWindowPresentationResult.Presented -> {
            val terminal = displayLease.readback().terminal
            if (terminal == ExclusiveDisplayTerminal.Captured(target.modeIdentity)) {
                state = State.Active(target, windowLease, displayLease, presented.readback)
                RequestResult.Success(Unit)
            } else {
                rollback(
                    windowLease,
                    displayLease,
                    RequestResult.Failure(RequestError.Platform(0L, uncertifiedCaptureMessage(target, terminal))),
                )
            }
        }
        is ExclusiveWindowPresentationResult.MissingTargetScreen ->
            rollback(
                windowLease,
                displayLease,
                RequestResult.Failure(RequestError.Invalid(missingScreenMessage(presented.displayId))),
            )
        ExclusiveWindowPresentationResult.WindowGone ->
            rollback(windowLease, displayLease, RequestResult.Failure(RequestError.Platform(0L, WINDOW_GONE)))
        ExclusiveWindowPresentationResult.Closed ->
            rollback(windowLease, displayLease, RequestResult.Failure(RequestError.Platform(0L, LEASE_CLOSED)))
        ExclusiveWindowPresentationResult.WrongThread ->
            rollback(windowLease, displayLease, RequestResult.Failure(RequestError.Invalid(PRESENT_WRONG_THREAD)))
        is ExclusiveWindowPresentationResult.TargetReadbackMismatch ->
            rollback(
                windowLease,
                displayLease,
                RequestResult.Failure(
                    RequestError.Platform(
                        0L,
                        "TargetReadbackMismatch: expected display ${presented.expectedDisplayId}," +
                            " read back ${presented.actualDisplayId}",
                    ),
                ),
            )
        is ExclusiveWindowPresentationResult.ExternalDivergence ->
            rollback(
                windowLease,
                displayLease,
                RequestResult.Failure(
                    RequestError.Platform(
                        0L,
                        "ExternalDivergence: expected ${presented.expected}, read back ${presented.actual}",
                    ),
                ),
            )
        is ExclusiveWindowPresentationResult.Failed ->
            rollback(
                windowLease,
                displayLease,
                RequestResult.Failure(RequestError.Platform(0L, formatWindowFailure(presented.failure))),
            )
    }

    /**
     * Rolls an entry failure back in window-then-display order. The original failure is returned
     * unchanged when cleanup is fully clean; any cleanup failure or retained lease turns the
     * answer into an aggregated `Platform` and moves the controller to `Recovery`.
     */
    private fun rollback(
        windowLease: ExclusiveWindowPresentationLease,
        displayLease: ExclusiveDisplayLease?,
        original: RequestResult.Failure,
    ): RequestResult.Failure {
        val outcome = cleanup(windowLease, displayLease)
        applyCleanup(outcome)
        return if (outcome.retained || outcome.failures.isNotEmpty()) {
            RequestResult.Failure(
                RequestError.Platform(0L, (listOf(original.error.message) + outcome.failures).joinToString("; ")),
            )
        } else {
            original
        }
    }

    /**
     * One cleanup pass over the held leases: restore the window, release the display even when the
     * restoration is partial, and terminally close the window lease only after certified
     * restoration and terminal display release. Every retryable lease is preserved in the outcome.
     */
    private fun cleanup(
        windowLease: ExclusiveWindowPresentationLease?,
        displayLease: ExclusiveDisplayLease?,
    ): CleanupOutcome {
        val failures = mutableListOf<String>()
        var retainedWindow = windowLease
        var retainedDisplay = displayLease
        var windowCertified = windowLease == null
        if (windowLease != null) {
            when (val restored = windowLease.restore()) {
                is ExclusiveWindowPresentationRestoreResult.Restored -> windowCertified = true
                is ExclusiveWindowPresentationRestoreResult.PartiallyRestored -> {
                    failures += restored.failures.map(::formatWindowFailure)
                }
                ExclusiveWindowPresentationRestoreResult.WindowGone -> windowCertified = true
                ExclusiveWindowPresentationRestoreResult.Closed -> {
                    failures += "restoreWindow: the window presentation lease is already closed"
                    windowCertified = true
                }
                ExclusiveWindowPresentationRestoreResult.WrongThread -> {
                    failures += "restoreWindow: not on the AppKit main thread"
                }
            }
        }
        if (displayLease != null) {
            val released = displayLease.release()
            failures += released.failures.map(::formatDisplayFailure)
            if (released.terminal is ExclusiveDisplayTerminal.Released) {
                retainedDisplay = null
            }
        }
        if (windowCertified && retainedDisplay == null && retainedWindow != null) {
            when (val closeResult = retainedWindow.close()) {
                is ExclusiveWindowPresentationCloseResult.Terminated -> {
                    failures += terminalRestorationFailures(closeResult.restoration)
                    failures += closeResult.cleanupFailures.map(::formatWindowFailure)
                    retainedWindow = null
                }
                ExclusiveWindowPresentationCloseResult.Closing -> {
                    failures += "closeWindow: terminal close is already in progress"
                }
                ExclusiveWindowPresentationCloseResult.WrongThread -> {
                    failures += "closeWindow: not on the AppKit main thread"
                }
            }
        }
        return CleanupOutcome(failures, retainedWindow, retainedDisplay)
    }

    private fun cleanupMessage(outcome: CleanupOutcome): String =
        outcome.failures.joinToString("; ").ifEmpty { RECOVERY_INCOMPLETE }

    private fun applyCleanup(outcome: CleanupOutcome) {
        state = if (outcome.retained) {
            State.Recovery(outcome.windowLease, outcome.displayLease)
        } else {
            State.Idle
        }
    }
}

private fun formatWindowFailure(failure: ExclusiveWindowPresentationFailure): String =
    "${failure.operation}: ${failure.message}"

private fun formatDisplayFailure(failure: ExclusiveDisplayNativeFailure): String =
    "${failure.operation}: ${failure.message}"

private fun terminalRestorationFailures(
    restoration: ExclusiveWindowPresentationTerminalRestoration,
): List<String> = when (restoration) {
    ExclusiveWindowPresentationTerminalRestoration.NotRequired -> emptyList()
    is ExclusiveWindowPresentationTerminalRestoration.Restored -> emptyList()
    is ExclusiveWindowPresentationTerminalRestoration.PartiallyRestored ->
        restoration.failures.map(::formatWindowFailure)
    ExclusiveWindowPresentationTerminalRestoration.WindowGone ->
        listOf("closeWindow: the window no longer exists")
}

private fun failedAfterCaptureMessage(result: ExclusiveDisplayLeaseOpenResult.FailedAfterCapture): String =
    (listOf(formatDisplayFailure(result.failure)) +
        result.cleanup.failures.map(::formatDisplayFailure) +
        "display terminal after cleanup: ${result.terminal}")
        .joinToString("; ")

private fun alreadyActiveMessage(target: AppKitExclusiveTarget): String =
    "an exclusive presentation is already active on display ${target.displayId};" +
        " call setFullscreen(null) before requesting a different exclusive mode"

private fun divergedMessage(
    target: AppKitExclusiveTarget,
    windowReadback: ExclusiveWindowPresentationReadbackResult,
    displayTerminal: ExclusiveDisplayTerminal,
): String =
    "the exclusive presentation on display ${target.displayId} no longer reads back as presented" +
        " (window readback: $windowReadback, display terminal: $displayTerminal)"

private fun uncertifiedCaptureMessage(target: AppKitExclusiveTarget, terminal: ExclusiveDisplayTerminal): String =
    "Readback: the display lease on display ${target.displayId} did not certify capture of mode" +
        " ${target.modeIdentity} after presentation (terminal: $terminal)"

private fun missingScreenMessage(displayId: Int): String =
    "the target display $displayId has no screen for this window"

private const val WINDOW_CLOSED: String =
    "the window is closed"
private const val MAC_OS_26_REQUIRED: String =
    "AppKit exclusive fullscreen requires macOS 26 or later"
private const val VISIBLE_REQUIRED: String =
    "exclusive fullscreen requires a visible window"
private const val BORDERLESS_ACTIVE: String =
    "borderless fullscreen is active; call setFullscreen(null) before requesting exclusive fullscreen"
private const val RECOVERY_INCOMPLETE: String =
    "exclusive cleanup from an earlier request is still incomplete"
private const val WINDOW_LEASE_UNAVAILABLE: String =
    "exclusive window presentation is unavailable on this platform"
private const val WINDOW_LEASE_WRONG_THREAD: String =
    "exclusive window presentation must be opened on the AppKit main thread"
private const val DUPLICATE_WINDOW_LEASE: String =
    "DuplicateWindowLease: an exclusive window presentation lease already exists for this window"
private const val WINDOW_GONE: String =
    "WindowGone: the window no longer exists"
private const val LEASE_CLOSED: String =
    "Closed: the window presentation lease is already closed"
private const val PRESENT_WRONG_THREAD: String =
    "exclusive presentation must run on the AppKit main thread"
