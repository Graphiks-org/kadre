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
    /**
     * Fullscreen mode to enter at creation. An AppKit [FullscreenMode.Exclusive] request requires a
     * visible window, is honoured on macOS 26 and later only, and fails creation rather than
     * returning a windowed window as a silent downgrade when entry does not succeed.
     */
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
     *
     * None of the AppKit, Win32 and Wayland backends silently ignores a non-empty value: Wayland
     * applies it as the toplevel `app_id`, and Win32 and AppKit refuse it with
     * [RequestError.Unsupported] before any native resource is created. The empty default is
     * accepted everywhere. The deterministic headless backend accepts every attribute and is
     * outside this decision.
     */
    public val appId: String = "",
    /**
     * Whether showing the window also activates (focuses) it.
     *
     * This is a creation-time policy, not a runtime API: showing or hiding a window at runtime
     * goes through [WindowChrome.visible], and no setter exists for this attribute. The default
     * `true` is accepted everywhere and preserves current behavior. AppKit honors an explicit
     * `false` by showing the window without making it key — at creation when `visible = true`,
     * and on later [WindowChrome.visible] shows; a later native click may still focus an
     * interactive window. Win32 and Wayland have no such policy: they refuse an explicit `false`
     * with [RequestError.Unsupported] before any native resource is created, so their
     * [WindowChrome.visible] setter keeps its default activation behavior instead of silently
     * ignoring the request. The deterministic headless backend accepts every attribute and is
     * outside this decision.
     */
    public val activateOnShow: Boolean = true,
)

/**
 * Window and display behaviour, available on platforms that have real windows.
 *
 * `null` on [Window.chrome] means the platform has no chrome to control, not that it is
 * unimplemented: the web canvas and the mobile views are hosted by the application, so there is no
 * window to title, decorate or move.
 *
 * While an AppKit exclusive-fullscreen session is active or recovering, [resizable],
 * [decorations], [level] and [visible] record intent but defer the native write, and their getters
 * report that intent; the latest values are applied once the window is restored. [setPosition],
 * [setMinSize] and [setMaxSize] report [RequestError.Invalid] in that state. The transition keeps
 * the same `CAMetalLayer` and native surface address, so no synthetic surface `Created`/`Lost` is
 * emitted for a mode change.
 *
 * On AppKit, every member must be called on the process main thread. Functions with a [RequestResult]
 * channel report [RequestError.Invalid] before any native work; property getters and setters throw
 * [IllegalStateException]. Closed-window no-op and last-state behavior is unchanged.
 */
public interface WindowChrome {
    public var title: String

    /**
     * Show or hide the window. Hiding must not destroy the surface.
     *
     * On AppKit, whether showing also makes the window key is governed by the creation-time
     * [WindowAttributes.activateOnShow]. Win32 and Wayland refuse an explicit
     * `activateOnShow = false` at creation ([RequestError.Unsupported]), so this setter keeps
     * its default activation behavior there.
     */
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
     * elsewhere (reported as [RequestError.Unsupported], never silently downgraded). On AppKit that
     * capability requires macOS 26 or later.
     *
     * On AppKit every request, whatever the mode including `null`, must run on the process main
     * thread: an off-main-thread call reports [RequestError.Invalid] before any native work.
     *
     * Exclusive fullscreen requires a visible window and accepts fixed-size windows, because it
     * does not use the system fullscreen animation; the visible + resizable guards that
     * [FullscreenMode.Borderless] keeps are unchanged. A direct switch between [Borderless] and
     * [Exclusive] is refused with [RequestError.Invalid]: call `setFullscreen(null)` first and wait
     * for the exit, so an in-flight borderless animation is never composed with an exclusive
     * capture.
     *
     * When an exclusive entry or exit only partly succeeds, the window keeps every lease that still
     * needs restoration and reports [RequestError.Platform]; the next fullscreen request retries
     * that cleanup before any new work, and no new presentation starts until it succeeds. Requesting
     * the mode that is already active is a no-op only after a readback certifies it.
     *
     * Automatic reconciliation after an external display is unplugged or reconfigured is out of
     * scope: the next explicit request reads the native state back and reports
     * [RequestError.Platform] on divergence instead of returning a false no-op success.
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

    /**
     * Ask for a [WindowEvent.RedrawRequested]. Coalesced; calling it twice is harmless. The request
     * asks for a callback, not presentation: vsync, drawable acquisition and presenting the frame
     * remain renderer-owned.
     *
     * On AppKit, an open window requires the process main thread. An off-thread call throws
     * [IllegalStateException]; a closed-window call is a no-op and takes precedence over that check.
     *
     * A secondary thread must call [EventLoop.wakeUp], then issue the request on the loop thread from
     * [Application.onAboutToWait] or [Application.onWindowEvent].
     */
    public fun requestRedraw()

    /**
     * Ask the platform to close the window, delivering [WindowEvent.CloseRequested].
     *
     * On AppKit, an open window requires the process main thread. An off-thread call throws
     * [IllegalStateException]; a closed-window call is a no-op and takes precedence over that check.
     *
     * A secondary thread must call [EventLoop.wakeUp], then issue the request on the loop thread from
     * [Application.onAboutToWait] or [Application.onWindowEvent].
     */
    public fun requestClose()

    /**
     * Close the window and release its native resources. Idempotent: later calls do nothing.
     *
     * Unlike the chrome requests, close has no [RequestResult] channel: on AppKit it must run on
     * the process main thread, and an off-main-thread call throws instead of reporting an error.
     *
     * On Wayland, this method may be called from any thread. Logical close and
     * [SurfaceHost.current] invalidation are immediate; native destruction is asynchronous
     * and runs on the event-loop thread on a later turn or during loop teardown. Do not use
     * a previously borrowed native handle after logical close. Other Wayland native window
     * operations remain event-loop-thread-only. Other backends retain their documented
     * threading contracts.
     */
    override fun close()
}
