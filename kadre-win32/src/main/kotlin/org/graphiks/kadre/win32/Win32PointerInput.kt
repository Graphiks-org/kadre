package org.graphiks.kadre.win32

import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32Point
import org.graphiks.kffi.win32.managed.Win32Pointer
import org.graphiks.kffi.win32.managed.Win32WheelSettings

/** Pointer state and native capture ownership for one HWND, confined to its owner thread. */
internal class Win32PointerInput(
    private val hwnd: Long,
    private val trackLeave: (Long) -> Unit = Win32Pointer::trackLeave,
    private val cancelLeave: (Long) -> Unit = Win32Pointer::cancelLeave,
    private val capture: (Long) -> Unit = Win32Pointer::capture,
    private val releaseCapture: (Long) -> Unit = Win32Pointer::releaseCapture,
    private val screenToClient: (Long, Int, Int) -> Win32Point = Win32Pointer::screenToClient,
    private val wheelSettings: () -> Win32WheelSettings = Win32Pointer::wheelSettings,
) {
    private var pointerInside: Boolean? = null
    private var trackingLeave: Boolean = false
    private var closed: Boolean = false
    private val pressedButtons: MutableSet<MouseButton> = mutableSetOf()

    fun onMouseMove(lParam: Long): List<WindowEvent> {
        if (closed) return emptyList()
        val events = mutableListOf<WindowEvent>()
        if (pointerInside != true) {
            trackLeave(hwnd)
            trackingLeave = true
            pointerInside = true
            events += WindowEvent.PointerEntered(true)
        }
        events += WindowEvent.PointerMoved(win32ClientPosition(lParam))
        return events
    }

    fun onMouseLeave(): List<WindowEvent> {
        if (closed) return emptyList()
        val wasInside = pointerInside == true
        pointerInside = false
        trackingLeave = false
        return if (wasInside) listOf(WindowEvent.PointerEntered(false)) else emptyList()
    }

    fun onButton(message: Int, wParam: Long, lParam: Long): List<WindowEvent> {
        if (closed) return emptyList()
        val button = win32MouseButton(message, wParam) ?: return emptyList()
        val state = win32ButtonState(message) ?: return emptyList()
        if (state == ButtonState.PRESSED) {
            // Capture once for the whole drag, not once per button in a multi-button drag.
            if (pressedButtons.isEmpty()) capture(hwnd)
            pressedButtons += button
        } else if (pressedButtons.remove(button) && pressedButtons.isEmpty()) {
            releaseCapture(hwnd)
        }
        return listOf(
            WindowEvent.PointerButton(button, state, win32ClientPosition(lParam)),
        )
    }

    fun onWheel(
        message: Int,
        wParam: Long,
        lParam: Long,
        pageWidthPx: Int,
        pageHeightPx: Int,
    ): List<WindowEvent> {
        if (closed || (message != WIN32_WM_MOUSEWHEEL && message != WIN32_WM_MOUSEHWHEEL)) {
            return emptyList()
        }
        val screen = win32ScreenPoint(lParam)
        val client = screenToClient(hwnd, screen.x, screen.y)
        val delta = win32ScrollDelta(
            delta = win32WheelDelta(wParam),
            vertical = message == WIN32_WM_MOUSEWHEEL,
            settings = wheelSettings(),
            pageWidthPx = pageWidthPx,
            pageHeightPx = pageHeightPx,
        ) ?: return emptyList()
        return listOf(WindowEvent.Scroll(delta, PhysicalPosition(client.x, client.y)))
    }

    /** A foreign new owner ends this window's drag bookkeeping without releasing that owner. */
    fun onCaptureChanged(newOwner: Long) {
        if (!closed && newOwner != hwnd) pressedButtons.clear()
    }

    /** Focus loss releases native capture but does not invent portable button-up events. */
    fun onFocusLost() {
        if (closed) return
        pressedButtons.clear()
        releaseCapture(hwnd)
    }

    /** Cancels leave tracking and releases only this HWND's capture; safe to call repeatedly. */
    fun close() {
        if (closed) return
        closed = true
        val cancelTracking = trackingLeave
        trackingLeave = false
        pointerInside = null
        pressedButtons.clear()
        try {
            if (cancelTracking) cancelLeave(hwnd)
        } finally {
            releaseCapture(hwnd)
        }
    }
}
