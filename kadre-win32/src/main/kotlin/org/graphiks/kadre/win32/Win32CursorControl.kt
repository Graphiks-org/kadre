package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.generated.GetCapture
import org.graphiks.kffi.win32.generated.GetCursorPos
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.WindowFromPoint
import org.graphiks.kffi.win32.managed.Win32OwnedImage
import org.graphiks.kffi.win32.managed.Win32WindowOperations

/**
 * Per-HWND cursor state applied to the thread cursor only for this window's client area.
 *
 * Shared system icons are never destroyed. Visibility uses an owned transparent cursor instead of
 * ShowCursor's thread-global counter, so hiding one window does not change another window's state.
 */
internal class Win32CursorControl(
    private val hwnd: Long,
    private val ownerThread: Thread,
    private val isWindowClosed: () -> Boolean,
) : CursorControl, AutoCloseable {
    private var currentIcon: CursorIcon = CursorIcon.DEFAULT
    private var visible: Boolean = true
    private var invisibleCursor: Win32OwnedImage? = null
    private var closed: Boolean = false
    private var released: Boolean = false

    override fun setIcon(icon: CursorIcon): RequestResult<Unit> {
        if (isWindowClosed() || closed) return closedWindow()
        checkOwnerThread()
        if (win32CursorResource(icon) == null) {
            return RequestResult.Failure(
                RequestError.Unsupported("Win32 cursor $icon must be expressed with setVisible"),
            )
        }
        if (icon == currentIcon) return RequestResult.Success(Unit)
        return request {
            val previous = currentIcon
            currentIcon = icon
            try {
                if (cursorIsOverWindow()) applyCursor()
            } catch (failure: Throwable) {
                currentIcon = previous
                throw failure
            }
        }
    }

    override fun setVisible(visible: Boolean): RequestResult<Unit> {
        if (isWindowClosed() || closed) return closedWindow()
        checkOwnerThread()
        if (visible == this.visible) return RequestResult.Success(Unit)
        return request {
            if (!visible) invisibleHandle()
            val previous = this.visible
            this.visible = visible
            try {
                if (cursorIsOverWindow()) applyCursor()
            } catch (failure: Throwable) {
                this.visible = previous
                throw failure
            }
        }
    }

    override fun setPosition(position: PhysicalPosition): RequestResult<Unit> {
        if (isWindowClosed() || closed) return closedWindow()
        return RequestResult.Failure(
            RequestError.Unsupported("cursor positioning is not implemented by this backend yet"),
        )
    }

    /** Applies this window's state when User32 asks for its client cursor. */
    internal fun onSetCursor(): Boolean {
        if (closed || isWindowClosed()) return false
        checkOwnerThread()
        applyCursor()
        return true
    }

    /** Rejects new requests before the native window is torn down. */
    internal fun markClosed() {
        closed = true
    }

    /** Releases the transparent cursor after its HWND has been destroyed. */
    override fun close() {
        if (released) return
        released = true
        closed = true
        val invisible = invisibleCursor
        invisibleCursor = null
        invisible?.close()
    }

    private fun applyCursor() {
        val handle = if (visible) {
            val resource = checkNotNull(win32CursorResource(currentIcon))
            Win32WindowOperations.systemCursor(resource)
        } else {
            invisibleHandle()
        }
        Win32WindowOperations.setCursor(handle)
        check(Win32WindowOperations.currentCursor() == handle) {
            "SetCursor readback differs for HWND $hwnd"
        }
    }

    private fun invisibleHandle(): Long {
        val current = invisibleCursor
        if (current != null) return current.handle
        val created = Win32OwnedImage.cursor(
            width = 1,
            height = 1,
            rgba = ByteArray(4),
            hotspotX = 0,
            hotspotY = 0,
        )
        invisibleCursor = created
        return created.handle
    }

    private fun cursorIsOverWindow(): Boolean {
        if (GetCapture().address() == hwnd) return true
        return Arena.ofConfined().use { arena ->
            val point = arena.allocate(8, 4)
            check(GetCursorPos(point) != 0) { "GetCursorPos failed: ${GetLastError()}" }
            WindowFromPoint(point).address() == hwnd
        }
    }

    private fun checkOwnerThread() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 cursor requests are confined to their window's owner thread"
        }
    }

    private fun request(action: () -> Unit): RequestResult<Unit> = try {
        action()
        RequestResult.Success(Unit)
    } catch (failure: IllegalArgumentException) {
        RequestResult.Failure(
            RequestError.Invalid(failure.message ?: "invalid Win32 cursor request"),
        )
    } catch (failure: IllegalStateException) {
        RequestResult.Failure(
            RequestError.Platform(0L, failure.message ?: "the Win32 cursor request failed"),
        )
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the Win32 window is closed"))
}
