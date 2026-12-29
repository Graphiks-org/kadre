package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kffi.objc.appkit.AppKitWindowGeometryReadResult
import org.graphiks.kffi.objc.appkit.WindowOuterBoundsSnapshot

/**
 * Fake-driven tests for the conformance driver's exactly-one title selector, shared strict
 * coordinate predicate and bounded geometry polling. Pure JVM: no native window is touched.
 */
class AppKitConformanceDriverSupportTest {

    private data class FakeWindow(val name: String, val title: String?)

    private val target = LogicalPosition(100.0, 50.0)

    private fun read(x: Double, y: Double): AppKitWindowGeometryReadResult =
        AppKitWindowGeometryReadResult.Read(WindowOuterBoundsSnapshot(x, y, 800.0, 500.0))

    // --- exactly-one title selector ---

    @Test
    fun decoyAtIndexZeroAndTargetAtIndexOneSelectsTheTarget() {
        val decoy = FakeWindow("decoy", "kadre fixed-size conformance")
        val targetWindow = FakeWindow("target", "kadre appkit conformance")
        val selection = selectExactlyOneByTitle(
            listOf(decoy, targetWindow),
            titleOf = { it.title },
            targetTitle = "kadre appkit conformance",
        )
        assertSame(targetWindow, selection.match, "index 0 must never win over the unique title match")
        assertEquals(1, selection.matchCount)
    }

    @Test
    fun zeroTitleMatchesSelectNothingEvenWhenOtherWindowsExist() {
        val decoys = listOf(FakeWindow("a", "other title"), FakeWindow("b", "another title"))
        val selection = selectExactlyOneByTitle(decoys, titleOf = { it.title }, targetTitle = "kadre appkit conformance")
        assertNull(selection.match, "zero matches must not fall back to resizing another window")
        assertEquals(0, selection.matchCount)
    }

    @Test
    fun duplicateTitleMatchesSelectNothing() {
        val first = FakeWindow("first", "kadre appkit conformance")
        val second = FakeWindow("second", "kadre appkit conformance")
        val selection = selectExactlyOneByTitle(
            listOf(first, second),
            titleOf = { it.title },
            targetTitle = "kadre appkit conformance",
        )
        assertNull(selection.match, "duplicate matches are ambiguous and must select nothing")
        assertEquals(2, selection.matchCount)
    }

    @Test
    fun emptyWindowListSelectsNothing() {
        val selection = selectExactlyOneByTitle(
            emptyList<FakeWindow>(),
            titleOf = { it.title },
            targetTitle = "kadre appkit conformance",
        )
        assertNull(selection.match)
        assertEquals(0, selection.matchCount)
    }

    // --- shared strict coordinate predicate ---

    @Test
    fun predicateAcceptsOnlyStrictlyWithinOnePointOnBothAxes() {
        assertTrue(geometryReadMatchesTarget(read(100.999, 50.999), target), "0.999 off on both axes passes")
        assertTrue(geometryReadMatchesTarget(read(99.001, 49.001), target), "negative-direction 0.999 passes")
        assertFalse(geometryReadMatchesTarget(read(101.0, 50.0), target), "exactly 1.0 off in x fails")
        assertFalse(geometryReadMatchesTarget(read(100.0, 51.0), target), "exactly 1.0 off in y fails")
        assertFalse(geometryReadMatchesTarget(read(99.0, 50.0), target), "exactly -1.0 off in x fails")
        assertFalse(geometryReadMatchesTarget(read(101.5, 50.0), target), "greater than 1.0 fails")
        assertFalse(geometryReadMatchesTarget(read(100.0, 48.4), target), "greater than 1.0 in y fails")
    }

    @Test
    fun predicateRejectsNaNAndNonReadResults() {
        // WindowOuterBoundsSnapshot requires finite values, so NaN arrives through the target.
        assertFalse(geometryReadMatchesTarget(read(100.0, 50.0), LogicalPosition(Double.NaN, 50.0)))
        assertFalse(geometryReadMatchesTarget(read(100.0, 50.0), LogicalPosition(100.0, Double.NaN)))
        assertFalse(geometryReadMatchesTarget(AppKitWindowGeometryReadResult.WindowGone, target))
        assertFalse(geometryReadMatchesTarget(AppKitWindowGeometryReadResult.Unavailable, target))
        assertFalse(geometryReadMatchesTarget(AppKitWindowGeometryReadResult.WrongThread, target))
        assertFalse(geometryReadMatchesTarget(AppKitWindowGeometryReadResult.Failed("boom"), target))
        assertFalse(geometryReadMatchesTarget(null, target), "a null read is not a nonnull Read bounds")
    }

    // --- bounded polling ---

    /**
     * Fake clock/turn/read/sleep harness; sleep advances the clock by exactly the requested nanos.
     * [advancePerReadNanos] simulates turn/read execution time, which a real clock always charges.
     */
    private class PollHarness(private val readAt: (Int) -> AppKitWindowGeometryReadResult) {
        var now = 0L
        var turns = 0
        var reads = 0
        var advancePerReadNanos = 0L
        val sleeps = mutableListOf<Long>()

        val nowNanos: () -> Long = { now }
        val turnRunLoop: () -> Unit = { turns++ }
        val read: () -> AppKitWindowGeometryReadResult = {
            now += advancePerReadNanos
            readAt(++reads)
        }
        val sleepNanos: (Long) -> Unit = { nanos -> sleeps += nanos; now += nanos }
    }

