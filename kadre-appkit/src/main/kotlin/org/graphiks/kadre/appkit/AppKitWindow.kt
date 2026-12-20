@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGRect
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSBackingStoreType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.kCGFloatingWindowLevel
import org.graphiks.kffi.objc.kCGNormalWindowLevel
import org.graphiks.kffi.objc.managed.allocate
import org.graphiks.kffi.objc.managed.release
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

/** An owned `NSWindow` and the `CAMetalLayer` its content view hosts. */
internal class AppKitWindow(
    override val id: WindowId,
    private val native: NSWindow,
    private val contentView: NSView,
    private val layer: MemorySegment,
    private val surfaceHost: AppKitSurfaceHost,
    override val chrome: AppKitChrome,
) : Window {
    override val surface: SurfaceHost get() = surfaceHost

    // This version implements neither, and a null property is the contract's way of saying so.
    override val pointerLock: PointerLock? = null
    override val cursor: CursorControl? = null

    private var redrawRequested: Boolean = false
    private var closeRequested: Boolean = false

    var isClosed: Boolean = false
        private set

    fun createdEvent(): WindowEvent = WindowEvent.Surface(
        SurfaceEvent.Created(
            surface = requireNotNull(surfaceHost.current) { "a created window always has a layer" },
            sizePx = surfaceHost.sizePx,
            scale = surfaceHost.scale,
        ),
    )

    /**
     * Reads the native geometry and returns the events it implies.
     *
     * AppKit has no resize callback without a delegate subclass, so the window is sampled on every
     * turn of the loop. That is also the correct model for a game: the drawable size is whatever the
     * content view says it is at frame start, not what a notification claimed earlier.
     */
    fun pollEvents(): List<WindowEvent> {
        if (isClosed) return emptyList()

        // The mask is the only place a transition driven by the system UI shows up, and it is read on
        // every turn anyway: reconciling here is what keeps a later request truthful.
        chrome.observeFullscreen(native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen))

        val bounds = contentView.bounds()
        // A window that is between screens reports 0 while AppKit reconfigures it; the contract
        // requires a strictly positive factor, and 1 is the honest reading of "unknown".
        val scale = ScaleFactor(native.backingScaleFactor().coerceAtLeast(1.0))
        val sizePx = PhysicalSize(
            (bounds.size.width * scale.value).roundToInt(),
            (bounds.size.height * scale.value).roundToInt(),
        )
        val events = windowGeometryEvents(surfaceHost.sizePx, surfaceHost.scale, sizePx, scale)
        if (events.isEmpty()) return emptyList()

        // `drawableSize` is `bounds x contentsScale`, so a layer that keeps the scale of the screen
        // it was created on hands back drawables of the wrong size after a move between displays.
        if (scale != surfaceHost.scale) CAMetalLayer(layer).setContentsScale(scale.value)
        surfaceHost.update(sizePx, scale)
        return events
    }

    override fun requestRedraw() {
        if (!isClosed) redrawRequested = true
    }

    override fun requestClose() {
        if (!isClosed) closeRequested = true
    }

    fun consumeRedrawRequest(): Boolean {
        val pending = redrawRequested
        redrawRequested = false
        return pending
    }

    fun consumeCloseRequest(): Boolean {
        val pending = closeRequested
        closeRequested = false
        return pending
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        redrawRequested = false
        closeRequested = false
        chrome.markClosed()
        surfaceHost.invalidate()
        autoreleasePool {
            native.orderOut(MemorySegment.NULL)
            native.close()
            // Balances the retain taken by `allocate` at creation, since `releasedWhenClosed` is off.
            ObjCRuntime.release(native.ptr)
        }
    }

    internal companion object {
        fun create(id: WindowId, attributes: WindowAttributes): RequestResult<AppKitWindow> =
            autoreleasePool {
                // The two fullscreen intents AppKit cannot honour are refused before a window exists,
                // with the answers `chrome.setFullscreen` gives: opening a windowed window while the
                // caller believes it is fullscreen is the silent downgrade the contract forbids.
                if (attributes.fullscreen is FullscreenMode.Exclusive) {
                    return RequestResult.Failure(RequestError.Unsupported(EXCLUSIVE_FULLSCREEN))
                }
                if (attributes.fullscreen != null && !attributes.resizable) {
                    return RequestResult.Failure(RequestError.Invalid(NOT_RESIZABLE_FULLSCREEN))
                }

                val allocated = ObjCRuntime.allocate("NSWindow")

                val initialized = NSWindow(allocated).initWithContentRect_styleMask_backing_defer(
                    CGRect(CGPoint(0.0, 0.0), CGSize(attributes.size.width, attributes.size.height)),
                    styleMaskFor(attributes.decorations, attributes.resizable),
                    NSBackingStoreType.NSBackingStoreBuffered,
                    false,
                )
                if (initialized == MemorySegment.NULL) {
                    // `-init` consumes the allocation on failure; giving the `+1` back would be a
                    // second release of the same object.
                    return RequestResult.Failure(
                        RequestError.Platform(0L, "NSWindow initWithContentRect returned nil"),
                    )
                }

                val native = NSWindow(initialized)
                // `alloc` gave this window one retain that the caller owns. AppKit would otherwise
                // spend it inside `-[NSWindow close]`, which makes the release depend on a flag
                // rather than on this code; take it explicitly in `close()` instead.
                native.setReleasedWhenClosed(false)
                native.setTitle(attributes.title)
                attributes.minSize?.let { native.setContentMinSize(NSSize(it.width, it.height)) }

                val contentView = NSView(native.contentView())
                val scale = ScaleFactor(native.backingScaleFactor().coerceAtLeast(1.0))
                // Everything past this point allocates a layer or touches the window server, and
                // both can fail. Without a guard the `+1` of `alloc` would leak and the window would
                // stay registered with AppKit while the caller is told the creation threw.
                val layer = try {
                    AppKitLayers.install(contentView, scale.value)
                } catch (error: Throwable) {
                    autoreleasePool { native.close() }
                    ObjCRuntime.release(allocated)
                    return RequestResult.Failure(
                        RequestError.Platform(0L, error.message ?: "window creation failed"),
                    )
                }

                if (attributes.visible) {
                    native.makeKeyAndOrderFront(MemorySegment.NULL)
                    native.orderFrontRegardless()
                }
                when (attributes.fullscreen) {
                    FullscreenMode.Borderless -> native.toggleFullScreen(MemorySegment.NULL)
                    else -> Unit
                }

                val chrome = AppKitChrome(
                    native = native,
                    initialTitle = attributes.title,
                    initialDecorations = attributes.decorations,
                    initialResizable = attributes.resizable,
                    initialVisible = attributes.visible,
                    initialFullscreen = attributes.fullscreen is FullscreenMode.Borderless,
                )
                chrome.level = attributes.level
                val surface = AppKitSurfaceHost(
                    layer = NativeAddress(layer.address()),
                    sizePx = attributes.size.toPhysical(scale),
                    scale = scale,
                )
                RequestResult.Success(AppKitWindow(id, native, contentView, layer, surface, chrome))
            }
    }
}

