package org.graphiks.kadre.win32

import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.win32.managed.Win32WindowProperties

/**
 * Chrome of an owned Win32 window.
 *
 * Title and visibility operate on the HWND. Style and stacking intents are retained but not
 * applied, and the toolkit does not advertise the corresponding optional capabilities. Request
 * methods report [org.graphiks.kadre.RequestError.Invalid] after closure and
 * [org.graphiks.kadre.RequestError.Unsupported] while the window is open.
 */
internal class Win32WindowChrome(
    private val window: Win32Window,
    attributes: WindowAttributes,
) : WindowChrome {
    override var title: String = attributes.title
        set(value) {
            if (window.isClosed) return
            window.checkOwnerThread()
            Win32WindowProperties.setTitle(window.hwnd, value)
            field = value
        }

    override var visible: Boolean = attributes.visible
        set(value) {
            if (window.isClosed) return
            window.setNativeVisible(value)
            field = value
        }

    override var resizable: Boolean = attributes.resizable
        set(value) {
            if (window.isClosed) return
            window.checkOwnerThread()
            field = value
        }

    override var decorations: Boolean = attributes.decorations
        set(value) {
            if (window.isClosed) return
            window.checkOwnerThread()
            field = value
        }

    override var level: WindowLevel = attributes.level
        set(value) {
            if (window.isClosed) return
            window.checkOwnerThread()
            field = value
        }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> =
        window.unsupported("Win32 window positioning is not implemented for $position")

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> =
        window.unsupported("Win32 minimum window size is not implemented for $size")

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> =
        window.unsupported("Win32 maximum window size is not implemented for $size")

    override fun setFullscreen(mode: org.graphiks.kadre.FullscreenMode?): RequestResult<Unit> =
        window.unsupported("Win32 fullscreen is not implemented for $mode")
}
