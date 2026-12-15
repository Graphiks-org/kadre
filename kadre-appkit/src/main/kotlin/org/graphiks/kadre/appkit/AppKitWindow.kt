@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.math.roundToInt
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
    private val surfaceHost: AppKitSurfaceHost,
    override val chrome: WindowChrome,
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

        val bounds = contentView.bounds()
        val scale = ScaleFactor(native.backingScaleFactor())
        val sizePx = PhysicalSize(
            (bounds.size.width * scale.value).roundToInt(),
            (bounds.size.height * scale.value).roundToInt(),
        )
        if (sizePx == surfaceHost.sizePx && scale == surfaceHost.scale) return emptyList()

        surfaceHost.update(sizePx, scale)
        return listOf(
            WindowEvent.Resized(sizePx.toLogical(scale), scale),
            WindowEvent.Surface(SurfaceEvent.Resized(sizePx, scale)),
        )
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
        ObjCRuntime.autoreleasePool {
            native.orderOut(MemorySegment.NULL)
            native.close()
            // Balances the retain taken by `alloc` at creation, since `releasedWhenClosed` is off.
            // kffi-objc exposes no public release for an owned object: `ObjCManagedRuntime.release`
            // is internal and `retainStrong()` only manages an extra retain of its own.
            ObjCRuntime.msgSend(null, native.ptr, ObjCRuntime.sel("release"))
        }
    }

    internal companion object {
        private const val TITLED: Long = 1L
        private const val CLOSABLE: Long = 2L
        private const val MINIATURIZABLE: Long = 4L
        private const val RESIZABLE: Long = 8L
        private const val FULLSCREEN: Long = 16_384L

        fun create(id: WindowId, attributes: WindowAttributes): RequestResult<AppKitWindow> =
            ObjCRuntime.autoreleasePool {
                val allocated = ObjCRuntime.msgSend(
                    ValueLayout.ADDRESS,
                    ObjCRuntime.getClass("NSWindow"),
                    ObjCRuntime.sel("alloc"),
                ) as MemorySegment
                if (allocated == MemorySegment.NULL) {
                    return RequestResult.Failure(RequestError.Platform(0L, "NSWindow alloc returned nil"))
                }

                val initialized = NSWindow(allocated).initWithContentRect_styleMask_backing_defer(
                    CGRect(CGPoint(0.0, 0.0), CGSize(attributes.size.width, attributes.size.height)),
                    styleMaskFor(attributes),
                    NSBackingStoreType.NSBackingStoreBuffered,
                    false,
                )
                if (initialized == MemorySegment.NULL) {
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
                val scale = ScaleFactor(native.backingScaleFactor())
                val layer = AppKitLayers.install(contentView, scale.value)

                if (attributes.visible) {
                    native.makeKeyAndOrderFront(MemorySegment.NULL)
                    native.orderFrontRegardless()
                }
                when (attributes.fullscreen) {
                    FullscreenMode.Borderless -> native.toggleFullScreen(MemorySegment.NULL)
                    else -> Unit
                }

                val chrome = AppKitChrome(native)
                chrome.level = attributes.level
                val surface = AppKitSurfaceHost(
                    layer = NativeAddress(layer.address()),
                    sizePx = attributes.size.toPhysical(scale),
                    scale = scale,
                )
                RequestResult.Success(AppKitWindow(id, native, contentView, surface, chrome))
            }

        private fun styleMaskFor(attributes: WindowAttributes): NSWindowStyleMask {
            if (!attributes.decorations) return NSWindowStyleMask.NSWindowStyleMaskBorderless
            var raw = TITLED or CLOSABLE or MINIATURIZABLE
            if (attributes.resizable) raw = raw or RESIZABLE
            return NSWindowStyleMask(raw)
        }
    }
}

