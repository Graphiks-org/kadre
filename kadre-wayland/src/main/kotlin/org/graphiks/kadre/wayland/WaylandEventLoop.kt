package org.graphiks.kadre.wayland

import kotlin.time.Duration
import org.graphiks.kadre.Application
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.EventLoop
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
    private val display: WaylandDisplayOps,
    private val tracker: WaylandOutputTracker,
    private val host: WaylandHostOps,
    private val poller: DisplayPoller,
    private val wakeup: PosixWakeup,
) : EventLoop {

    internal companion object {
        fun create(
            client: WaylandClient,
            tracker: WaylandOutputTracker,
            seat: WaylandSeat?,
            capabilities: SeatCapabilities,
        ): WaylandEventLoop {
            val wakeup = PosixWakeup.open()
            val display = KffiWaylandDisplayOps(client)
            val poller = DisplayPoller(display.fileDescriptor, wakeup.readFd, drainWake = { wakeup.drain() })
            val host = WaylandHost(client, tracker, wakeup, seat, capabilities)
            return WaylandEventLoop(display, tracker, host, poller, wakeup)
        }
    }

    init {
        // Output upcalls only record raw events and wake the loop; the drain happens here, on
        // this thread, outside native dispatch. Lambda rather than a callable reference:
        // PosixWakeup.signal() returns Boolean and the port takes () -> Unit.
        tracker.installWakeUp { wakeup.signal() }
    }

    private var closed: Boolean = false

    override fun runBlocking(application: Application) {
        check(!closed) { "this event loop has been closed" }
        var failure: Throwable? = null
        try {
            host.install()
            application.onStart(host)
            while (!host.exitRequested) {
                pump(application)
                if (host.exitRequested) break
                application.onAboutToWait(host)
            }
        } catch (thrown: Throwable) {
            failure = thrown
        }
        // Normal destruction finishes before onExit; exceptional unwinding preserves the primary
        // exception and suppresses the cleanup failure. PR2 expands this to the full callback policy.
        try { host.cutOffAndDestroyWindows() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        try { host.clearQueue() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        if (failure != null) throw failure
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
            display.flush()
            val outcome = awaitEvents(pollTimeoutMillis(flow, host.now()))
            if (outcome == PollOutcome.FAILED || display.hasError()) {
                host.terminate(application)
                return
            }
            if (!display.dispatchPending()) {
                host.terminate(application)
                return
            }

            // Closes offered from any thread are destroyed here, on the loop thread, after the
            // native dispatch that may have queued them and before the batch is delivered.
            host.drainCloseCommands()

            // The dispatch above ran every pending upcall, which only recorded raw events; the
            // drain below binds, publishes and coalesces on this thread, outside native dispatch.
            val displayEvents = tracker.drainBatch()
            val delivered = deliverBatch(
                displayEvents,
                deliverDisplay = { application.onDeviceEvent(it) },
                deliverWindows = { host.dispatchQueued(application) + host.dispatchRequests(application) },
            )
            if (host.exitRequested) return
            // A bare wakeup is application-observable even when it carried no Wayland event:
            // returning here is what allows onAboutToWait to run under Wait and WaitUntil.
            if (delivered > 0 || outcome == PollOutcome.WAKE_ONLY) return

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
    private fun awaitEvents(timeoutMillis: Int): PollOutcome {
        if (display.prepareRead() != 0) {
            // The queue is not empty, or the display already failed: dispatching is the answer, and
            // a failed display is caught by the caller. No read was armed, so none must be cancelled.
            return PollOutcome.INTERRUPTED
        }
        return when (val outcome = poller.poll(timeoutMillis)) {
            PollOutcome.DISPLAY_READY -> if (display.readEvents()) {
                PollOutcome.DISPLAY_READY
            } else {
                PollOutcome.FAILED
            }

            else -> {
                display.cancelRead()
                outcome
            }
        }
    }

}

/**
 * Delivers one drained batch: every display event first, then the window events the same dispatch
 * produced, so an application always sees a topology change before the window events that follow
 * it. Returns the total number of delivered events.
 */
internal fun deliverBatch(
    displayEvents: List<DisplayEvent>,
    deliverDisplay: (DisplayEvent) -> Unit,
    deliverWindows: () -> Int,
): Int {
    var delivered = 0
    for (event in displayEvents) {
        deliverDisplay(event)
        delivered++
    }
    return delivered + deliverWindows()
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
