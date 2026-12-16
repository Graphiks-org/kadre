package org.graphiks.kadre.wayland

import java.lang.foreign.Arena
import kotlin.time.Duration
import org.graphiks.kadre.Application
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kffi.posix.PollFd
import org.graphiks.kffi.posix.PosixWakeup
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandSeat

/**
 * The event loop of the Wayland backend.
 *
 * The three [ControlFlow] modes reduce to one `poll(2)` whose timeout is the only difference: 0 for
 * [ControlFlow.Poll], -1 for [ControlFlow.Wait], the remaining time for [ControlFlow.WaitUntil].
 */
internal class WaylandEventLoop(
    private val client: WaylandClient,
    displays: WaylandDisplays,
    seat: WaylandSeat?,
    capabilities: SeatCapabilities,
) : EventLoop {

    private val wakeup: PosixWakeup = PosixWakeup.open()

    private val host: WaylandHost = WaylandHost(client, displays, wakeup, seat, capabilities)

    private var closed: Boolean = false

    override fun runBlocking(application: Application) {
        check(!closed) { "this event loop has been closed" }

        host.install()
        application.onStart(host)

        while (!host.exitRequested) {
            pump(application)
            if (host.exitRequested) break
            application.onAboutToWait(host)
        }

        host.clearQueue()
        application.onExit(host)
    }

    override fun wakeUp() {
        wakeup.signal()
    }

    override fun close() {
        if (closed) return
        closed = true
        wakeup.close()
    }

    /**
     * Dispatch until the application has something to do, or until the control flow's deadline.
     *
     * The distinction matters more than it looks. Returning to the caller as soon as the socket has
     * bytes makes a Wayland game loop run at the speed of `wl_buffer.release`: the compositor hands
     * every buffer straight back, so the fd is readable on every iteration and a frame-rate deadline
     * is never honoured. Internal bookkeeping — a release, an acknowledgement — is therefore not
     * allowed to end the wait; only an event the application can observe does.
     */
    private fun pump(application: Application) {
        val flow = host.controlFlow
        while (true) {
            // Flush before waiting: a request still sitting in the client's queue is invisible to
            // the compositor we are about to block on, which turns a wait into a deadlock.
            client.flush()
            awaitEvents(pollTimeoutMillis(flow, host.now()))
            if (client.hasError()) return
            if (!client.dispatchPending()) return

            val delivered = host.dispatchQueued(application) + host.dispatchRequests(application)
            if (host.exitRequested) return
            if (delivered > 0) return

            when (flow) {
                ControlFlow.Poll -> return
                ControlFlow.Wait -> Unit
                is ControlFlow.WaitUntil -> if (flow.deadline - host.now() <= Duration.ZERO) return
            }
        }
    }

    /**
     * Prepare a read, wait for the display, then consume it.
     *
     * Every exit path that did not read must cancel the prepared read: leaving it armed makes the
     * next `wl_display_prepare_read` fail and wedges the connection.
     */
    private fun awaitEvents(timeoutMillis: Int) {
        if (client.prepareRead() != 0) {
            // The queue is not empty, or the display already failed: dispatching is the answer, and
            // a failed display is caught by the caller.
            return
        }
        if (pollDisplay(timeoutMillis)) {
            client.readEvents()
        } else {
            client.cancelRead()
        }
    }

    private fun pollDisplay(timeoutMillis: Int): Boolean {
        val arena = Arena.ofConfined()
        try {
            val descriptors = PollFd.allocate(arena, 2)
            PollFd.set(descriptors, 0, client.fileDescriptor, PollFd.POLLIN)
            PollFd.set(descriptors, 1, wakeup.readFd, PollFd.POLLIN)
            if (PollFd.poll(descriptors, 2, timeoutMillis) <= 0) {
                return false
            }
            if (PollFd.revents(descriptors, 1) != 0.toShort()) {
                wakeup.drain()
                return false
            }
            // A hung-up display is reported as readable here and turns into a read failure, which
            // the loop observes through `hasError` rather than spinning on a dead socket.
            return PollFd.revents(descriptors, 0) != 0.toShort()
        } finally {
            arena.close()
        }
    }

}

/** Roughly 24 days; `poll` takes an `Int` and the contract allows any deadline. */
private const val MAX_TIMEOUT_MILLIS: Long = Int.MAX_VALUE.toLong()

/**
 * The `poll(2)` timeout that expresses [flow] at [now].
 *
 * -1 means "no timeout": blocking forever is the whole point of [ControlFlow.Wait], and a deadline
 * already in the past must not become an infinite wait.
 */
internal fun pollTimeoutMillis(flow: ControlFlow, now: Duration): Int = when (flow) {
    ControlFlow.Poll -> 0
    ControlFlow.Wait -> -1
    is ControlFlow.WaitUntil -> {
        val remaining = flow.deadline - now
        if (remaining <= Duration.ZERO) {
            0
        } else {
            remaining.inWholeMilliseconds.coerceAtMost(MAX_TIMEOUT_MILLIS).toInt()
        }
    }
}
