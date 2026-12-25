package org.graphiks.kadre.win32

import kotlin.math.roundToInt
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.win32.managed.Win32WindowProperties

/** Chrome of an owned Win32 window, applied to the live HWND on its owner thread. */
internal class Win32WindowChrome(
    private val window: Win32Window,
    attributes: WindowAttributes,
) : WindowChrome {
    private var minimumSize: LogicalSize? = attributes.minSize
    private var maximumSize: LogicalSize? = null

    override var title: String = attributes.title
        set(value) {
            if (window.isClosed || value == field) return
            window.checkOwnerThread()
            Win32WindowProperties.setTitle(window.hwnd, value)
            field = value
        }

    override var visible: Boolean = attributes.visible
        set(value) {
            if (window.isClosed || value == field) return
            window.checkOwnerThread()
            if (!window.isBorderlessFullscreen) window.setNativeVisible(value)
            field = value
        }

    override var resizable: Boolean = attributes.resizable
        set(value) {
            if (window.isClosed || value == field) return
            window.checkOwnerThread()
            if (!window.isBorderlessFullscreen) {
                window.updateStyle(resizable = value, decorations = decorations)
            }
            field = value
        }

    override var decorations: Boolean = attributes.decorations
        set(value) {
            if (window.isClosed || value == field) return
            window.checkOwnerThread()
            if (!window.isBorderlessFullscreen) {
                window.updateStyle(resizable = resizable, decorations = value)
            }
            field = value
        }

    override var level: WindowLevel = attributes.level
        set(value) {
            if (window.isClosed || value == field) return
            window.checkOwnerThread()
            if (!window.isBorderlessFullscreen) window.applyWindowLevel(value)
            field = value
        }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        window.checkOwnerThread()
        fullscreenActive()?.let { return it }
        if (!position.x.isFinite() || !position.y.isFinite()) {
            return RequestResult.Failure(
                RequestError.Invalid("the Win32 window position must be finite"),
            )
        }
        return request {
            window.setOuterPosition(position.x.roundToInt(), position.y.roundToInt())
        }
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        window.checkOwnerThread()
        fullscreenActive()?.let { return it }
        return request {
            validateLimit(size)
            validatePhysicalRange(size)
            require(size == null || maximumSize == null ||
                size.width <= maximumSize!!.width && size.height <= maximumSize!!.height
            ) { "the Win32 minimum size exceeds the maximum size" }
            minimumSize = size
        }
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        if (window.isClosed) return closedWindow()
        window.checkOwnerThread()
        fullscreenActive()?.let { return it }
        return request {
            validateLimit(size)
            validatePhysicalRange(size)
            require(size == null || minimumSize == null ||
                size.width >= minimumSize!!.width && size.height >= minimumSize!!.height
            ) { "the Win32 maximum size is smaller than the minimum size" }
            maximumSize = size
        }
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> =
        window.setFullscreen(mode)

    /** Apply only chrome intents that changed while the native writes were deferred. */
    internal fun applyDeferredChrome(
        originalResizable: Boolean,
        originalDecorations: Boolean,
        originalLevel: WindowLevel,
        originalVisible: Boolean,
    ) {
        window.checkOwnerThread()
        if (resizable != originalResizable || decorations != originalDecorations) {
            window.updateStyle(resizable = resizable, decorations = decorations)
        }
        if (level != originalLevel) window.applyWindowLevel(level)
        if (visible != originalVisible) window.setNativeVisible(visible)
    }

    /** Reapply logical limits with the latest DPI whenever Windows asks for track sizes. */
    internal fun applyTrackLimits(hwnd: Long, lParam: Long) {
        val scale = window.currentScale
        val minimum = minimumSize?.toPhysical(scale)
        val maximum = maximumSize?.toPhysical(scale)
        Win32WindowProperties.applyTrackLimits(
            hwnd,
            lParam,
            minWidth = minimum?.width?.coerceAtLeast(1),
            minHeight = minimum?.height?.coerceAtLeast(1),
            maxWidth = maximum?.width?.coerceAtLeast(1),
            maxHeight = maximum?.height?.coerceAtLeast(1),
        )
    }

    private fun validateLimit(size: LogicalSize?) {
        require(
            size == null || size.width.isFinite() && size.height.isFinite() &&
                size.width > 0.0 && size.height > 0.0,
        ) { "the Win32 size limit must be finite and positive" }
    }

    private fun validatePhysicalRange(size: LogicalSize?) {
        if (size == null) return
        val scale = window.currentScale
        val scaledWidth = size.width * scale.value
        val scaledHeight = size.height * scale.value
        require(
            scaledWidth.isFinite() && scaledHeight.isFinite() &&
                scaledWidth > 0.0 && scaledHeight > 0.0 &&
                scaledWidth < Int.MAX_VALUE.toDouble() && scaledHeight < Int.MAX_VALUE.toDouble(),
        ) { "the Win32 size limit is outside the native range at the current DPI" }
        val physical = size.toPhysical(scale)
        val style = Win32WindowProperties.read(window.hwnd).style
        try {
            val outer = Win32WindowProperties.outerSize(
                window.hwnd,
                physical.width,
                physical.height,
                style,
            )
            require(outer.width > 0 && outer.height > 0) {
                "the Win32 size limit is outside the native range at the current DPI"
            }
        } catch (failure: IllegalStateException) {
            throw IllegalArgumentException(
                "the Win32 size limit is outside the native range at the current DPI",
                failure,
            )
        }
    }

    private fun request(action: () -> Unit): RequestResult<Unit> = try {
        action()
        RequestResult.Success(Unit)
    } catch (failure: IllegalArgumentException) {
        RequestResult.Failure(
            RequestError.Invalid(failure.message ?: "invalid Win32 chrome request"),
        )
    } catch (failure: IllegalStateException) {
        RequestResult.Failure(
            RequestError.Platform(0L, failure.message ?: "the Win32 chrome request failed"),
        )
    }

    private fun fullscreenActive(): RequestResult.Failure? =
        if (window.isBorderlessFullscreen) {
            RequestResult.Failure(
                RequestError.Invalid(
                    "the Win32 window position and size limits are unavailable during fullscreen",
                ),
            )
        } else {
            null
        }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the Win32 window is closed"))
}
