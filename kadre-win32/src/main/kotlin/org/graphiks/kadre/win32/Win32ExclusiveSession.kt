package org.graphiks.kadre.win32

import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeFailure
import org.graphiks.kffi.win32.managed.Win32DisplayModeLease
import org.graphiks.kffi.win32.managed.Win32DisplayModeLeaseOpenResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal
import org.graphiks.kffi.win32.managed.Win32DisplaySettings
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32WindowRect

/** Opens the KFFI display-mode lease for one resolved native target. */
internal fun interface Win32ExclusiveLeaseFactory {
    fun open(target: Win32ExclusiveTarget): Win32DisplayModeLeaseOpenResult
}

/**
 * Owns the display-mode half of one exclusive-fullscreen session. Window presentation is composed
 * by the caller. Every unconfirmed restoration remains owned here or in [recoveries].
 */
internal class Win32ExclusiveSession(
    private val resolver: Win32ExclusiveTargetResolver,
    private val leases: Win32ExclusiveLeaseFactory = Win32ExclusiveLeaseFactory { target ->
        openKffiExclusiveLease(target)
    },
    private val recoveries: Win32ExclusiveRecoveryRegistry,
) {
    private sealed interface State {
        data object Idle : State
        data class Active(
            val target: Win32ExclusiveTarget,
            val lease: Win32DisplayModeLease,
        ) : State
        data class Recovery(val lease: Win32DisplayModeLease) : State
    }

    private var state: State = State.Idle
    private var closed: Boolean = false

    val isActive: Boolean get() = state is State.Active
    val isRecovery: Boolean get() = state is State.Recovery

    /**
     * The target whose display lease is actually open. A composer must use this value rather than
     * resolving the request again, since a fresh topology read could select another target.
     */
    val activeTarget: Win32ExclusiveTarget?
        get() = (state as? State.Active)?.target

    /** Certifies the already-open display lease without resolving the request a second time. */
    fun certifyActive(): RequestResult<Unit> {
        val active = state as? State.Active
            ?: return RequestResult.Failure(
                RequestError.Invalid("no Win32 exclusive display session is active"),
            )
        return certify(active)
    }

    fun enter(
        windowBounds: Win32WindowRect?,
        request: FullscreenMode.Exclusive,
    ): RequestResult<Unit> {
        if (closed) {
            return RequestResult.Failure(RequestError.Invalid("the Win32 window is closed"))
        }
        if (state is State.Recovery) {
            val restored = exit()
            if (restored is RequestResult.Failure) return restored
        }
        val target = when (val resolved = resolver.resolve(windowBounds, request)) {
            is RequestResult.Failure -> return resolved
            is RequestResult.Success -> resolved.value
        }
        val current = state
        if (current is State.Active) return reenter(current, target)
        return open(target)
    }

    fun exit(): RequestResult<Unit> {
        if (closed) return RequestResult.Success(Unit)
        val lease = currentLease() ?: return RequestResult.Success(Unit)
        val result = try {
            lease.release()
        } catch (failure: RuntimeException) {
            state = State.Recovery(lease)
            return platformMessage(0L, failure.message ?: failure.toString())
        }
        return when (result.terminal) {
            is Win32DisplayModeTerminal.Restored -> {
                state = State.Idle
                if (result.failures.isEmpty()) {
                    RequestResult.Success(Unit)
                } else {
                    platformFailures(result.failures)
                }
            }
            is Win32DisplayModeTerminal.Applied,
            Win32DisplayModeTerminal.Unknown,
            -> {
                state = State.Recovery(lease)
                platformFailures(result.failures, result.terminal)
            }
        }
    }

    /** Attempts one final release and transfers every unconfirmed owner to [recoveries]. */
    fun close(): List<String> {
        if (closed) return emptyList()
        closed = true
        val lease = currentLease()
        state = State.Idle
        if (lease == null) return emptyList()
        val result = try {
            lease.release()
        } catch (failure: RuntimeException) {
            recoveries.add(lease)
            return listOf(failure.message ?: failure.toString())
        }
        val failures = displayMessages(result.failures, result.terminal)
        if (result.terminal !is Win32DisplayModeTerminal.Restored) recoveries.add(lease)
        return failures
    }

    private fun reenter(
        active: State.Active,
        target: Win32ExclusiveTarget,
    ): RequestResult<Unit> {
        if (active.target != target) {
            return RequestResult.Failure(
                RequestError.Invalid("another exclusive display target is already active"),
            )
        }
        return certify(active)
    }

    private fun certify(active: State.Active): RequestResult<Unit> {
        val terminal = try {
            active.lease.readback().terminal
        } catch (failure: RuntimeException) {
            return platformMessage(0L, failure.message ?: failure.toString())
        }
        return if (terminal == Win32DisplayModeTerminal.Applied(active.target.mode.key)) {
            RequestResult.Success(Unit)
        } else {
            platformMessage(
                0L,
                "the active display mode ${active.target.mode.key} diverged: $terminal",
            )
        }
    }

    private fun open(target: Win32ExclusiveTarget): RequestResult<Unit> {
        val opened = try {
            leases.open(target)
        } catch (failure: RuntimeException) {
            return platformMessage(0L, failure.message ?: failure.toString())
        }
        return when (opened) {
            is Win32DisplayModeLeaseOpenResult.Opened -> certifyOpened(target, opened.lease)
            is Win32DisplayModeLeaseOpenResult.FailedBeforeApply ->
                platformFailures(listOf(opened.failure))
            is Win32DisplayModeLeaseOpenResult.FailedAfterApply -> {
                val recovery = opened.recovery
                state = if (recovery == null) State.Idle else State.Recovery(recovery)
                platformFailures(
                    listOf(opened.failure) + opened.cleanup.failures,
                    opened.terminal,
                )
            }
        }
    }

    private fun certifyOpened(
        target: Win32ExclusiveTarget,
        lease: Win32DisplayModeLease,
    ): RequestResult<Unit> {
        val readback = try {
            lease.readback().terminal
        } catch (failure: RuntimeException) {
            failure
        }
        val terminal = readback as? Win32DisplayModeTerminal
        if (terminal == Win32DisplayModeTerminal.Applied(target.mode.key)) {
            state = State.Active(target, lease)
            return RequestResult.Success(Unit)
        }
        val reason = "opened display mode ${target.mode.key} was not certified: $readback"
        val cleanup = try {
            lease.release()
        } catch (failure: RuntimeException) {
            state = State.Recovery(lease)
            return platformMessage(
                0L,
                "$reason; ${failure.message ?: failure.toString()}",
            )
        }
        state = if (cleanup.terminal is Win32DisplayModeTerminal.Restored) {
            State.Idle
        } else {
            State.Recovery(lease)
        }
        val code = cleanup.failures.firstOrNull()?.code?.toUInt()?.toLong() ?: 0L
        val messages = listOf(reason) + displayMessages(cleanup.failures, cleanup.terminal)
        return platformMessage(code, messages.joinToString("; "))
    }

    private fun currentLease(): Win32DisplayModeLease? = when (val current = state) {
        State.Idle -> null
        is State.Active -> current.lease
        is State.Recovery -> current.lease
    }
}

