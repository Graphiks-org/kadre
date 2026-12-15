package org.graphiks.kadre.wayland

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.posix.PosixWakeup
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandWindowingException

internal class WaylandHost(
    private val client: WaylandClient,
    private val topology: WaylandDisplays,
    private val wakeup: PosixWakeup,
) : ApplicationHost {

    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val windows: MutableList<WaylandWindow> = mutableListOf()
    private val pending: ArrayDeque<PendingWindowEvent> = ArrayDeque()
    private val originNanos: Long = System.nanoTime()
    private var nextWindowId: Long = 1L

    var exitRequested: Boolean = false
        private set

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> {
        if (exitRequested) {
            return RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
        }
        return try {
            val surface = client.createSurface()
            val xdgSurface = client.createXdgSurface(surface)
            val toplevel = client.createToplevel(xdgSurface)
            val window = WaylandWindow(
                id = WindowId(nextWindowId++),
                backend = WaylandWindowBackend(client, surface, xdgSurface, toplevel),
                attributes = attributes,
                deliver = ::enqueue,
            )
            window.install()
            windows.add(window)
            window.requestFirstConfigure()
            RequestResult.Success(window)
        } catch (failure: WaylandWindowingException) {
            RequestResult.Failure(
                RequestError.Platform(0L, failure.message ?: "the compositor refused to create a toplevel"),
            )
        }
    }

    override fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes,
    ): RequestResult<Window> = RequestResult.Failure(
        RequestError.Unsupported(
            "adopting an existing ${target::class.simpleName} needs a wl_surface wrapper that kffi-wayland " +
                "does not expose: its WaylandSurface constructor is internal, so an address cannot be " +
                "turned back into a proxy",
        ),
    )

    override fun windows(): List<Window> = openWindows()

    override fun window(id: WindowId): Window? = windows.firstOrNull { it.id == id && !it.isClosed }

    override fun displays(): DisplayTopology = topology

    override fun gamepads(): GamepadSource? = null

    override fun wakeUp() {
        wakeup.signal()
    }

    override fun exit() {
        exitRequested = true
        // A loop blocked in poll would otherwise never see the flag: exiting is a wakeup.
        wakeup.signal()
    }

    internal fun openWindows(): List<WaylandWindow> = windows.filterNot(WaylandWindow::isClosed)

    /** Queue an event produced inside a native upcall; it is delivered after dispatch returns. */
    internal fun enqueue(window: WaylandWindow, event: WindowEvent) {
        pending.addLast(PendingWindowEvent(window, event))
    }

    /**
     * Deliver everything the last dispatch produced.
     *
     * A closed window keeps its id but must not receive anything: the queue can hold events for a
     * window the application closed while they were already in flight.
     */
    internal fun dispatchQueued(application: Application): Int {
        var delivered = 0
        while (pending.isNotEmpty()) {
            val queued = pending.removeFirst()
            if (!queued.window.isClosed) {
                application.onWindowEvent(queued.window.id, queued.event)
                delivered++
            }
        }
        return delivered
    }

    /** Emit at most one redraw and one close request per window, coalescing repeats. */
    internal fun dispatchRequests(application: Application): Int {
        var delivered = 0
        for (window in openWindows()) {
            if (window.consumeRedrawRequest()) {
                application.onWindowEvent(window.id, WindowEvent.RedrawRequested)
                delivered++
            }
            if (window.consumeCloseRequest()) {
                application.onWindowEvent(window.id, WindowEvent.CloseRequested)
                delivered++
            }
        }
        return delivered
    }

    internal fun clearQueue() {
        pending.clear()
    }
}

private class PendingWindowEvent(
    val window: WaylandWindow,
    val event: WindowEvent,
)