    @Test
    fun staleFirstReadSucceedsOnTheSecondTurnReadAttempt() {
        // PR 8's intermittent stale read (x=0, y=522) first; the target readback second.
        val harness = PollHarness { attempt -> if (attempt == 1) read(0.0, 522.0) else read(target.x, target.y) }
        val result = pollGeometryUntil(
            target = target,
            timeoutNanos = 2_000_000_000L,
            intervalNanos = 10_000_000L,
            nowNanos = harness.nowNanos,
            turnRunLoop = harness.turnRunLoop,
            read = harness.read,
            sleepNanos = harness.sleepNanos,
        )
        assertFalse(result.timedOut, "a matching read within the deadline is not a timeout")
        assertEquals(2, result.attempts, "the stale first read must be retried")
        assertEquals(2, harness.turns, "the run loop turns before each read")
        assertEquals(1, harness.sleeps.size, "exactly one bounded sleep between the two attempts")
        assertTrue(geometryReadMatchesTarget(result.lastRead, target), "the returned read is the matching one")
    }

    @Test
    fun immediateMatchStopsAfterOneTurnReadWithoutSleeping() {
        val harness = PollHarness { read(target.x, target.y) }
        val result = pollGeometryUntil(
            target = target,
            timeoutNanos = 2_000_000_000L,
            intervalNanos = 10_000_000L,
            nowNanos = harness.nowNanos,
            turnRunLoop = harness.turnRunLoop,
            read = harness.read,
            sleepNanos = harness.sleepNanos,
        )
        assertFalse(result.timedOut)
        assertEquals(1, result.attempts)
        assertEquals(1, harness.turns)
        assertEquals(0, harness.sleeps.size, "no sleep once the predicate matches")
    }

    @Test
    fun alwaysStaleReadsReachTheBudgetAndReturnTheLastRawReadWithTimeoutMetadata() {
        // Every read is stale and distinct, so the returned raw read proves which attempt was last.
        // This fake charges zero turn/read time, so the clamped sleep requests land exactly on the
        // budget; real turn/read execution can overshoot, and such late reads time out instead.
        val harness = PollHarness { attempt -> read(1_000.0 + attempt, 522.0) }
        val timeout = 95_000_000L
        val interval = 10_000_000L
        val result = pollGeometryUntil(
            target = target,
            timeoutNanos = timeout,
            intervalNanos = interval,
            nowNanos = harness.nowNanos,
            turnRunLoop = harness.turnRunLoop,
            read = harness.read,
            sleepNanos = harness.sleepNanos,
        )
        assertTrue(result.timedOut, "timeout is never converted to success")
        assertEquals(timeout, result.elapsedNanos, "elapsed lands exactly on the budget in this zero-read-cost fake")
        assertEquals(timeout, harness.now, "clamped sleep requests land exactly on the budget in this fake")
        assertEquals(11, result.attempts, "reads at 0,10,…,90,95ms")
        assertEquals(11, harness.turns)
        assertEquals(
            1_011.0,
            (result.lastRead as AppKitWindowGeometryReadResult.Read).bounds.x,
            "the LAST raw read is returned",
        )
        assertFalse(geometryReadMatchesTarget(result.lastRead, target), "the stale last read never matches")
        assertEquals(10, harness.sleeps.size)
        assertTrue(harness.sleeps.all { it <= interval }, "no sleep request exceeds the interval")
        assertEquals(5_000_000L, harness.sleeps.last(), "the final sleep request is clamped to the remaining budget")
        assertEquals(timeout, harness.sleeps.sum(), "clamped sleep requests sum exactly to the budget")
    }

    @Test
    fun lateMatchAfterBudgetTimesOutEvenWhenGeometryMatches() {
        // Turn/read execution advances the controlled clock beyond the budget and only then returns
        // matching geometry. The late match must time out; the driver rejects it through !timedOut
        // even though the raw geometry matches the target.
        val harness = PollHarness { read(target.x, target.y) }
        harness.advancePerReadNanos = 150_000_000L  // the turn/read itself takes 150 ms
        val result = pollGeometryUntil(
            target = target,
            timeoutNanos = 100_000_000L,
            intervalNanos = 10_000_000L,
            nowNanos = harness.nowNanos,
            turnRunLoop = harness.turnRunLoop,
            read = harness.read,
            sleepNanos = harness.sleepNanos,
        )
        assertTrue(result.timedOut, "a match completed after the budget must time out")
        assertEquals(1, result.attempts)
        assertEquals(150_000_000L, result.elapsedNanos)
        assertTrue(
            geometryReadMatchesTarget(result.lastRead, target),
            "the raw geometry did match; only the timing rejects it",
        )
    }

    @Test
    fun matchExactlyAtTheBudgetTimesOutDeadlineWinsTies() {
        // A read completing exactly at the budget ties with the deadline; the deadline wins ties.
        val harness = PollHarness { read(target.x, target.y) }
        harness.advancePerReadNanos = 100_000_000L
        val result = pollGeometryUntil(
            target = target,
            timeoutNanos = 100_000_000L,
            intervalNanos = 10_000_000L,
            nowNanos = harness.nowNanos,
            turnRunLoop = harness.turnRunLoop,
            read = harness.read,
            sleepNanos = harness.sleepNanos,
        )
        assertTrue(result.timedOut, "the deadline wins ties: elapsed == budget times out")
        assertEquals(1, result.attempts)
        assertEquals(100_000_000L, result.elapsedNanos)
        assertTrue(geometryReadMatchesTarget(result.lastRead, target), "the raw geometry matched")
    }
}