private fun openKffiExclusiveLease(
    target: Win32ExclusiveTarget,
): Win32DisplayModeLeaseOpenResult {
    val display = Win32Displays.snapshot().firstOrNull {
        it.monitor == target.monitor &&
            it.deviceName == target.deviceName &&
            Win32DisplaySample.from(it).bounds() == target.bounds
    } ?: throw IllegalStateException("the exclusive display changed before opening its lease")
    val expected = target.mode
    val mode = display.modes.firstOrNull {
        it.key == expected.key &&
            it.width == expected.width &&
            it.height == expected.height &&
            it.hz == expected.hz &&
            it.bits == expected.bits
    } ?: throw IllegalStateException("the exclusive display mode changed before opening its lease")
    return Win32DisplaySettings.openLease(display, mode)
}

private fun platformFailures(
    failures: List<Win32DisplayModeFailure>,
    terminal: Win32DisplayModeTerminal? = null,
): RequestResult<Unit> {
    val code = failures.firstOrNull()?.code?.toUInt()?.toLong() ?: 0L
    val message = displayMessages(failures, terminal).joinToString("; ")
        .ifEmpty { "Win32 exclusive fullscreen request failed" }
    return platformMessage(code, message)
}

private fun platformMessage(code: Long, message: String): RequestResult<Unit> =
    RequestResult.Failure(RequestError.Platform(code, message))

private fun displayMessages(
    failures: List<Win32DisplayModeFailure>,
    terminal: Win32DisplayModeTerminal?,
): List<String> {
    val messages = failures.map(::formatWin32DisplayFailure).toMutableList()
    if (terminal != null && terminal !is Win32DisplayModeTerminal.Restored && messages.isEmpty()) {
        messages += "display-mode restoration was not certified: $terminal"
    }
    return messages
}
