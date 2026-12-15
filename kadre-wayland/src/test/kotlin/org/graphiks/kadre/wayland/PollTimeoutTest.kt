package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.ControlFlow

/**
 * The timeout is the difference between a 60 fps loop and one that spins at 11 000 fps, so it is
 * pinned here rather than only observed through the compositor.
 */
class PollTimeoutTest {

    @Test
    fun pollNeverBlocks() {
        assertEquals(0, pollTimeoutMillis(ControlFlow.Poll, Duration.ZERO))
        assertEquals(0, pollTimeoutMillis(ControlFlow.Poll, 42.milliseconds))
    }

    @Test
    fun waitBlocksWithoutATimeout() {
        assertEquals(-1, pollTimeoutMillis(ControlFlow.Wait, Duration.ZERO))
        assertEquals(-1, pollTimeoutMillis(ControlFlow.Wait, 3.days))
    }

    @Test
    fun waitUntilReturnsTheRemainingTime() {
        val now = 1000.milliseconds
        assertEquals(16, pollTimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now))
        assertEquals(1, pollTimeoutMillis(ControlFlow.WaitUntil(now + 1.milliseconds), now))
    }

    @Test
    fun anExpiredDeadlineMustNotBecomeAnInfiniteWait() {
        val now = 500.milliseconds
        assertEquals(0, pollTimeoutMillis(ControlFlow.WaitUntil(now), now))
        assertEquals(0, pollTimeoutMillis(ControlFlow.WaitUntil(now - 250.milliseconds), now))
    }

    @Test
    fun aDeadlineBeyondTwentyFourDaysIsCappedInsteadOfOverflowing() {
        val capped = pollTimeoutMillis(ControlFlow.WaitUntil(30.days), Duration.ZERO)
        assertEquals(Int.MAX_VALUE, capped)
    }
}
