package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLease
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeFailure
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeOperation
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReadback
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReleaseResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayTerminal

/**
 * The recovery registry that owns orphaned exclusive display leases until their release is
 * confirmed.
 *
 * The leases and the clock are deterministic fakes, so none of this needs CoreGraphics: what is
 * checked is the ownership contract — the first attempt is immediate, a failed lease is due again
 * after exactly one second and never before, only a [ExclusiveDisplayTerminal.Released] terminal
 * removes a lease, and [AppKitExclusiveRecoveryRegistry.close] attempts every pending lease
 * regardless of its deadline without ever dropping one that is still unreleased.
 */
class AppKitExclusiveRecoveryTest {

    @Test
    fun firstRetryIsImmediate() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(displayId = 42, results = listOf(unknownResult()))
        registry.add(lease)
        assertEquals(1, registry.pendingCount)

        val report = registry.retry()

        assertEquals(1, lease.releaseCallCount)
        assertEquals(1, report.pendingCount)
        assertEquals(1, registry.pendingCount)
    }

    @Test
    fun retryAtTheSameTimestampDoesNothing() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(unknownResult(), unknownResult()),
        )
        registry.add(lease)
        registry.retry()
        assertEquals(1, lease.releaseCallCount)

        val report = registry.retry()

        assertEquals(1, lease.releaseCallCount)
        assertEquals(emptyList(), report.failures)
        assertEquals(1, report.pendingCount)
    }

    @Test
    fun failedLeaseIsDueAgainAfterExactlyOneSecond() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(displayId = 42, results = List(2) { unknownResult() })
        registry.add(lease)
        registry.retry()
        assertEquals(1, lease.releaseCallCount)

        clock[0] = 999_999_999L
        registry.retry()
        assertEquals(1, lease.releaseCallCount)

        clock[0] = 1_000_000_000L
        registry.retry()
        assertEquals(2, lease.releaseCallCount)
    }

    @Test
    fun retryAttemptsOnlyDueLeases() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val rescheduled = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(unknownResult(), unknownResult()),
        )
        val due = FakeExclusiveDisplayLease(displayId = 43, results = listOf(releasedResult()))
        registry.add(rescheduled)
        registry.retry()
        registry.add(due)

        val report = registry.retry()

        assertEquals(1, rescheduled.releaseCallCount)
        assertEquals(1, due.releaseCallCount)
        assertEquals(1, report.pendingCount)
        assertEquals(1, registry.pendingCount)
    }

    @Test
    fun releasedTerminalRemovesTheLease() {
        val registry = AppKitExclusiveRecoveryRegistry { 0L }
        val lease = FakeExclusiveDisplayLease(displayId = 42, results = listOf(releasedResult()))
        registry.add(lease)
        assertEquals(1, registry.pendingCount)

        val report = registry.retry()

        assertEquals(1, lease.releaseCallCount)
        assertEquals(emptyList(), report.failures)
        assertEquals(0, report.pendingCount)
        assertEquals(0, registry.pendingCount)

        registry.retry()
        assertEquals(1, lease.releaseCallCount)
    }

    @Test
    fun releasedTerminalStillReportsItsFailures() {
        val registry = AppKitExclusiveRecoveryRegistry { 0L }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(
                ExclusiveDisplayReleaseResult(
                    ExclusiveDisplayTerminal.Released(modeIdentity = 7L),
                    listOf(
                        failure(ExclusiveDisplayNativeOperation.ReleaseReference, "reference leaked"),
                    ),
                ),
            ),
        )
        registry.add(lease)

        val report = registry.retry()

        assertEquals(listOf("ReleaseReference: reference leaked"), report.failures)
        assertEquals(0, report.pendingCount)
        assertEquals(0, registry.pendingCount)
    }

    @Test
    fun capturedTerminalKeepsTheLeaseUntilReleased() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(capturedResult(), releasedResult()),
        )
        registry.add(lease)

        val first = registry.retry()
        assertEquals(1, lease.releaseCallCount)
        assertEquals(1, first.pendingCount)
        assertEquals(1, registry.pendingCount)

        registry.retry()
        assertEquals(1, lease.releaseCallCount)

        clock[0] = 1_000_000_000L
        val second = registry.retry()
        assertEquals(2, lease.releaseCallCount)
        assertEquals(0, second.pendingCount)
        assertEquals(0, registry.pendingCount)
    }

    @Test
    fun retryAggregatesNativeFailureMessages() {
        val registry = AppKitExclusiveRecoveryRegistry { 0L }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(
                capturedResult(
                    failure(ExclusiveDisplayNativeOperation.RestoreInitialMode, "restore failed"),
                    failure(ExclusiveDisplayNativeOperation.ReleaseCapture, "release failed"),
                ),
            ),
        )
        registry.add(lease)

        val report = registry.retry()

        assertEquals(
            listOf(
                "RestoreInitialMode: restore failed",
                "ReleaseCapture: release failed",
            ),
            report.failures,
        )
        assertEquals(1, report.pendingCount)
    }

    @Test
    fun unknownTerminalKeepsTheLeaseUntilALaterAttemptReleasesIt() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(
                unknownResult(failure(ExclusiveDisplayNativeOperation.Readback, "readback failed")),
                releasedResult(),
            ),
        )
        registry.add(lease)

        val first = registry.retry()
        assertEquals(listOf("Readback: readback failed"), first.failures)
        assertEquals(1, first.pendingCount)

        clock[0] = 1_000_000_000L
        val second = registry.retry()
        assertEquals(2, lease.releaseCallCount)
        assertEquals(emptyList(), second.failures)
        assertEquals(0, second.pendingCount)
        assertEquals(0, registry.pendingCount)
    }

    @Test
    fun closeAttemptsEveryPendingLeaseRegardlessOfDeadline() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val rescheduled = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(
                unknownResult(),
                unknownResult(failure(ExclusiveDisplayNativeOperation.ReleaseCapture, "still captured")),
            ),
        )
        val fresh = FakeExclusiveDisplayLease(displayId = 43, results = listOf(releasedResult()))
        registry.add(rescheduled)
        registry.retry()
        registry.add(fresh)
        assertEquals(1, rescheduled.releaseCallCount)

        val report = registry.close()

        assertEquals(2, rescheduled.releaseCallCount)
        assertEquals(1, fresh.releaseCallCount)
        assertEquals(listOf("ReleaseCapture: still captured"), report.failures)
        assertEquals(1, report.pendingCount)
        assertEquals(1, registry.pendingCount)
    }

    @Test
    fun closeKeepsUnreleasedLeasesPending() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(
                capturedResult(failure(ExclusiveDisplayNativeOperation.ReleaseCapture, "busy")),
                releasedResult(),
            ),
        )
        registry.add(lease)

        val report = registry.close()

        assertEquals(1, lease.releaseCallCount)
        assertEquals(listOf("ReleaseCapture: busy"), report.failures)
        assertEquals(1, report.pendingCount)
        assertEquals(1, registry.pendingCount)

        clock[0] = 1_000_000_000L
        val retryReport = registry.retry()
        assertEquals(2, lease.releaseCallCount)
        assertEquals(0, retryReport.pendingCount)
        assertEquals(0, registry.pendingCount)
    }

    @Test
    fun remainingUntilNextAttemptIsNullWhenEmpty() {
        val registry = AppKitExclusiveRecoveryRegistry { 0L }

        assertNull(registry.remainingUntilNextAttemptNanos())
    }

    @Test
    fun remainingUntilNextAttemptIsZeroImmediatelyAfterAdd() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(displayId = 42, results = listOf(releasedResult()))
        registry.add(lease)

        assertEquals(0L, registry.remainingUntilNextAttemptNanos())
    }

    @Test
    fun failedRetryLeavesOnlyTheRemainingRetryDelay() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(unknownResult(), releasedResult()),
        )
        registry.add(lease)
        registry.retry()

        clock[0] = 250_000_000L

        assertEquals(750_000_000L, registry.remainingUntilNextAttemptNanos())
    }

    @Test
    fun remainingTracksEarliestDeadlineAndClearsAfterLastRelease() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val first = FakeExclusiveDisplayLease(
            displayId = 42,
            results = listOf(unknownResult(), releasedResult()),
        )
        val second = FakeExclusiveDisplayLease(
            displayId = 43,
            results = listOf(unknownResult(), releasedResult()),
        )
        registry.add(first)
        registry.retry()

        clock[0] = 250_000_000L
        registry.add(second)
        assertEquals(0L, registry.remainingUntilNextAttemptNanos())

        registry.retry()
        assertEquals(750_000_000L, registry.remainingUntilNextAttemptNanos())

        clock[0] = 1_000_000_000L
        registry.retry()
        assertEquals(250_000_000L, registry.remainingUntilNextAttemptNanos())

        clock[0] = 1_250_000_000L
        registry.retry()
        assertNull(registry.remainingUntilNextAttemptNanos())
    }

    @Test
    fun remainingIsCoercedToZeroWhenDeadlinePasses() {
        val clock = mutableListOf(0L)
        val registry = AppKitExclusiveRecoveryRegistry { clock.single() }
        val lease = FakeExclusiveDisplayLease(displayId = 42, results = listOf(releasedResult()))
        registry.add(lease)

        clock[0] = 2_000_000_000L

        assertEquals(0L, registry.remainingUntilNextAttemptNanos())
    }
}

