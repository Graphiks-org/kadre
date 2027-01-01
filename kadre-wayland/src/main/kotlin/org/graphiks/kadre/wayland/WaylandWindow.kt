package org.graphiks.kadre.wayland

import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.Insets
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.SurfaceHost
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.wayland.managed.WaylandDecorationMode
import org.graphiks.kffi.wayland.managed.WaylandSurfaceListener
import org.graphiks.kffi.wayland.managed.WaylandToplevelDecoration

/**
 * One `xdg_toplevel` on the toolkit's connection.
 *
 * Pointer lock and cursor control are `null`, not stubs: this backend does not bind
 * `zwp_pointer_constraints_v1` or the cursor theme, and the contract's answer to "this platform does
 * not provide it" is an absent property.
 */
internal class WaylandWindow(
    override val id: WindowId,
    internal val backend: WaylandWindowBackend,
    private val attributes: WindowAttributes,
    private val deliver: (WaylandWindow, WindowEvent) -> Unit,
    private val closeQueue: WaylandCloseQueue,
    private val wakeUp: () -> Boolean,
) : Window {

    private val lifecycle = WaylandWindowLifecycle()

    internal val closeCommand = WaylandCloseCommand(lifecycle) {
        WaylandWindowCleanup(cleanupSteps()).destroy()
    }

    val isClosed: Boolean get() = !lifecycle.isOpen

    internal val surfaceHost: WaylandSurfaceHost =
        WaylandSurfaceHost(attributes.size.toPhysical(ScaleFactor.ONE), lifecycle::isOpen)

    override val surface: SurfaceHost get() = surfaceHost

    private val waylandChrome: WaylandChrome = WaylandChrome(this, attributes)

    override val chrome: WindowChrome get() = waylandChrome

    override val pointerLock: PointerLock? = null

    override val cursor: CursorControl? = null

    private val listeners: MutableList<WaylandSurfaceListener> = mutableListOf()

    /** `xdg_surface.configure` serial, held until the matching `xdg_toplevel.configure` arrives. */
    private var pendingSerial: Int = 0

    /** `xdg_toplevel.configure` size, held until the serial that must acknowledge it arrives. */
    private var pendingSize: PhysicalSize? = null

    private var configured: Boolean = false

    private var redrawRequested: Boolean = false

    private var closeRequested: Boolean = false

    /** Negotiated `zxdg_toplevel_decoration_v1`; null when unrequested or the manager is absent. */
    private var decoration: WaylandToplevelDecoration? = null

    /** Last mode the compositor selected; null until the first decoration configure arrives. */
    private var observedDecorationMode: WaylandDecorationMode? = null

    private var clientSideWarningPrinted: Boolean = false

    /**
     * Attach the compositor-side handlers. Must run before the first commit.
     *
     * An initial request failure is returned so the host can destroy the native objects instead of
     * handing out a window that cannot honour its creation attributes.
     */
    internal fun install(): RequestResult<Unit> {
        listeners += backend.xdgSurface.addConfigureListener(
            onConfigure = { serial -> onXdgConfigure(serial) },
            onFailure = { failure -> reportListenerFailure("xdg_surface.configure", failure) },
        )
        listeners += backend.toplevel.addEventsListener(
            onConfigure = { width, height, _ -> onToplevelConfigure(width, height) },
            onClose = { closeRequested = true },
            onFailure = { failure -> reportListenerFailure("xdg_toplevel.configure", failure) },
        )
        if (attributes.decorations) {
            // A factory exception propagates to the host, which cleans up the partial creation.
            val created = backend.client.createToplevelDecoration(backend.toplevel)
            if (created != null) {
                decoration = created
                // No dispatch or roundtrip between the factory and this listener: the compositor's
                // first mode configure must never arrive before its observer is installed.
                listeners += created.addConfigureListener(
                    onConfigure = { mode -> onDecorationConfigure(mode) },
                    onFailure = { failure ->
                        reportListenerFailure("zxdg_toplevel_decoration_v1.configure", failure)
                    },
                )
                created.setMode(WaylandDecorationMode.ServerSide)
            }
            // Null means the compositor advertises no decoration manager: kffi has already warned
            // once per client, and creation continues with no decoration object and no mode gate.
        }
        return waylandChrome.applyInitialState()
    }

    /**
     * Called after [install], once the requests are meant to reach the compositor.
     *
     * This bufferless commit is the entire reason a Wayland window has no size at creation: it is
     * the request for the first `configure`, and until the answer arrives nothing is known about how
     * large the surface will be.
     */
    internal fun requestFirstConfigure() {
        backend.surface.commit()
    }

    override fun requestRedraw() {
        if (isClosed || redrawRequested) return
        redrawRequested = true
        // Best-effort wake: a failed signal only delays delivery to the loop's next turn and the
        // request flag is already set, so the failure is reported rather than thrown. These have no
        // error channel; close() is the checked variant that records the failure on the queue.
        if (!wakeUp()) {
            System.err.println("kadre: redraw wakeup failed for window ${id.raw}")
        }
    }

    override fun requestClose() {
        if (isClosed || closeRequested) return
        closeRequested = true
        if (!wakeUp()) {
            System.err.println("kadre: close-request wakeup failed for window ${id.raw}")
        }
    }

    /**
     * Enqueue the destruction and return: the native proxies are closed on the event-loop thread,
     * not on the calling thread. The first offer wins the lifecycle CAS; later calls are an
     * idempotent no-op. The handle is invalidated immediately so a call beginning after this
     * returns never observes it again.
     */
    override fun close() {
        closeQueue.offer(closeCommand) {
            if (!wakeUp()) {
                throw IllegalStateException("Wayland close wakeup failed for window ${id.raw}")
            }
        }
        surfaceHost.invalidate()
    }

    /**
     * The destruction steps in wire order: listeners, decoration, toplevel, xdg-surface, surface.
     * The decoration role is destroyed before the toplevel it decorates; the manager belongs to
     * the client. Every step is attempted by [WaylandWindowCleanup], which preserves the first
     * failure and attaches later ones as suppressed.
     */
    private fun cleanupSteps(): List<() -> Unit> = buildList {
        listeners.forEach { listener -> add { listener.revoke() } }
        add {
            decoration?.close()
            decoration = null
            observedDecorationMode = null
        }
        add { backend.toplevel.close() }
        add { backend.xdgSurface.close() }
        add { backend.surface.close() }
    }

    internal fun consumeRedrawRequest(): Boolean {
        val pending = redrawRequested
        redrawRequested = false
        return pending
    }

    internal fun consumeCloseRequest(): Boolean {
        val pending = closeRequested
        closeRequested = false
        return pending
    }

    private fun onXdgConfigure(serial: Int) {
        pendingSerial = serial
        applyPendingConfigure()
    }

    /**
     * Record the compositor-selected decoration mode and release the first-configure gate.
     *
     * A compositor that answers the SSD request with client-side decorations is reported once;
     * kadre draws no fallback either way, so the public chrome state is left untouched.
     */
    private fun onDecorationConfigure(mode: WaylandDecorationMode) {
        if (isClosed) return
        observedDecorationMode = mode
        if (mode == WaylandDecorationMode.ClientSide && !clientSideWarningPrinted) {
            clientSideWarningPrinted = true
            System.err.println("kadre: compositor selected client-side decoration on window ${id.raw}")
        }
        applyPendingConfigure()
    }

    private fun onToplevelConfigure(width: Int, height: Int) {
        if (isClosed) return
        // A zero edge is the compositor saying "you choose". Collapsing to zero would be a drawable
        // of no pixels, so the current extent is kept instead.
        pendingSize = PhysicalSize(
            width = if (width > 0) width else surfaceHost.sizePx.width,
            height = if (height > 0) height else surfaceHost.sizePx.height,
        )
        applyPendingConfigure()
    }

    /**
     * Act once both halves of the configure handshake have arrived.
     *
     * `xdg_toplevel.configure` carries the size and `xdg_surface.configure` carries the serial that
     * acknowledges it, and either may arrive first. Acting on half of it is what leaves a window
     * permanently unmapped: the compositor is waiting for an `ack_configure` nobody will send.
     */
    private fun applyPendingConfigure() {
        if (isClosed) return
        val serial = pendingSerial
        if (serial == 0) return
        val requested = pendingSize ?: return
        // A negotiated decoration adds a third half to the handshake: whatever the order the events
        // arrive in, the first acknowledge waits for the compositor's mode too. The observed mode
        // is kept, so later configures pass this gate once it has opened.
        if (decoration != null && observedDecorationMode == null) return
        pendingSerial = 0
        pendingSize = null

        backend.xdgSurface.ackConfigure(serial)
        val previous = surfaceHost.sizePx
        surfaceHost.applyConfigure(requested, surfaceHost.scale)
        // Committing is what makes the acknowledgement effective: without it the compositor keeps
        // resending the same configure, forever.
        backend.surface.commit()

        if (!configured) {
            configured = true
            surfaceHost.expose(nativeSurface())
            deliver(
                this,
                WindowEvent.Surface(SurfaceEvent.Created(nativeSurface(), requested, surfaceHost.scale)),
            )
            return
        }
        if (requested != previous) {
            deliver(
                this,
                WindowEvent.Surface(SurfaceEvent.Resized(requested, surfaceHost.scale)),
            )
            deliver(this, WindowEvent.Resized(requested.toLogical(surfaceHost.scale), surfaceHost.scale))
        }
    }

    /**
     * kffi isolates exceptions thrown inside a native upcall, and its default reporter drops them.
     * A silent listener failure looks exactly like a compositor that never answered, so it is
     * reported instead.
     */
    private fun reportListenerFailure(source: String, failure: Throwable) {
        System.err.println("kadre: $source listener failed on window ${id.raw}: $failure")
        failure.printStackTrace()
    }

    private fun nativeSurface(): NativeSurface = NativeSurface.Wayland(
        display = NativeAddress(backend.client.displayProxyAddress),
        surface = NativeAddress(backend.surface.proxyAddress),
    )
}