/**
 * The AppKit style mask a pair of chrome intents asks for.
 *
 * `NSWindowStyleMaskBorderless` is `0`, so treating it as "no decorations, therefore no mask" loses
 * the resizable bit on every borderless window. AppKit keeps the two bits independent and a
 * borderless resizable window is a legal style; what the conformance driver checks is the resulting
 * mask read back from the window, not a user drag.
 *
 * The mask is computed from the two intents as a whole because it is a lossy encoding of them:
 * turning decorations on adds the title bar and its buttons, it does not restore a resizable bit that
 * was never there.
 */
internal fun styleMaskFor(decorations: Boolean, resizable: Boolean): NSWindowStyleMask {
    var mask = NSWindowStyleMask.NSWindowStyleMaskBorderless.rawValue
    if (decorations) {
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskTitled.rawValue
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskClosable.rawValue
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskMiniaturizable.rawValue
    }
    if (resizable) mask = mask or NSWindowStyleMask.NSWindowStyleMaskResizable.rawValue
    return NSWindowStyleMask(mask)
}

/**
 * The events a geometry change implies.
 *
 * The contract splits a move between displays in two: [WindowEvent.Resized] is about the logical
 * size, [WindowEvent.ScaleFactorChanged] about the ratio, and the two do not vary together. A move
 * from a 2x screen to a 1x one halves the drawable size while the layout size stays put; a resize by
 * the user changes both at a constant factor. [WindowEvent.Surface] tracks the drawable size, which
 * is what a swapchain reads.
 */
