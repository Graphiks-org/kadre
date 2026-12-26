package org.graphiks.kadre.appkit

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * JVM tests for the internal suspend/resume queue/controller. Pure JVM: the native observer owner
 * is faked through the injected [wakeUp] and [readOcclusionRaw] lambdas, so no AppKit launch runs.
 */
class AppKitSuspendControllerTest {

    /** Builds a controller whose wake and occlusion reader are controllable fakes. */
    private class Harness(initialHidden: Boolean = false) {
        val wakes = AtomicInteger(0)
        val reads = AtomicInteger(0)
        var raw: Long = 8194L
        var wakeFailure: Throwable? = null
        var readFailure: Throwable? = null
        val delivered = mutableListOf<AppKitSuspendTransition>()
        val controller = AppKitSuspendController(
            initialHidden = initialHidden,
            wakeUp = {
                wakes.incrementAndGet()
                wakeFailure?.let { throw it }
            },
            readOcclusionRaw = {
                reads.incrementAndGet()
                readFailure?.let { throw it }
                raw
            },
        )

        fun drain() = controller.drain { delivered += it }
    }

    @Test
    fun fifoDeliversHideThenOcclusionOverlappingCausesWithoutPrematureResume() {
        val h = Harness()
        h.controller.hiddenChanged(true)   // SUSPENDED (hidden)
        h.raw = 8192L
        h.controller.occlusionChanged()    // occluded=true; still hidden -> no edge
        h.controller.hiddenChanged(false)  // still occluded -> no premature resume
        h.raw = 8194L
        h.controller.occlusionChanged()    // occluded=false; nothing remains -> RESUMED
        h.drain()
        assertEquals(
            listOf(AppKitSuspendTransition.SUSPENDED, AppKitSuspendTransition.RESUMED),
            h.delivered,
        )
        assertEquals(2, h.wakes.get())
    }

    @Test
    fun fifoDeliversOcclusionThenHideOverlappingCausesWithoutPrematureResume() {
        val h = Harness()
        h.raw = 8192L
        h.controller.occlusionChanged()    // SUSPENDED (occluded)
        h.controller.hiddenChanged(true)   // hidden=true; still occluded -> no edge
        h.raw = 8194L
        h.controller.occlusionChanged()    // occluded=false; still hidden -> no premature resume
        h.controller.hiddenChanged(false)  // nothing remains -> RESUMED
        h.drain()
        assertEquals(
            listOf(AppKitSuspendTransition.SUSPENDED, AppKitSuspendTransition.RESUMED),
            h.delivered,
        )
        assertEquals(2, h.wakes.get())
    }

    @Test
    fun duplicateCausesProduceNeitherEdgeNorWake() {
        val h = Harness()
        h.controller.hiddenChanged(true)
        h.controller.hiddenChanged(true)
        h.controller.hiddenChanged(true)
        assertEquals(1, h.wakes.get())
        h.drain()
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
    }

    @Test
    fun wakeIsCalledOutsideTheControllerLock() {
        val holder = arrayOfNulls<AppKitSuspendController>(1)
        var wakeSawLockedThread = false
        val controller = AppKitSuspendController(
            initialHidden = false,
            wakeUp = {
                // A thread that needs the controller lock must not block behind the wake call.
                val t = Thread { holder[0]!!.currentSuspended() }
                t.start()
                t.join(2_000)
                wakeSawLockedThread = t.isAlive
            },
            readOcclusionRaw = { 8194L },
        )
        holder[0] = controller
        controller.hiddenChanged(true)
        assertFalse(wakeSawLockedThread, "wakeUp was invoked while holding the controller lock")
    }

    @Test
    fun drainDeliversReentrantEdgesInTheSameDrain() {
        val h = Harness()
        h.controller.hiddenChanged(true)
        h.controller.drain { edge ->
            h.delivered += edge
            if (edge == AppKitSuspendTransition.SUSPENDED) {
                h.controller.hiddenChanged(false)  // re-entrant RESUMED edge
            }
        }
        assertEquals(
            listOf(AppKitSuspendTransition.SUSPENDED, AppKitSuspendTransition.RESUMED),
            h.delivered,
        )
    }

    @Test
    fun throwingApplicationCallbackLeavesLaterEdgesQueuedForFinalCleanup() {
        val h = Harness()
        h.controller.hiddenChanged(true)   // SUSPENDED
        h.controller.hiddenChanged(false)  // RESUMED
        assertFailsWith<IllegalStateException> {
            h.controller.drain { edge ->
                h.delivered += edge
                if (edge == AppKitSuspendTransition.SUSPENDED) throw IllegalStateException("app failed")
            }
        }
        // The RESUMED edge was never delivered and remains queued for the final drain.
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
        h.drain()
        assertEquals(
            listOf(AppKitSuspendTransition.SUSPENDED, AppKitSuspendTransition.RESUMED),
            h.delivered,
        )
    }

