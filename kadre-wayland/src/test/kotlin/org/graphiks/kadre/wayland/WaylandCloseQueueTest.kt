package org.graphiks.kadre.wayland

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WaylandCloseQueueTest {
    @Test
    fun concurrentOffersHaveOneWinnerAndOneDestruction() {
        val queue = WaylandCloseQueue()
        val lifecycle = WaylandWindowLifecycle()
        val destructions = AtomicInteger()
        val command = WaylandCloseCommand(lifecycle) { destructions.incrementAndGet() }
        queue.register(command)
        val ready = CountDownLatch(16)
        val start = CountDownLatch(1)
        val offers = Array(16) {
            Thread {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                queue.offer(command) {}
            }
        }
        offers.forEach(Thread::start)
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        offers.forEach { thread -> thread.join(5_000); assertFalse(thread.isAlive) }

        assertFalse(lifecycle.isOpen)
        val drained = queue.drain().first
        assertEquals(1, drained.size)
        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        assertEquals(1, destructions.get())
    }

    @Test
    fun cutoffSweepsOpenAndCloseQueuedWindowsExactlyOnce() {
        val queue = WaylandCloseQueue()
        val destructions = AtomicInteger()
        val open = WaylandCloseCommand(WaylandWindowLifecycle()) { destructions.incrementAndGet() }
        val queued = WaylandCloseCommand(WaylandWindowLifecycle()) { destructions.incrementAndGet() }
        queue.register(open); queue.register(queued)
        assertEquals(CloseOffer.QUEUED, queue.offer(queued) {})

        val swept = queue.cutOffAndSweep().first
        (queue.drain().first + swept).forEach(WaylandCloseCommand::destroyOnLoop)
        (queue.drain().first + swept).forEach(WaylandCloseCommand::destroyOnLoop)

        assertEquals(2, destructions.get())
        assertEquals(CloseOffer.ALREADY_CLOSED, queue.offer(open) {})
        assertTrue(swept.contains(open) && swept.contains(queued))
    }

    @Test
    fun signalFailureIsRecordedWithoutLosingTheQueuedCommand() {
        val queue = WaylandCloseQueue()
        val destructions = AtomicInteger()
        val command = WaylandCloseCommand(WaylandWindowLifecycle()) { destructions.incrementAndGet() }
        queue.register(command)
        val signalFailure = IllegalStateException("wake signal failed")

        assertEquals(CloseOffer.QUEUED, queue.offer(command) { throw signalFailure })

        val (drained, failures) = queue.drain()
        assertEquals(listOf(command), drained)
        assertEquals(listOf<Throwable>(signalFailure), failures)

        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        assertEquals(1, destructions.get())
    }

    @Test
    fun offeringAnUnregisteredCommandThrowsAndLeavesLifecycleOpen() {
        val queue = WaylandCloseQueue()
        val lifecycle = WaylandWindowLifecycle()
        val command = WaylandCloseCommand(lifecycle) {}

        assertFailsWith<IllegalStateException> { queue.offer(command) {} }
        assertTrue(lifecycle.isOpen)
    }

    @Test
    fun registerAfterCutoffThrows() {
        val queue = WaylandCloseQueue()
        queue.cutOffAndSweep()

        assertFailsWith<IllegalStateException> {
            queue.register(WaylandCloseCommand(WaylandWindowLifecycle()) {})
        }
    }
}