internal fun windowGeometryEvents(
    previousSizePx: PhysicalSize,
    previousScale: ScaleFactor,
    sizePx: PhysicalSize,
    scale: ScaleFactor,
): List<WindowEvent> {
    if (sizePx == previousSizePx && scale == previousScale) return emptyList()

    val events = ArrayList<WindowEvent>(3)
    if (scale != previousScale) {
        events += WindowEvent.ScaleFactorChanged(scale, sizePx)
    }
    val sizeLogical = sizePx.toLogical(scale)
    if (sizeLogical != previousSizePx.toLogical(previousScale)) {
        events += WindowEvent.Resized(sizeLogical, scale)
    }
    if (sizePx != previousSizePx) {
        events += WindowEvent.Surface(SurfaceEvent.Resized(sizePx, scale))
    }
    return events
}

private const val EXCLUSIVE_FULLSCREEN: String =
    "AppKit has no exclusive fullscreen; only borderless is available"

private const val NOT_RESIZABLE_FULLSCREEN: String =
    "AppKit enters fullscreen only from a resizable window"

/**
 * The surface a window currently exposes.
 *
 * [current] stays non-`null` for the whole life of the window and drops to `null` when it is closed:
 * the content view keeps the layer alive until then, and the release in [AppKitWindow.close] frees
 * it. Handing back a pointer to freed memory would be worse than handing back nothing.
 */
internal class AppKitSurfaceHost(
    layer: NativeAddress,
    sizePx: PhysicalSize,
    scale: ScaleFactor,
) : SurfaceHost {
    override var current: NativeSurface? = NativeSurface.MetalLayer(layer)
        private set

    override var sizePx: PhysicalSize = sizePx
        private set

    override var scale: ScaleFactor = scale
        private set

    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)

    override val insets: Insets get() = Insets.ZERO

    fun update(newSizePx: PhysicalSize, newScale: ScaleFactor) {
        sizePx = newSizePx
        scale = newScale
    }

    /** Called by [AppKitWindow.close] once the layer it points at is about to be released. */
    fun invalidate() {
        current = null
    }
}

/**
 * The chrome of one window.
 *
 * The two style intents are kept here rather than read back from `-styleMask`, because a mask is a
 * lossy encoding of them: `decorations = false` and `resizable = false` both read as "bit clear",
 * and a consumer that turns decorations off would silently turn resizing off with them.
 *
 * [AppKitWindow.close] releases the `NSWindow`, so every member asks [closed] before sending it a
 * message. The members that return a [RequestResult] report [RequestError.Invalid], as the contract
 * asks; the `var`s have nowhere to report, so they do nothing and keep answering from the last state
 * the window had.
 */