    @Test
    fun closeIsIdempotentBlocksLateEdgesAndPreservesQueuedForFinalDrain() {
        val h = Harness()
        h.controller.hiddenChanged(true)  // SUSPENDED queued
        h.controller.close()
        h.controller.close()              // idempotent
        val wakesAtClose = h.wakes.get()
        h.controller.hiddenChanged(false) // post-close: blocked, no edge, no wake
        h.raw = 8192L
        h.controller.occlusionChanged()   // post-close: blocked
        assertEquals(wakesAtClose, h.wakes.get())
        h.drain()                         // final drain delivers the preserved edge
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
        h.controller.clear()              // defensive clear empties the queue
        h.drain()
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
    }

    @Test
    fun initialHiddenProducesExactlyOneInitialSuspendedAndNeverAnInitialResumed() {
        val h = Harness(initialHidden = true)
        assertTrue(h.controller.currentSuspended())
        h.drain()
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
        h.controller.hiddenChanged(false)  // a later real unhide resumes
        h.drain()
        assertEquals(
            listOf(AppKitSuspendTransition.SUSPENDED, AppKitSuspendTransition.RESUMED),
            h.delivered,
        )
    }

    @Test
    fun initialVisibleProducesNoInitialEdge() {
        val h = Harness(initialHidden = false)
        assertFalse(h.controller.currentSuspended())
        h.drain()
        assertEquals(emptyList(), h.delivered)
        assertEquals(0, h.wakes.get())
    }

    @Test
    fun registrationDoesNotReadOcclusion() {
        val h = Harness()
        assertEquals(0, h.reads.get())
        h.controller.occlusionChanged()
        assertEquals(1, h.reads.get())
    }