/**
 * Size, scale and handle of a Wayland surface, updated only from a configure.
 *
 * Scale remains `ONE` in this first version: output enter/leave and fractional-scale tracking are
 * not wired yet, so scaled outputs are outside the supported envelope. The handle is invalidated
 * before the native proxies are destroyed.
 *
 * [current] answers `null` unless [isOpen] still reports the lifecycle `OPEN`, so a call beginning
 * after `close()` returns never observes the handle again. A call overlapping the close can still
 * return the previously borrowed handle: borrowed renderer handles cannot be revoked, and using one
 * after logical close is forbidden.
 */
internal class WaylandSurfaceHost(
    initialSize: PhysicalSize,
    private val isOpen: () -> Boolean,
) : SurfaceHost {

    @Volatile
    private var handle: NativeSurface? = null

    override val current: NativeSurface? get() = if (isOpen()) handle else null

    override var sizePx: PhysicalSize = initialSize
        private set

    override var scale: ScaleFactor = ScaleFactor.ONE
        private set

    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)

    override val insets: Insets = Insets.ZERO

    fun applyConfigure(size: PhysicalSize, newScale: ScaleFactor) {
        sizePx = size
        scale = newScale
    }

    fun expose(surface: NativeSurface) {
        handle = surface
    }

    /** Called before the native proxies are destroyed, so no renderer can reuse their addresses. */
    fun invalidate() {
        handle = null
    }
}

