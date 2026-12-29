package org.graphiks.kadre.appkit

import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLease
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeFailure
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayTerminal

/**
 * The outcome of one recovery pass over the orphaned leases: every native failure the attempts
 * observed, and how many leases are still pending afterwards.
 */
internal data class AppKitExclusiveRecoveryReport(
    val failures: List<String>,
    val pendingCount: Int,
)

/**
 * Owns exclusive display leases whose release is not yet confirmed, and retries them until the
 * display is released.
 *
 * A lease becomes orphaned when its capture outlives the attempt that opened it — the opener
 * failed after the capture, or the owner went away without releasing. Dropping such a lease would
 * leave the display captured with no one able to release it, so the registry keeps every lease
 * until a [ExclusiveDisplayTerminal.Released] terminal confirms the release; any other terminal
 * reschedules the lease instead of removing it.
 *
 * Attempts are paced by the injected clock: [add] makes the first attempt immediate, and a failed
 * attempt becomes due again after exactly [RETRY_DELAY_NANOS]. [retry] attempts only the leases
 * that are due; [close] attempts every pending lease once, regardless of its deadline, and reports
 * the failures together with the leases that are still pending.
 *
 * Not thread-safe: every call must be made on the AppKit main thread, matching the event loop that
 * owns the registry.
 */
internal class AppKitExclusiveRecoveryRegistry(
    private val nowNanos: () -> Long,
) {
    private class PendingLease(
        val lease: ExclusiveDisplayLease,
        var nextAttemptNanos: Long,
    )

    private val pending = mutableListOf<PendingLease>()

    val pendingCount: Int
        get() = pending.size

    /**
     * Nanoseconds until the earliest retry, coerced to zero when due, or null when no lease is
     * pending. The injected clock is shared with [retry], so the pump cannot mix clock epochs.
     */
    fun remainingUntilNextAttemptNanos(): Long? {
        val nextAttempt = pending.minOfOrNull { it.nextAttemptNanos } ?: return null
        return (nextAttempt - nowNanos()).coerceAtLeast(0L)
    }

    fun add(lease: ExclusiveDisplayLease) {
        pending += PendingLease(lease, nextAttemptNanos = nowNanos())
    }

    fun retry(): AppKitExclusiveRecoveryReport {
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
        return AppKitExclusiveRecoveryReport(failures, pendingCount)
    }

    fun close(): AppKitExclusiveRecoveryReport {
        val failures = mutableListOf<String>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            if (attempt(iterator.next(), failures)) {
                iterator.remove()
            }
        }
        return AppKitExclusiveRecoveryReport(failures, pendingCount)
    }

    /**
     * Attempts one release, recording every native failure. Returns true only when the terminal
     * confirms the release; anything else leaves the lease owned by the registry.
     */
    private fun attempt(entry: PendingLease, failures: MutableList<String>): Boolean {
        val result = entry.lease.release()
        failures += result.failures.map(::formatFailure)
        return result.terminal is ExclusiveDisplayTerminal.Released
    }
}

private fun formatFailure(failure: ExclusiveDisplayNativeFailure): String =
    "${failure.operation}: ${failure.message}"

private const val RETRY_DELAY_NANOS: Long = 1_000_000_000L
