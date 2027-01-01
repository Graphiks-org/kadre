package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.graphiks.kffi.win32.managed.Win32DisplayModeOperation
import org.graphiks.kffi.win32.managed.Win32DisplayModeReleaseResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal

class Win32ExclusiveRecoveryTest {
    @Test
    fun retryHonorsDeadlineAndRemovesCertifiedRestoration() {
        var nowNanos = 0L
        val registry = Win32ExclusiveRecoveryRegistry { nowNanos }
        val lease = recoveryLease()
        lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )
        registry.add(lease)

        val first = registry.retry()

        assertEquals(1, lease.releaseCalls)
        assertEquals(1, first.pendingCount)
        assertEquals(1, first.failures.size)
        assertTrue(first.failures.single().contains("Unknown"), first.failures.single())
        nowNanos = 999_999_999L
        val early = registry.retry()
        assertEquals(1, lease.releaseCalls)
        assertEquals(1, early.pendingCount)
        nowNanos = 1_000_000_000L
        lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(lease.initial.key),
            emptyList(),
        )

        val restored = registry.retry()

        assertEquals(2, lease.releaseCalls)
        assertEquals(0, restored.pendingCount)
        assertTrue(restored.failures.isEmpty())
    }

    @Test
    fun restoredWithFailuresIsRemovedButReported() {
        val registry = Win32ExclusiveRecoveryRegistry { 0L }
        val lease = recoveryLease()
        lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(lease.initial.key),
            listOf(exclusiveFailure(Win32DisplayModeOperation.Readback, 5, "late")),
        )
        registry.add(lease)

        val report = registry.retry()

        assertEquals(0, report.pendingCount)
        assertEquals(1, report.failures.size)
        assertTrue(report.failures.single().contains("late"), report.failures.single())
    }

    @Test
    fun closeAttemptsEveryLeaseAndRetainsOnlyUnconfirmedOwners() {
        val registry = Win32ExclusiveRecoveryRegistry { 0L }
        val restored = recoveryLease(key = 1L)
        val unknown = recoveryLease(key = 2L)
        unknown.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            listOf(
                exclusiveFailure(
                    Win32DisplayModeOperation.RestoreInitialMode,
                    5,
                    "still applied",
                ),
            ),
        )
        registry.add(restored)
        registry.add(unknown)

        val report = registry.close()

        assertEquals(1, restored.releaseCalls)
        assertEquals(1, unknown.releaseCalls)
        assertEquals(1, report.pendingCount)
        assertEquals(1, report.failures.size)
        assertTrue(report.failures.single().contains("still applied"), report.failures.single())
        unknown.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(unknown.initial.key),
            emptyList(),
        )
        val final = registry.close()
        assertEquals(2, unknown.releaseCalls)
        assertEquals(0, final.pendingCount)
        assertTrue(final.failures.isEmpty())
    }

    @Test
    fun duplicateAddIsIdempotentAndExceptionIsRetriedAfterDelay() {
        var nowNanos = 0L
        val registry = Win32ExclusiveRecoveryRegistry { nowNanos }
        val lease = recoveryLease()
        registry.add(lease)
        registry.add(lease)
        assertEquals(1, registry.pendingCount)
        lease.releaseFailure = IllegalStateException("busy")

        val failed = registry.retry()

        assertEquals(1, lease.releaseCalls)
        assertEquals(1, failed.pendingCount)
        assertTrue(failed.failures.single().contains("busy"), failed.failures.single())
        nowNanos = 999_999_999L
        registry.retry()
        assertEquals(1, lease.releaseCalls)
        nowNanos = 1_000_000_000L
        lease.releaseFailure = null
        lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(lease.initial.key),
            emptyList(),
        )

        val recovered = registry.retry()

        assertEquals(2, lease.releaseCalls)
        assertEquals(0, recovered.pendingCount)
        assertTrue(recovered.failures.isEmpty())
    }

    @Test
    fun remainingTimeTracksTheEarliestPendingRetry() {
        var nowNanos = 0L
        val registry = Win32ExclusiveRecoveryRegistry { nowNanos }
        assertEquals(null, registry.remainingUntilNextAttemptNanos())
        val first = recoveryLease(key = 1L)
        first.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )
        registry.add(first)
        assertEquals(0L, registry.remainingUntilNextAttemptNanos())

        nowNanos = 250_000_000L
        assertEquals(0L, registry.remainingUntilNextAttemptNanos())
        registry.retry()
        assertEquals(1_000_000_000L, registry.remainingUntilNextAttemptNanos())

        nowNanos = 500_000_000L
        assertEquals(750_000_000L, registry.remainingUntilNextAttemptNanos())
        val second = recoveryLease(key = 2L)
        registry.add(second)
        assertEquals(0L, registry.remainingUntilNextAttemptNanos())

        val secondRecovered = registry.retry()
        assertEquals(1, secondRecovered.pendingCount)
        assertEquals(1, first.releaseCalls)
        assertEquals(1, second.releaseCalls)
        assertEquals(750_000_000L, registry.remainingUntilNextAttemptNanos())

        first.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(first.initial.key),
            emptyList(),
        )
        nowNanos = 1_250_000_000L
        registry.retry()
        assertEquals(null, registry.remainingUntilNextAttemptNanos())
    }

    @Test
    fun hostRetainsTransientFailuresAndReportsTerminalClose() {
        val registry = Win32ExclusiveRecoveryRegistry { 0L }
        val host = Win32Host(
            onWakeUp = {},
            displayTracker = Win32DisplayTracker(read = { emptyList() }),
            exclusiveRecoveries = registry,
        )
        val lease = recoveryLease()
        lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )
        registry.add(lease)

        host.retryExclusiveRecoveries()

        assertEquals(1, lease.releaseCalls)
        assertEquals(1, registry.pendingCount)
        assertEquals(1_000_000_000L, host.exclusiveRecoveryRemainingNanos)
        val failure = assertFailsWith<IllegalStateException> {
            host.closeExclusiveRecoveries()
        }
        assertEquals(2, lease.releaseCalls)
        assertTrue(failure.message!!.contains("pendingCount=1"), failure.message!!)
        assertTrue(failure.message!!.contains("Unknown"), failure.message!!)
    }
}

private fun recoveryLease(key: Long = 1L): FakeExclusiveLease {
    val mode = exclusiveMode(key = key)
    val sample = exclusiveSample(modes = listOf(mode), current = mode)
    return FakeExclusiveLease(exclusiveTarget(sample, mode))
}