internal class AppKitChrome(
    private val native: NSWindow,
    initialTitle: String,
    initialDecorations: Boolean,
    initialResizable: Boolean,
    initialVisible: Boolean,
    initialFullscreen: Boolean,
) : WindowChrome {
    private var titleText: String = initialTitle
    private var decorated: Boolean = initialDecorations
    private var resizeable: Boolean = initialResizable
    private var visibleNow: Boolean = initialVisible
    private val fullscreen: FullscreenIntent = FullscreenIntent(initialFullscreen)
    private var levelNow: WindowLevel = WindowLevel.NORMAL
    private var closed: Boolean = false

    /** Called by [AppKitWindow.close] before the `NSWindow` is released. */
    fun markClosed() {
        closed = true
    }

    /**
     * Called on every turn of the loop by [AppKitWindow.pollEvents], which reads the style mask
     * anyway: this is where a transition driven by the system UI reaches the tracked intent.
     */
    fun observeFullscreen(reportedFullscreen: Boolean) {
        fullscreen.observe(reportedFullscreen)
    }

    /** The fullscreen state this backend reports, read by the conformance driver. */
    val fullscreenRequested: Boolean get() = fullscreen.isRequested

    override var title: String
        get() = titleText
        set(value) {
            // `NSWindow.setTitle(String)` allocates an NSString in the global arena, so a consumer
            // that rewrites its title every frame would grow the process. Skipping the no-op write
            // also keeps the native and the Kotlin side in step.
            if (closed || value == titleText) return
            titleText = value
            native.setTitle(value)
        }

    override var visible: Boolean
        get() = if (closed) visibleNow else native.isVisible()
        set(value) {
            if (closed) return
            visibleNow = value
            if (value) {
                native.makeKeyAndOrderFront(MemorySegment.NULL)
                native.orderFrontRegardless()
            } else {
                native.orderOut(MemorySegment.NULL)
            }
        }

    override var resizable: Boolean
        get() = resizeable
        set(value) {
            if (closed || value == resizeable) return
            resizeable = value
            applyStyleMask()
        }

    override var decorations: Boolean
        get() = decorated
        set(value) {
            if (closed || value == decorated) return
            decorated = value
            applyStyleMask()
        }

    override var level: WindowLevel
        get() = if (closed) levelNow else nativeLevel()
        set(value) {
            if (closed) return
            levelNow = value
            native.setLevel(nativeLevelOf(value))
        }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        if (closed) return closedWindow()
        // AppKit places windows in a bottom-left origin space; the contract speaks top-left.
        native.setFrameTopLeftPoint(NSPoint(position.x, primaryScreenHeight() - position.y))
        return RequestResult.Success(Unit)
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        if (closed) return closedWindow()
        native.setContentMinSize(NSSize(size?.width ?: 0.0, size?.height ?: 0.0))
        return RequestResult.Success(Unit)
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        if (closed) return closedWindow()
        // AppKit has no "unset": the documented way to remove a maximum is to set an effectively
        // unreachable one.
        native.setContentMaxSize(NSSize(size?.width ?: UNBOUNDED, size?.height ?: UNBOUNDED))
        return RequestResult.Success(Unit)
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> = when {
        closed -> closedWindow()
        mode is FullscreenMode.Exclusive -> RequestResult.Failure(RequestError.Unsupported(EXCLUSIVE_FULLSCREEN))
        mode != null && !resizeable -> RequestResult.Failure(RequestError.Invalid(NOT_RESIZABLE_FULLSCREEN))
        // `toggleFullScreen:` animates and only adds `NSWindowStyleMaskFullScreen` when the
        // animation ends, so reading the mask back would make a second call made in the same frame
        // see "not fullscreen" and toggle again. The intent is tracked instead, and asking for the
        // state already requested is a no-op that keeps its word.
        !fullscreen.request(mode != null) -> RequestResult.Success(Unit)
        else -> {
            native.toggleFullScreen(MemorySegment.NULL)
            RequestResult.Success(Unit)
        }
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))

    private fun nativeLevel(): WindowLevel = when (native.level()) {
        FLOATING_LEVEL -> WindowLevel.ALWAYS_ON_TOP
        BELOW_NORMAL_LEVEL -> WindowLevel.ALWAYS_ON_BOTTOM
        else -> WindowLevel.NORMAL
    }

    private fun applyStyleMask() {
        native.setStyleMask(styleMaskFor(decorated, resizeable))
    }

    private fun primaryScreenHeight(): Double = autoreleasePool {
        val screens = NSArray(NSScreen.screens())
        if (screens.count() == 0L) 0.0 else NSScreen(screens.objectAtIndex(0L)).frame().size.height
    }

    private fun nativeLevelOf(level: WindowLevel): Long = when (level) {
        WindowLevel.NORMAL -> NORMAL_LEVEL
        WindowLevel.ALWAYS_ON_TOP -> FLOATING_LEVEL
        WindowLevel.ALWAYS_ON_BOTTOM -> BELOW_NORMAL_LEVEL
    }

    private companion object {
        const val UNBOUNDED: Double = 100_000.0

        // AppKit names its levels after these two: `NSNormalWindowLevel` and `NSFloatingWindowLevel`
        // are `static const` copies of the Core Graphics macros, so the macros are the definition.
        val NORMAL_LEVEL: Long = kCGNormalWindowLevel().toLong()
        val FLOATING_LEVEL: Long = kCGFloatingWindowLevel().toLong()

        /** AppKit has no named level below normal; stacking behind is one below it. */
        val BELOW_NORMAL_LEVEL: Long = NORMAL_LEVEL - 1
    }
}