/**
 * The surface a window currently exposes.
 *
 * [current] never becomes `null` on macOS: an `NSWindow` keeps its content view and its layer for
 * the lifetime of the window, so the handle stays valid until [Window.close].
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
}

internal class AppKitChrome(private val native: NSWindow) : WindowChrome {
    private var titleText: String = ""

    override var title: String
        get() = titleText
        set(value) {
            titleText = value
            native.setTitle(value)
        }

    override var visible: Boolean
        get() = native.isVisible()
        set(value) {
            if (value) {
                native.makeKeyAndOrderFront(MemorySegment.NULL)
                native.orderFrontRegardless()
            } else {
                native.orderOut(MemorySegment.NULL)
            }
        }

    override var resizable: Boolean
        get() = native.styleMask().rawValue and RESIZABLE != 0L
        set(value) = setStyleBit(RESIZABLE, value)

    override var decorations: Boolean
        get() = native.styleMask().rawValue and TITLED != 0L
        set(value) = setStyleBit(TITLED, value)

    override var level: WindowLevel
        get() = when (native.level()) {
            ALWAYS_ON_TOP_LEVEL -> WindowLevel.ALWAYS_ON_TOP
            ALWAYS_ON_BOTTOM_LEVEL -> WindowLevel.ALWAYS_ON_BOTTOM
            else -> WindowLevel.NORMAL
        }
        set(value) {
            native.setLevel(nativeLevelOf(value))
        }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        // AppKit places windows in a bottom-left origin space; the contract speaks top-left.
        native.setFrameTopLeftPoint(NSPoint(position.x, primaryScreenHeight() - position.y))
        return RequestResult.Success(Unit)
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        native.setContentMinSize(NSSize(size?.width ?: 0.0, size?.height ?: 0.0))
        return RequestResult.Success(Unit)
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        // AppKit has no "unset": the documented way to remove a maximum is to set an effectively
        // unreachable one.
        native.setContentMaxSize(NSSize(size?.width ?: UNBOUNDED, size?.height ?: UNBOUNDED))
        return RequestResult.Success(Unit)
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> = when (mode) {
        is FullscreenMode.Exclusive -> RequestResult.Failure(
            RequestError.Unsupported("AppKit has no exclusive fullscreen; only borderless is available"),
        )

        else -> {
            val isFullscreen = native.styleMask().rawValue and FULLSCREEN != 0L
            val wantsFullscreen = mode != null
            if (wantsFullscreen != isFullscreen) native.toggleFullScreen(MemorySegment.NULL)
            RequestResult.Success(Unit)
        }
    }

    private fun setStyleBit(bit: Long, enabled: Boolean) {
        val current = native.styleMask().rawValue
        val updated = if (enabled) current or bit else current and bit.inv()
        native.setStyleMask(NSWindowStyleMask(updated))
    }

    private fun primaryScreenHeight(): Double {
        val screens = NSArray(NSScreen.screens())
        if (screens.count() == 0L) return 0.0
        return NSScreen(screens.objectAtIndex(0L)).frame().size.height
    }

    private fun nativeLevelOf(level: WindowLevel): Long = when (level) {
        WindowLevel.NORMAL -> NORMAL_LEVEL
        WindowLevel.ALWAYS_ON_TOP -> ALWAYS_ON_TOP_LEVEL
        WindowLevel.ALWAYS_ON_BOTTOM -> ALWAYS_ON_BOTTOM_LEVEL
    }

    private companion object {
        const val TITLED: Long = 1L
        const val RESIZABLE: Long = 8L
        const val FULLSCREEN: Long = 16_384L
        const val UNBOUNDED: Double = 100_000.0

        /** `NSNormalWindowLevel`, `NSFloatingWindowLevel` and one below normal for stacking behind. */
        const val NORMAL_LEVEL: Long = 0L
        const val ALWAYS_ON_TOP_LEVEL: Long = 3L
        const val ALWAYS_ON_BOTTOM_LEVEL: Long = -1L
    }
}
