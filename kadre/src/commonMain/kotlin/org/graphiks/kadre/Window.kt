package org.graphiks.kadre

import kotlin.jvm.JvmInline

/** Stable identity of a window for the lifetime of the process. */
@JvmInline
public value class WindowId(public val raw: Long)

/** Stacking intent. Honoured through [WindowChrome.level] where the platform allows it. */
public enum class WindowLevel {
    NORMAL,
    ALWAYS_ON_TOP,
    ALWAYS_ON_BOTTOM,
}

/**
 * How a window is created.
 *
 * [visible] defaults to `false` on purpose: a window shown before its first frame produces a white
 * flash, and every backend has to create the native surface before it can be drawn to. Callers show
 * the window from their first successful frame, or set `visible = true` if they accept the flash.
 */
public data class WindowAttributes(
    public val title: String = "",
    public val size: LogicalSize = LogicalSize(1280.0, 720.0),
    public val minSize: LogicalSize? = null,
    public val visible: Boolean = false,
    public val resizable: Boolean = true,
    public val decorations: Boolean = true,
    public val level: WindowLevel = WindowLevel.NORMAL,
    public val fullscreen: FullscreenMode? = null,
    /**
     * Requirements the consumer's rendering API imposes on the native handle.
     *
     * These cannot be applied after creation on some platforms (X11 visual, macOS layer backing), so
     * they are part of the creation attributes rather than setters.
     */
    public val surfaceRequirements: SurfaceRequirements = SurfaceRequirements(),
    /**
     * Application identity sent to the window system when it has one, such as Wayland's `app_id`.
     * Empty leaves the identity unset; the demo opts into its own id instead of the backend
     * imposing one on every consumer.
     */
    public val appId: String = "",
)

/**
 * Window and display behaviour, available on platforms that have real windows.
 *
 * `null` on [Window.chrome] means the platform has no chrome to control, not that it is
 * unimplemented: the web canvas and the mobile views are hosted by the application, so there is no
 * window to title, decorate or move.
 */
public interface WindowChrome {
    public var title: String

    /** Show or hide the window. Hiding must not destroy the surface. */
    public var visible: Boolean

    public var resizable: Boolean

    /** Toggle server-side or client-side decorations at runtime. */
    public var decorations: Boolean

    public var level: WindowLevel

    /** Move the window's outer frame. [RequestError.Unsupported] on Wayland. */
    public fun setPosition(position: LogicalPosition): RequestResult<Unit>

    public fun setMinSize(size: LogicalSize?): RequestResult<Unit>

    public fun setMaxSize(size: LogicalSize?): RequestResult<Unit>

    /**
     * Enter or leave fullscreen.
     *
     * [FullscreenMode.Borderless] is available wherever a window is; [FullscreenMode.Exclusive] is
     * only honoured where [Capability.EXCLUSIVE_FULLSCREEN] is reported, and is a no-op request
     * elsewhere (reported as [RequestError.Unsupported], never silently downgraded).
     */
    public fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit>
}

/**
 * A native window and the surface it exposes.
 *
 * A window is not a rendering object: it owns a [SurfaceHost] and a set of optional capabilities.
 * Nothing here names a graphics API. The consumer reads [SurfaceHost.current] and passes the handle
 * to Vulkan, D3D12, Metal, WebGPU, a software rasterizer, or nothing at all.
 *
 * Closing is idempotent. Using a closed window reports [RequestError.Invalid].
 */
public interface Window : AutoCloseable {
    public val id: WindowId

    public val surface: SurfaceHost

    /** `null` when the platform has no window chrome to control (mobile, web). */
    public val chrome: WindowChrome?

    /** `null` when pointer locking is not available. */
    public val pointerLock: PointerLock?

    /** `null` when cursor control is not available. */
    public val cursor: CursorControl?

    /** Ask for a [WindowEvent.RedrawRequested]. Coalesced; calling it twice is harmless. */
    public fun requestRedraw()

    /** Ask the platform to close the window, delivering [WindowEvent.CloseRequested]. */
    public fun requestClose()

    override fun close()
}
