package org.graphiks.kadre.appkit

import java.util.concurrent.atomic.AtomicInteger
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
    fun occlusionReaderFailureIsRecordedSkippedAndRethrownAtDrain() {
        val h = Harness()
        h.readFailure = IllegalStateException("occlusion read failed")
        h.controller.occlusionChanged()  // reader throws -> recorded, cause update skipped
        assertEquals(0, h.wakes.get())
        assertFailsWith<IllegalStateException> { h.drain() }
        h.drain()
        assertEquals(emptyList(), h.delivered)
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
    fun negativeOcclusionRawSentinelIsNeverConvertedNoEdgeAndRecordedRethrowAtDrain() {
        for (sentinel in listOf(-1L, Long.MIN_VALUE)) {
            // From a visible state: a sentinel must not fabricate a SUSPENDED.
            val visible = Harness()
            visible.raw = sentinel
            visible.controller.occlusionChanged()
            assertEquals(0, visible.wakes.get(), "sentinel $sentinel produced a wake")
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
            assertEquals(wakesBefore, occluded.wakes.get(), "sentinel $sentinel produced a wake")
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
}