private fun failure(
    operation: ExclusiveDisplayNativeOperation,
    message: String,
): ExclusiveDisplayNativeFailure = ExclusiveDisplayNativeFailure(operation, message)

private fun releasedResult(): ExclusiveDisplayReleaseResult = ExclusiveDisplayReleaseResult(
    ExclusiveDisplayTerminal.Released(modeIdentity = null),
    emptyList(),
)

private fun capturedResult(
    vararg failures: ExclusiveDisplayNativeFailure,
): ExclusiveDisplayReleaseResult = ExclusiveDisplayReleaseResult(
    ExclusiveDisplayTerminal.Captured(modeIdentity = 7L),
    failures.toList(),
)

private fun unknownResult(
    vararg failures: ExclusiveDisplayNativeFailure,
): ExclusiveDisplayReleaseResult = ExclusiveDisplayReleaseResult(
    ExclusiveDisplayTerminal.Unknown,
    failures.toList(),
)

/**
 * A lease whose [release] returns the queued results in order and records every call. An attempt
 * beyond the queued results fails the test: the exact number of attempts is the behavior under
 * test, so an unexpected extra call must be loud.
 */
private class FakeExclusiveDisplayLease(
    override val displayId: Int,
    results: List<ExclusiveDisplayReleaseResult>,
) : ExclusiveDisplayLease {
    private val results = ArrayDeque(results)

    var releaseCallCount: Int = 0
        private set

    override fun readback(): ExclusiveDisplayReadback =
        error("the recovery registry never reads back a lease")

    override fun release(): ExclusiveDisplayReleaseResult {
        releaseCallCount++
        return results.removeFirstOrNull()
            ?: error("no queued release result for display $displayId")
    }
}
