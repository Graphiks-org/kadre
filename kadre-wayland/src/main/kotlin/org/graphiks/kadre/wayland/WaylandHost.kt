package org.graphiks.kadre.wayland

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.posix.PosixWakeup
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandSeat
import org.graphiks.kffi.wayland.managed.WaylandSurface
import org.graphiks.kffi.wayland.managed.WaylandToplevel
import org.graphiks.kffi.wayland.managed.WaylandWindowingException
import org.graphiks.kffi.wayland.managed.WaylandXdgSurface

internal class WaylandHost(
    private val client: WaylandClient,
    private val tracker: WaylandOutputTracker,
    private val wakeup: PosixWakeup,
    seat: WaylandSeat?,
    capabilities: SeatCapabilities,
) : WaylandHostOps {

    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val windows: MutableList<WaylandWindow> = mutableListOf()
    private val pending: ArrayDeque<PendingWindowEvent> = ArrayDeque()
    private val closeQueue = WaylandCloseQueue()
    private val originNanos: Long = System.nanoTime()
    private var nextWindowId: Long = 1L

    /**
     * `null` on a compositor that advertises no seat, which is a legitimate configuration rather
     * than a failure: the windows simply never report focus.
     */
    private val input: WaylandInput? = seat?.let { bound -> WaylandInput(bound, capabilities, ::windowAt, ::enqueue) }

    override var exitRequested: Boolean = false
        private set

    private var terminated: Boolean = false

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> {
        if (exitRequested || terminated) {
            return RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
        }
        // Refused before the first proxy exists: a request Wayland cannot honour must not create
        // a wl_surface, an xdg_surface or an xdg_toplevel only to destroy them again.
        validateCreationAttributes(attributes)?.let { error ->
            return RequestResult.Failure(error)
        }
        var surface: WaylandSurface? = null
        var xdgSurface: WaylandXdgSurface? = null
        var toplevel: WaylandToplevel? = null
        var window: WaylandWindow? = null
        try {
            val newSurface = client.createSurface()
            surface = newSurface
            val newXdgSurface = client.createXdgSurface(newSurface)
            xdgSurface = newXdgSurface
            val newToplevel = client.createToplevel(newXdgSurface)
            toplevel = newToplevel
            val newWindow = WaylandWindow(
                id = WindowId(nextWindowId++),
                backend = WaylandWindowBackend(client, newSurface, newXdgSurface, newToplevel),
                attributes = attributes,
                deliver = ::enqueue,
                closeQueue = closeQueue,
                wakeUp = wakeup::signal,
            )
            window = newWindow
            // Register before installation: once the window exists, including when installation
            // fails below, its destruction goes through the close queue rather than inline.
            closeQueue.register(newWindow.closeCommand)
            windows.add(newWindow)
            val installed = newWindow.install()
            if (installed is RequestResult.Failure) {
                newWindow.close()
                return RequestResult.Failure(installed.error)
            }
            newWindow.requestFirstConfigure()
            return RequestResult.Success(newWindow)
        } catch (failure: Exception) {
            val created = window
            if (created != null) {
                created.close()
            } else {
                toplevel?.close()
                xdgSurface?.close()
                surface?.close()
            }
            if (failure is WaylandWindowingException) {
                return RequestResult.Failure(
                    RequestError.Platform(0L, failure.message ?: "the compositor refused to create a toplevel"),
                )
            }
            throw failure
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

    override fun displays(): DisplayTopology = tracker.topology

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

    /** Subscribe to the seat. Idempotent per event loop; the listeners die with the host. */
    override fun install() {
        input?.install()
    }

    /**
     * The window a surface address belongs to.
     *
     * Closed windows are skipped although their address may already have been reused by a new
     * surface: a proxy released and reallocated at the same address is a different surface.
     */
    private fun windowAt(address: Long): WaylandWindow? {
        if (address == 0L) return null
        return windows.firstOrNull { window ->
            !window.isClosed && window.backend.surface.proxyAddress == address
        }
    }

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
    override fun dispatchQueued(application: Application): Int {
        // Input is converted at the end of the batch, so that a key sees the modifier state its own
        // batch ends on rather than the one that preceded it.
        input?.flush()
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
    override fun dispatchRequests(application: Application): Int {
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

    /** Invalidate every live surface, deliver `Lost`, then let `runBlocking` return through `onExit`. */
    override fun terminate(application: Application) {
        if (terminated) return
        terminated = true
        input?.flush()
        for (window in openWindows()) {
            window.surfaceHost.invalidate()
            enqueue(window, WindowEvent.Surface(SurfaceEvent.Lost))
        }
        dispatchQueued(application)
        exitRequested = true
        wakeup.signal()
    }

    override fun clearQueue() {
        pending.clear()
    }

    /** Destroy the closes offered since the last drain, on the loop thread. */
    override fun drainCloseCommands() {
        val (commands, failures) = closeQueue.drain()
        destroyCommands(commands, failures)
    }

    /**
     * Cut the queue off and sweep every registered window — including still-`OPEN` ones — so
     * teardown destroys them all on the loop thread. The sweep reads the queue's registry, never
     * [openWindows], so a window already queued for close is not filtered out.
     */
    override fun cutOffAndDestroyWindows() {
        val (commands, failures) = closeQueue.cutOffAndSweep()
        destroyCommands(commands, failures)
    }

    /**
     * Attempt every command's destruction even after a failure: the first failure is thrown and
     * later ones are attached as suppressed. [WaylandCloseCommand.destroyOnLoop] is idempotent, so
     * a command already destroyed by an earlier drain is a no-op here.
     */
    private fun destroyCommands(
        commands: List<WaylandCloseCommand>,
        failures: List<Throwable>,
    ) {
        val allFailures = failures.toMutableList()
        for (command in commands) {
            try { command.destroyOnLoop() } catch (failure: Throwable) { allFailures += failure }
        }
        throwCombinedFailures(allFailures)
    }
}

private class PendingWindowEvent(
    val window: WaylandWindow,
    val event: WindowEvent,
)

/**
 * Creation attributes Wayland cannot honour, checked before any native proxy is created.
 *
 * Wayland leaves activation to the compositor: there is no client-side request that shows a
 * toplevel without activating it, so an explicit `activateOnShow = false` is refused with
 * [RequestError.Unsupported] instead of being ignored. The default `true` and a non-empty
 * [WindowAttributes.appId] (applied as the toplevel `app_id`) are accepted.
 */
internal fun validateCreationAttributes(attributes: WindowAttributes): RequestError? {
    if (!attributes.activateOnShow) {
        return RequestError.Unsupported(
            "Wayland has no client-side activation policy: activateOnShow=false is not implemented",
        )
    }
    return null
}
