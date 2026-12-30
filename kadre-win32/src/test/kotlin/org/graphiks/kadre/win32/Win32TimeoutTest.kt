package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.ControlFlow

class Win32TimeoutTest {
    @Test
    fun pollNeverBlocks() {
        assertEquals(0, win32TimeoutMillis(ControlFlow.Poll, Duration.ZERO))
        assertEquals(0, win32TimeoutMillis(ControlFlow.Poll, 42.milliseconds))
    }

    @Test
    fun waitUsesTheInfiniteDwordValue() {
        assertEquals(-1, win32TimeoutMillis(ControlFlow.Wait, Duration.ZERO))
        assertEquals(-1, win32TimeoutMillis(ControlFlow.Wait, 3.days))
    }

    @Test
    fun waitUntilUsesTheRemainingTimeAndRoundsSubMillisecondsUp() {
        val now = 1000.milliseconds
        assertEquals(16, win32TimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now))
        assertEquals(1, win32TimeoutMillis(ControlFlow.WaitUntil(now + 500.microseconds), now))
    }

    @Test
    fun expiredDeadlinesNeverBecomeInfiniteWaits() {
        val now = 500.milliseconds
        assertEquals(0, win32TimeoutMillis(ControlFlow.WaitUntil(now), now))
        assertEquals(0, win32TimeoutMillis(ControlFlow.WaitUntil(now - 250.milliseconds), now))
    }

    @Test
    fun longDeadlinesAreCappedInsteadOfOverflowing() {
        assertEquals(
            Int.MAX_VALUE,
            win32TimeoutMillis(ControlFlow.WaitUntil(30.days), Duration.ZERO),
        )
    }

    @Test
    fun recoveryDeadlinesBoundWaitAndWaitUntil() {
        val now = 1000.milliseconds
        assertEquals(0, win32TimeoutMillis(ControlFlow.Poll, now, 5_000_000L))
        assertEquals(-1, win32TimeoutMillis(ControlFlow.Wait, now))
        assertEquals(0, win32TimeoutMillis(ControlFlow.Wait, now, 0L))
        assertEquals(5, win32TimeoutMillis(ControlFlow.Wait, now, 5_000_000L))
        assertEquals(
            5,
            win32TimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now, 5_000_000L),
        )
        assertEquals(
            16,
            win32TimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now, 20_000_000L),
        )
        assertEquals(
            0,
            win32TimeoutMillis(ControlFlow.WaitUntil(now), now, 5_000_000L),
        )
    }

    @Test
    fun recoverySubMillisecondsAndLongDelaysAreSafe() {
        assertEquals(1, win32TimeoutMillis(ControlFlow.Wait, Duration.ZERO, 500L))
        assertEquals(
            Int.MAX_VALUE,
            win32TimeoutMillis(ControlFlow.Wait, Duration.ZERO, Long.MAX_VALUE),
        )
    }
}
