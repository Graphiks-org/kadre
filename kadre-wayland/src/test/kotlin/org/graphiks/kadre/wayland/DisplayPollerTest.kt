package org.graphiks.kadre.wayland

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kffi.posix.PollFd
import org.graphiks.kffi.posix.PosixException

private val TEST_EVENTS = PollEventBits(
    input = 0x01,
    error = 0x08,
    hangup = 0x10,
    invalid = 0x20,
)

class DisplayPollerTest {

    @Test
    fun eintrIsAnInterruptionNotAnEscape() {
        val poller = DisplayPoller(displayFd = 3, wakeFd = 4, drainWake = {}, events = TEST_EVENTS) { _, _, _ ->
            throw PosixException("poll", 4)
        }

        assertEquals(PollOutcome.INTERRUPTED, poller.poll(-1))
    }

    @Test
    fun timeoutIsAnInterruptionNotAFailure() {
        val poller = DisplayPoller(displayFd = 3, wakeFd = 4, drainWake = {}, events = TEST_EVENTS) { _, _, _ -> 0 }

        assertEquals(PollOutcome.INTERRUPTED, poller.poll(0))
    }

    @Test
    fun displayInputIsReady() {
        val poller = DisplayPoller(displayFd = 3, wakeFd = 4, drainWake = {}, events = TEST_EVENTS) { descriptors, _, _ ->
            descriptors.setRevents(index = 0, TEST_EVENTS.input)
            1
        }

        assertEquals(PollOutcome.DISPLAY_READY, poller.poll(-1))
    }

    @Test
    fun wakeIsDrainedAndReportedSeparately() {
        var drained = false
        val poller = DisplayPoller(
            displayFd = 3,
            wakeFd = 4,
            drainWake = { drained = true },
            events = TEST_EVENTS,
        ) { descriptors, _, _ ->
            descriptors.setRevents(index = 1, TEST_EVENTS.input)
            1
        }

        assertEquals(PollOutcome.WAKE_ONLY, poller.poll(-1))
        assertTrue(drained)
    }

    @Test
    fun displayHangupIsAFailure() {
        val poller = DisplayPoller(displayFd = 3, wakeFd = 4, drainWake = {}, events = TEST_EVENTS) { descriptors, _, _ ->
            descriptors.setRevents(index = 0, TEST_EVENTS.hangup)
            1
        }

        assertEquals(PollOutcome.FAILED, poller.poll(-1))
    }
}

private fun MemorySegment.setRevents(index: Int, value: Short) {
    set(ValueLayout.JAVA_SHORT, index * PollFd.SIZE_BYTES + 6, value)
}