/**
 * Window chrome over `xdg_toplevel`.
 *
 * Server-side decorations are negotiated at creation through `xdg-decoration` v1 when
 * [WindowAttributes.decorations] asks for them: the window requests `ServerSide` and records the
 * mode the compositor selects. The runtime [decorations] toggle remains stored but unapplied, and
 * [level] and [visible] still have no Wayland equivalent without `wlr-layer-shell`: they store what
 * was asked for and cannot enforce it. These properties are `var`s in the contract, so there is no
 * error channel to report that through — the honest workaround is [WaylandToolkit.supports] not
 * claiming [org.graphiks.kadre.Capability.DECORATIONS] or
 * [org.graphiks.kadre.Capability.WINDOW_CHROME] until every property those capabilities describe is
 * enforced.
 *
 * Once the window is closed, requests report `RequestError.Invalid` and property writes are ignored,
 * so no message reaches a destroyed proxy.
 */
internal class WaylandChrome(
    private val window: WaylandWindow,
    private val attributes: WindowAttributes,
) : WindowChrome {

    private val toplevel get() = window.backend.toplevel

    override var title: String = attributes.title
        set(value) {
            if (window.isClosed) return
            field = value
            toplevel.setTitle(value)
        }

    override var visible: Boolean = attributes.visible
        set(value) {
            if (window.isClosed) return
            field = value
        }

    override var resizable: Boolean = attributes.resizable
        set(value) {
            if (window.isClosed) return
            field = value
            if (value) {
                toplevel.setMinSize(0, 0)
                toplevel.setMaxSize(0, 0)
            } else {
                clampToCurrentSize()
            }
        }

    override var decorations: Boolean = attributes.decorations
        set(value) {
            if (window.isClosed) return
            field = value
        }

    override var level: WindowLevel = attributes.level
        set(value) {
            if (window.isClosed) return
            field = value
        }

    internal fun applyInitialState(): RequestResult<Unit> {
        toplevel.setTitle(attributes.title)
        if (attributes.appId.isNotEmpty()) {
            toplevel.setAppId(attributes.appId)
        }
        if (!attributes.resizable) {
            clampToCurrentSize()
        }
        attributes.minSize?.let { size ->
            val result = setMinSize(size)
            if (result is RequestResult.Failure) return result
        }
        if (attributes.fullscreen != null) {
            val result = setFullscreen(attributes.fullscreen)
            if (result is RequestResult.Failure) return result
        }
        return RequestResult.Success(Unit)
    }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        return RequestResult.Failure(
            RequestError.Unsupported(
                "Wayland has no client-side positioning: a $position request belongs to the compositor",
            ),
        )
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        if (size == null) {
            toplevel.setMinSize(0, 0)
            return RequestResult.Success(Unit)
        }
        val scale = window.surfaceHost.scale.value
        toplevel.setMinSize((size.width * scale).toInt(), (size.height * scale).toInt())
        return RequestResult.Success(Unit)
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        if (size == null) {
            toplevel.setMaxSize(0, 0)
            return RequestResult.Success(Unit)
        }
        val scale = window.surfaceHost.scale.value
        toplevel.setMaxSize((size.width * scale).toInt(), (size.height * scale).toInt())
        return RequestResult.Success(Unit)
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        return when (mode) {
            null -> {
                toplevel.unsetFullscreen()
                RequestResult.Success(Unit)
            }

            is FullscreenMode.Borderless -> {
                toplevel.setFullscreen(null)
                RequestResult.Success(Unit)
            }

            is FullscreenMode.Exclusive -> RequestResult.Failure(
                RequestError.Unsupported(
                    "xdg_toplevel fullscreen does not switch the output mode, so no mode can be requested exclusively",
                ),
            )
        }
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))

    private fun clampToCurrentSize() {
        val size = window.surfaceHost.sizePx
        toplevel.setMinSize(size.width, size.height)
        toplevel.setMaxSize(size.width, size.height)
    }
}
