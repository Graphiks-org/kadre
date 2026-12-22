package org.graphiks.kadre.wayland

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.graphiks.kffi.posix.PollFd
import org.graphiks.kffi.posix.PosixException

internal enum class PollOutcome {
    DISPLAY_READY,
    WAKE_ONLY,
    INTERRUPTED,
    FAILED,
}

internal data class PollEventBits(
    val input: Short,
    val error: Short,
    val hangup: Short,
    val invalid: Short,
) {
    val terminal: Int get() = error.toInt() or hangup.toInt() or invalid.toInt()

    companion object {
        fun posix(): PollEventBits = PollEventBits(
            input = PollFd.POLLIN,
            error = PollFd.POLLERR,
            hangup = PollFd.POLLHUP,
            invalid = PollFd.POLLNVAL,
        )
    }
}

internal class DisplayPoller(
    private val displayFd: Int,
    private val wakeFd: Int,
    private val drainWake: () -> Unit,
    private val events: PollEventBits = PollEventBits.posix(),
    private val pollCall: (MemorySegment, Long, Int) -> Int = PollFd::poll,
) {
    fun poll(timeoutMillis: Int): PollOutcome {
        Arena.ofConfined().use { arena ->
            val descriptors = PollFd.allocate(arena, 2)
            PollFd.set(descriptors, 0, displayFd, events.input)
            PollFd.set(descriptors, 1, wakeFd, events.input)
            val ready = try {
                pollCall(descriptors, 2, timeoutMillis)
            } catch (failure: PosixException) {
                return if (failure.errno == EINTR_ERRNO) {
                    PollOutcome.INTERRUPTED
                } else {
                    PollOutcome.FAILED
                }
            }
            if (ready < 0) return PollOutcome.FAILED
            if (ready == 0) return PollOutcome.INTERRUPTED

            val displayEvents = PollFd.revents(descriptors, 0).toInt()
            if (displayEvents and events.terminal != 0) return PollOutcome.FAILED
            val wakeEvents = PollFd.revents(descriptors, 1).toInt()
            if (wakeEvents and events.terminal != 0) return PollOutcome.FAILED
            if (wakeEvents and events.input.toInt() != 0) {
                drainWake()
                return PollOutcome.WAKE_ONLY
            }
            return if (displayEvents and events.input.toInt() != 0) {
                PollOutcome.DISPLAY_READY
            } else {
                PollOutcome.INTERRUPTED
            }
        }
    }

    private companion object {
        // kffi-posix keeps EINTR internal; Wayland targets Linux, where its errno value is stable.
        const val EINTR_ERRNO: Int = 4
    }
}