    @Test
    fun occlusionRaw8194IsVisibleAnd8192IsOccluded() {
        val visible = Harness()
        visible.raw = 8194L
        visible.controller.occlusionChanged()  // occluded=false matches initial -> no edge
        visible.drain()
        assertEquals(emptyList(), visible.delivered)

        val occluded = Harness()
        occluded.raw = 8192L
        occluded.controller.occlusionChanged()  // occluded=true -> SUSPENDED
        occluded.drain()
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), occluded.delivered)
    }

    @Test
    fun occlusionReaderFailureRecordsWakesOnceAndRethrowsAtDrain() {
        val h = Harness()
        h.readFailure = IllegalStateException("occlusion read failed")
        h.controller.occlusionChanged()  // reader throws -> recorded, cause update skipped, one wake
        assertEquals(1, h.wakes.get(), "an open-state recorded reader failure must wake exactly once")
        assertFailsWith<IllegalStateException> { h.drain() }
        h.drain()
        assertEquals(emptyList(), h.delivered)
        assertFalse(h.controller.currentSuspended(), "a reader failure changed the cause state")
    }

    @Test
    fun wakeFailureLeavesEdgeQueuedAndIsRecordedAndRethrownAtDrain() {
        val h = Harness()
        h.wakeFailure = IllegalStateException("wake failed")
        h.controller.hiddenChanged(true)  // edge enqueued; wake throws -> recorded, edge stays queued
        assertFailsWith<IllegalStateException> { h.drain() }
        h.wakeFailure = null
        h.drain()  // failure cleared by the rethrow; the queued edge is now delivered
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
    }

    @Test
    fun negativeOcclusionRawSentinelIsNeverConvertedNoEdgeWakesOnceAndRethrowsAtDrain() {
        for (sentinel in listOf(-1L, Long.MIN_VALUE)) {
            // From a visible state: a sentinel must not fabricate a SUSPENDED.
            val visible = Harness()
            visible.raw = sentinel
            visible.controller.occlusionChanged()
            assertEquals(1, visible.wakes.get(), "sentinel $sentinel did not wake exactly once while open")
            val thrown = assertFailsWith<IllegalStateException> { visible.drain() }
            assertTrue(thrown.message.orEmpty().contains(sentinel.toString()))
            visible.drain()  // failure cleared by the rethrow; nothing was queued
            assertEquals(emptyList(), visible.delivered, "sentinel $sentinel fabricated an edge")
            assertFalse(visible.controller.currentSuspended(), "sentinel $sentinel changed the cause state")

            // From an occluded state: a sentinel like -1 (bit 2 set) must not fabricate a RESUMED.
            val occluded = Harness()
            occluded.raw = 8192L
            occluded.controller.occlusionChanged()  // SUSPENDED
            occluded.drain()
            assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), occluded.delivered)
            val wakesBefore = occluded.wakes.get()
            occluded.raw = sentinel
            occluded.controller.occlusionChanged()
            assertEquals(wakesBefore + 1, occluded.wakes.get(), "sentinel $sentinel did not wake exactly once while open")
            assertFailsWith<IllegalStateException> { occluded.drain() }
            occluded.drain()
            assertEquals(
                listOf(AppKitSuspendTransition.SUSPENDED),
                occluded.delivered,
                "sentinel $sentinel fabricated a RESUMED",
            )
            assertTrue(occluded.controller.currentSuspended(), "sentinel $sentinel cleared the occluded cause")
        }
    }

    @Test
    fun occlusionNotificationAfterCloseRecordsNoFailureAndNoEdge() {
        val h = Harness()
        h.controller.close()
        h.raw = -1L                                              // sentinel raw
        h.readFailure = IllegalStateException("read racing teardown")  // or a throwing read
        h.controller.occlusionChanged()
        assertEquals(0, h.wakes.get())
        h.drain()  // no recorded failure may be rethrown for a post-close notification
        assertEquals(emptyList(), h.delivered)
    }

    @Test
    fun rethrowFailureRethrowsTheRecordedFailureExactlyOnceWithoutDeliveringEdges() {
        val h = Harness()
        h.controller.hiddenChanged(true)  // SUSPENDED queued; a failure-only rethrow must not deliver it
        val recorded = IllegalStateException("observer failed")
        h.controller.recordFailure(recorded)
        val thrown = assertFailsWith<IllegalStateException> { h.controller.rethrowFailure() }
        assertTrue(thrown === recorded, "rethrowFailure must rethrow the recorded instance")
        h.controller.rethrowFailure()  // exactly once: the second call is silent
        assertEquals(emptyList(), h.delivered, "rethrowFailure delivered an edge")
        h.drain()  // the queued edge survives the failure-only rethrow and drains normally
        assertEquals(listOf(AppKitSuspendTransition.SUSPENDED), h.delivered)
    }

    @Test
    fun rethrowFailureKeepsTheFirstFailurePrimaryAndSuppressesLaterOnes() {
        val h = Harness()
        val first = IllegalStateException("first observer failure")
        val second = IllegalArgumentException("second observer failure")
        h.controller.recordFailure(first)
        h.controller.recordFailure(second)
        val thrown = assertFailsWith<IllegalStateException> { h.controller.rethrowFailure() }
        assertTrue(thrown === first, "the first recorded failure stays primary")
        assertEquals(listOf<Throwable>(second), thrown.suppressedExceptions.toList())
        h.controller.rethrowFailure()  // exactly once: nothing remains recorded
    }

    @Test
    fun recordedReaderFailureWakesABlockedWaiterThatRethrowsTheOriginalWithinBound() {
        val wakeLatch = CountDownLatch(1)
        val original = IllegalStateException("occlusion read failed")
        val controller = AppKitSuspendController(
            initialHidden = false,
            wakeUp = { wakeLatch.countDown() },
            readOcclusionRaw = { throw original },
        )
        val woke = AtomicBoolean(false)
        val rethrown = AtomicReference<Throwable?>(null)
        val waiter = Thread {
            woke.set(wakeLatch.await(WAIT_BOUND_MS, TimeUnit.MILLISECONDS))
            if (woke.get()) {
                try {
                    controller.drain { }
                } catch (error: Throwable) {
                    rethrown.set(error)
                }
            }
        }
        waiter.start()
        controller.occlusionChanged()
        waiter.join(WAIT_BOUND_MS * 2)
        assertFalse(waiter.isAlive, "the waiter did not finish within its bound")
        assertTrue(
            woke.get(),
            "the recorded reader failure did not wake the blocked waiter within ${WAIT_BOUND_MS}ms",
        )
        assertTrue(rethrown.get() === original, "the woken waiter must rethrow the recorded original failure")
    }

    @Test
    fun failureWakeIsCalledOutsideTheControllerLock() {
        // null raw = the reader throws; -1 = negative sentinel. Both failure paths must invoke the
        // wake outside all locks: a second thread has to acquire the controller lock while the wake
        // callback runs (same-thread ReentrantLock reentrancy would not prove this).
        for (raw in listOf<Long?>(null, -1L)) {
            val holder = arrayOfNulls<AppKitSuspendController>(1)
            var wakeRan = false
            var probeBlocked = false
            val controller = AppKitSuspendController(
                initialHidden = false,
                wakeUp = {
                    wakeRan = true
                    val probe = Thread { holder[0]!!.currentSuspended() }
                    probe.start()
                    probe.join(WAIT_BOUND_MS)
                    probeBlocked = probe.isAlive
                },
                readOcclusionRaw = { raw ?: throw IllegalStateException("occlusion read failed") },
            )
            holder[0] = controller
            controller.occlusionChanged()
            assertTrue(wakeRan, "the open-state failure (raw=$raw) did not wake at all")
            assertFalse(
                probeBlocked,
                "the failure wake (raw=$raw) held the controller lock across the wake callback",
            )
        }
    }

    @Test
    fun wakeFailureIsSuppressedIntoTheOriginalReaderFailure() {
        val h = Harness()
        val original = IllegalStateException("occlusion read failed")
        val wakeFailure = IllegalArgumentException("wake failed")
        h.readFailure = original
        h.wakeFailure = wakeFailure
        h.controller.occlusionChanged()
        val thrown = assertFailsWith<IllegalStateException> { h.drain() }
        assertTrue(thrown === original, "the original reader failure must stay primary")
        assertEquals(listOf<Throwable>(wakeFailure), thrown.suppressedExceptions.toList())
        assertEquals(emptyList(), h.delivered)
    }

    @Test
    fun wakeFailureIsSuppressedIntoTheOriginalSentinelFailure() {
        val h = Harness()
        val wakeFailure = IllegalArgumentException("wake failed")
        h.raw = -1L
        h.wakeFailure = wakeFailure
        h.controller.occlusionChanged()
        val thrown = assertFailsWith<IllegalStateException> { h.drain() }
        assertTrue(thrown.message.orEmpty().contains("-1"), "the sentinel failure must stay primary")
        assertEquals(listOf<Throwable>(wakeFailure), thrown.suppressedExceptions.toList())
        assertEquals(emptyList(), h.delivered, "a sentinel fabricated an edge")
        assertFalse(h.controller.currentSuspended(), "a sentinel changed the cause state")
    }

    @Test
    fun closeWinningBeforeTheFailureRecordMeansNoRecordAndNoWake() {
        // Latch-controlled close/read race: close lands while the native read is in flight, before
        // the failure can be recorded. Nothing may be recorded and no wake may occur.
        val readStarted = CountDownLatch(1)
        val failRead = CountDownLatch(1)
        val wakes = AtomicInteger(0)
        val controller = AppKitSuspendController(
            initialHidden = false,
            wakeUp = { wakes.incrementAndGet() },
            readOcclusionRaw = {
                readStarted.countDown()
                failRead.await(WAIT_BOUND_MS, TimeUnit.MILLISECONDS)
                throw IllegalStateException("read racing close")
            },
        )
        val reader = Thread { controller.occlusionChanged() }
        reader.start()
        assertTrue(readStarted.await(WAIT_BOUND_MS, TimeUnit.MILLISECONDS), "the reader never started")
        controller.close()
        failRead.countDown()
        reader.join(WAIT_BOUND_MS)
        assertFalse(reader.isAlive, "the reader did not finish within its bound")
        assertEquals(0, wakes.get(), "close winning before the record must produce no wake")
        controller.drain { }  // no recorded failure may be rethrown for the lost race
    }

    @Test
    fun recordedFailureKeepsItsEarnedWakeOutsideTheLockWhenCloseRacesAfterward() {
        // Latch-controlled close/read race, opposite linearization: the failure is recorded while
        // open and the wake is earned; close then races in while the wake callback is blocked. The
        // earned wake must still run outside all locks — close itself must acquire the lock while
        // the wake is in progress — and the original failure must still be rethrown at drain.
        val wakeEntered = CountDownLatch(1)
        val allowWakeReturn = CountDownLatch(1)
        val wakes = AtomicInteger(0)
        val controller = AppKitSuspendController(
            initialHidden = false,
            wakeUp = {
                wakes.incrementAndGet()
                wakeEntered.countDown()
                allowWakeReturn.await(WAIT_BOUND_MS, TimeUnit.MILLISECONDS)
            },
            readOcclusionRaw = { throw IllegalStateException("read failed before close") },
        )
        val reader = Thread { controller.occlusionChanged() }
        reader.start()
        assertTrue(
            wakeEntered.await(WAIT_BOUND_MS, TimeUnit.MILLISECONDS),
            "no wake was earned for the open-state recorded failure",
        )
        val closer = Thread { controller.close() }
        closer.start()
        closer.join(WAIT_BOUND_MS)
        assertFalse(
            closer.isAlive,
            "close could not acquire the controller lock while the earned wake was in progress",
        )
        allowWakeReturn.countDown()
        reader.join(WAIT_BOUND_MS)
        assertFalse(reader.isAlive, "the reader did not finish within its bound")
        assertEquals(1, wakes.get(), "the already-earned wake must still occur even though close raced afterward")
        val thrown = assertFailsWith<IllegalStateException> { controller.drain { } }
        assertEquals("read failed before close", thrown.message)
    }

    private companion object {
        const val WAIT_BOUND_MS = 3000L
    }
}
