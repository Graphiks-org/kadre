package org.graphiks.kadre

/**
 * Requirements the consumer's rendering API imposes on the native handle.
 *
 * Ignored by backends that have nothing to configure, which is the common case. Each field names the
 * platform it exists for so that a portable consumer can leave the defaults.
 */
public data class SurfaceRequirements(
    /**
     * macOS, iOS: make the view layer-backed and let the library install a `CAMetalLayer`.
     * AppKit requires `true`: `false` is refused with [RequestError.Unsupported] before any
     * native allocation.
     */
    public val layerBacked: Boolean = true,
    /** X11: use this visual instead of the default one. Required by GLX and by some Vulkan setups. */
    public val x11VisualId: Long? = null,
    /** Wayland: also create a `wl_egl_window` handle, required by EGL/OpenGL ES. */
    public val waylandEglWindow: Boolean = false,
)

/**
 * The native handle a rendering API consumes, tagged with the platform that produced it.
 *
 * Each variant carries exactly what the corresponding GPU API needs to create a surface, and nothing
 * more. `Wayland`, `Xlib` and `Win32` are what Vulkan, wgpu and Dawn expect; `MetalLayer` is what
 * Metal, MoltenVK and Dawn expect. The same handle serves every graphics API on that platform, which
 * is the whole point of this type.
 *
 * Handles are borrowed from the window and must not outlive it. Re-read [SurfaceHost.current] and
 * the geometry after every event: [SurfaceEvent.Resized] can change the drawable geometry without
 * replacing the handle, while [SurfaceEvent.Lost] invalidates it until a new [SurfaceEvent.Created].
 */
public sealed interface NativeSurface {
    /** Wayland: `wl_display*` and `wl_surface*`. */
    public data class Wayland(
        public val display: NativeAddress,
        public val surface: NativeAddress,
    ) : NativeSurface

    /** X11: `Display*` and the window XID. */
    public data class Xlib(
        public val display: NativeAddress,
        public val window: Long,
    ) : NativeSurface

    /** Windows: `HINSTANCE` (may be null) and `HWND`. */
    public data class Win32(
        public val hinstance: NativeAddress,
        public val hwnd: NativeAddress,
    ) : NativeSurface

    /** macOS, iOS: an `id<CAMetalLayer>` already installed in the view hierarchy. */
    public data class MetalLayer(
        public val layer: NativeAddress,
    ) : NativeSurface

    /** Android: `ANativeWindow*`, as returned by `ANativeWindow_fromSurface`. */
    public data class Android(
        public val nativeWindow: NativeAddress,
    ) : NativeSurface

    /** Offscreen surface, for tests and for the headless backend. */
    public data class Headless(
        public val sizePx: PhysicalSize,
    ) : NativeSurface
}

/**
 * A surface the host application already owns, to be adopted rather than created.
 *
 * This is the embedding path: a plugin inside a DAW, a view inside a larger native application, or a
 * test harness that controls its own surface. It uses the same handle vocabulary as [NativeSurface]
 * because the consumer does not care who created it.
 */
public sealed interface ExternalSurface {
    public data class WaylandSurface(
        public val display: NativeAddress,
        public val surface: NativeAddress,
    ) : ExternalSurface

    public data class XlibWindow(
        public val display: NativeAddress,
        public val window: Long,
    ) : ExternalSurface

    public data class Win32Window(
        public val hwnd: NativeAddress,
    ) : ExternalSurface

    public data class AppKitView(
        public val nsView: NativeAddress,
    ) : ExternalSurface
}

/**
 * The surface a window currently exposes, and the units around it.
 *
 * Read [current] on every frame. It is `null` between [SurfaceEvent.Lost] and the next
 * [SurfaceEvent.Created] when the backend reports that the native handle disappeared and was later
 * recreated. A rendering API that owns the GPU device reports its own device loss; a window backend
 * only reports the losses it can observe.
 */
public interface SurfaceHost {
    public val current: NativeSurface?

    /** Drawable size in physical pixels. This is the size a swapchain or layer must match. */
    public val sizePx: PhysicalSize

    /** Layout size in logical units. Equals [sizePx] divided by [scale]. */
    public val sizeLogical: LogicalSize

    /** Current scale factor; changes at runtime on multi-monitor setups. */
    public val scale: ScaleFactor

    /** System-reserved margins. [Insets.ZERO] on platforms that do not report them. */
    public val insets: Insets
}

/**
 * Lifecycle of the native surface behind a window.
 *
 * Delivered as [WindowEvent.Surface]. [Created] reports a newly available handle, [Resized] reports
 * new drawable geometry, and [Lost] invalidates the current handle. A fullscreen transition or a
 * monitor change emits these events only when the native handle actually changes: AppKit, for
 * example, keeps the same `CAMetalLayer`. GPU device loss is reported here only when the backend can
 * observe it.
 */
public sealed interface SurfaceEvent {
    public data class Created(
        public val surface: NativeSurface,
        public val sizePx: PhysicalSize,
        public val scale: ScaleFactor,
    ) : SurfaceEvent

    public data class Resized(
        public val sizePx: PhysicalSize,
        public val scale: ScaleFactor,
    ) : SurfaceEvent

    /**
     * The surface is gone. Release anything built from the previous handle.
     * On AppKit, [SurfaceHost.current] reads `null` from this callback on, and the loss is
     * terminal for that window: no input, redraw or close event follows it, and closing again is
     * a no-op.
     */
    public data object Lost : SurfaceEvent
}
