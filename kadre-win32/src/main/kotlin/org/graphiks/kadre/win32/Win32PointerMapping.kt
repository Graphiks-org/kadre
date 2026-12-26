package org.graphiks.kadre.win32

import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kffi.win32.managed.Win32Point
import org.graphiks.kffi.win32.managed.Win32WheelSettings

internal const val WIN32_WM_CAPTURECHANGED: Int = 0x001C
internal const val WIN32_WM_MOUSEMOVE: Int = 0x0200
internal const val WIN32_WM_LBUTTONDOWN: Int = 0x0201
internal const val WIN32_WM_LBUTTONUP: Int = 0x0202
internal const val WIN32_WM_RBUTTONDOWN: Int = 0x0204
internal const val WIN32_WM_RBUTTONUP: Int = 0x0205
internal const val WIN32_WM_MBUTTONDOWN: Int = 0x0207
internal const val WIN32_WM_MBUTTONUP: Int = 0x0208
internal const val WIN32_WM_MOUSEWHEEL: Int = 0x020A
internal const val WIN32_WM_XBUTTONDOWN: Int = 0x020B
internal const val WIN32_WM_XBUTTONUP: Int = 0x020C
internal const val WIN32_WM_MOUSEHWHEEL: Int = 0x020E
internal const val WIN32_WM_MOUSELEAVE: Int = 0x02A3

/** Decodes the signed 16-bit client coordinates packed into a mouse message. */
internal fun win32ClientPosition(lParam: Long): PhysicalPosition = PhysicalPosition(
    win32SignedWord(lParam),
    win32SignedWord(lParam ushr 16),
)

/** Decodes the signed 16-bit screen coordinates used by wheel messages. */
internal fun win32ScreenPoint(lParam: Long): Win32Point = Win32Point(
    win32SignedWord(lParam),
    win32SignedWord(lParam ushr 16),
)

/** Decodes the signed wheel delta from the high word of wParam. */
internal fun win32WheelDelta(wParam: Long): Int = win32SignedWord(wParam ushr 16)

internal fun win32MouseButton(message: Int, wParam: Long): MouseButton? = when (message) {
    WIN32_WM_LBUTTONDOWN,
    WIN32_WM_LBUTTONUP,
    -> MouseButton.LEFT
    WIN32_WM_RBUTTONDOWN,
    WIN32_WM_RBUTTONUP,
    -> MouseButton.RIGHT
    WIN32_WM_MBUTTONDOWN,
    WIN32_WM_MBUTTONUP,
    -> MouseButton.MIDDLE
    WIN32_WM_XBUTTONDOWN,
    WIN32_WM_XBUTTONUP,
    -> when ((wParam ushr 16) and 0xFFFFL) {
        0x0001L -> MouseButton.BACK
        0x0002L -> MouseButton.FORWARD
        else -> MouseButton.OTHER
    }
    else -> null
}

internal fun win32ButtonState(message: Int): ButtonState? = when (message) {
    WIN32_WM_LBUTTONDOWN,
    WIN32_WM_RBUTTONDOWN,
    WIN32_WM_MBUTTONDOWN,
    WIN32_WM_XBUTTONDOWN,
    -> ButtonState.PRESSED
    WIN32_WM_LBUTTONUP,
    WIN32_WM_RBUTTONUP,
    WIN32_WM_MBUTTONUP,
    WIN32_WM_XBUTTONUP,
    -> ButtonState.RELEASED
    else -> null
}

/**
 * Converts one native wheel notification without dropping page-mode or high-resolution deltas.
 *
 * Windows reports positive vertical deltas away from the user, while the portable positive Y
 * direction is down, so vertical values are negated. Positive horizontal deltas already mean right.
 * A null native increment denotes page scrolling and uses the current viewport as pixel extent;
 * zero disables that axis. Fractional notches remain fractional lines rather than being rounded.
 */
internal fun win32ScrollDelta(
    delta: Int,
    vertical: Boolean,
    settings: Win32WheelSettings,
    pageWidthPx: Int,
    pageHeightPx: Int,
): ScrollDelta? {
    val increment = if (vertical) settings.verticalLines else settings.horizontalCharacters
    require(increment == null || increment >= 0L) { "invalid Win32 wheel increment: $increment" }
    if (delta == 0 || increment == 0L) return null
    val notches = delta / WHEEL_DELTA.toDouble()
    if (increment == null) {
        val pageSize = if (vertical) pageHeightPx else pageWidthPx
        require(pageSize > 0) { "a Win32 scroll page must have a positive pixel extent" }
        val pixels = notches * pageSize.toDouble()
        return if (vertical) {
            ScrollDelta.Pixels(0.0, -pixels)
        } else {
            ScrollDelta.Pixels(pixels, 0.0)
        }
    }
    val lines = notches * increment.toDouble()
    return if (vertical) {
        ScrollDelta.Lines(0.0, -lines)
    } else {
        ScrollDelta.Lines(lines, 0.0)
    }
}

private fun win32SignedWord(value: Long): Int = (value and 0xFFFFL).toInt().toShort().toInt()

private const val WHEEL_DELTA: Int = 120
