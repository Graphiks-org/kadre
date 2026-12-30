package org.graphiks.kadre.win32

import org.graphiks.kffi.win32.managed.Win32DisplayModeFailure
import org.graphiks.kffi.win32.managed.Win32DisplayModeLease
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal

/** Failures and remaining owners from one recovery pass. */
internal data class Win32ExclusiveRecoveryReport(
    val failures: List<String>,
    val pendingCount: Int,
)

/**
 * Retains display leases until restoration is certified. Owner-loop-thread confined, like the
 * KFFI leases themselves; no pending owner is discarded after a failed or divergent readback.
 */
internal class Win32ExclusiveRecoveryRegistry(
    private val nowNanos: () -> Long,
) {
    private class PendingLease(
        val lease: Win32DisplayModeLease,
        var nextAttemptNanos: Long,
    )

    private val pending = mutableListOf<PendingLease>()

    val pendingCount: Int get() = pending.size

    /**
     * Nanoseconds until the earliest retry, coerced to zero when due, or null when no lease is
     * pending. The injected clock is shared with [retry], so the pump cannot mix clock epochs.
     */
    fun remainingUntilNextAttemptNanos(): Long? {
        val nextAttempt = pending.minOfOrNull { it.nextAttemptNanos } ?: return null
        return (nextAttempt - nowNanos()).coerceAtLeast(0L)
    }

    fun add(lease: Win32DisplayModeLease) {
        if (pending.none { it.lease === lease }) {
            pending += PendingLease(lease, nextAttemptNanos = nowNanos())
        }
    }

    fun retry(): Win32ExclusiveRecoveryReport {
        val now = nowNanos()
        val failures = mutableListOf<String>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now < entry.nextAttemptNanos) continue
            if (attempt(entry, failures)) {
                iterator.remove()
            } else {
                entry.nextAttemptNanos = now + RETRY_DELAY_NANOS
            }
        }
        return Win32ExclusiveRecoveryReport(failures, pendingCount)
    }

    fun close(): Win32ExclusiveRecoveryReport {
        val failures = mutableListOf<String>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            if (attempt(iterator.next(), failures)) iterator.remove()
        }
        return Win32ExclusiveRecoveryReport(failures, pendingCount)
    }

    private fun attempt(
        entry: PendingLease,
        failures: MutableList<String>,
    ): Boolean {
        val result = try {
            entry.lease.release()
        } catch (failure: RuntimeException) {
            failures += failure.message ?: failure.toString()
            return false
        }
        failures += result.failures.map(::formatWin32DisplayFailure)
        if (result.terminal !is Win32DisplayModeTerminal.Restored && result.failures.isEmpty()) {
            failures += "display-mode restoration was not certified: ${result.terminal}"
        }
        return result.terminal is Win32DisplayModeTerminal.Restored
    }
}

internal fun formatWin32DisplayFailure(failure: Win32DisplayModeFailure): String =
    "${failure.operation}: ${failure.message} (0x${failure.code.toUInt().toString(16)})"

private const val RETRY_DELAY_NANOS: Long = 1_000_000_000L
