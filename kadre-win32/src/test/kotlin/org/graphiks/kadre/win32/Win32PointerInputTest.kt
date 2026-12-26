package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32Point
import org.graphiks.kffi.win32.managed.Win32WheelSettings

class Win32PointerInputTest {
    @Test
    fun entryLeaveAndRearmAreCoalesced() {
        val native = NativeFake()
        val input = native.create()

        assertEquals(
            listOf(
                WindowEvent.PointerEntered(true),
                WindowEvent.PointerMoved(PhysicalPosition(10, 20)),
            ),
            input.onMouseMove(packWords(10, 20)),
        )
        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(-5, 30))),
            input.onMouseMove(packWords(-5, 30)),
        )
        assertEquals(listOf(WindowEvent.PointerEntered(false)), input.onMouseLeave())
        assertTrue(input.onMouseLeave().isEmpty())
        assertEquals(
            listOf(
                WindowEvent.PointerEntered(true),
                WindowEvent.PointerMoved(PhysicalPosition(80, 90)),
            ),
            input.onMouseMove(packWords(80, 90)),
        )

        input.close()
        input.close()
        assertTrue(input.onMouseMove(packWords(1, 2)).isEmpty())
        assertTrue(input.onMouseLeave().isEmpty())
        assertEquals(
            listOf("track:1", "track:1", "cancel:1", "release:1"),
            native.calls,
        )
    }

    @Test
    fun multiButtonDragReleasesCaptureAfterTheLastPressedButton() {
        val native = NativeFake()
        val input = native.create()

        input.onButton(WIN32_WM_LBUTTONDOWN, 0L, packWords(15, 25))
        input.onButton(WIN32_WM_RBUTTONDOWN, 0L, packWords(18, 28))
        input.onButton(WIN32_WM_LBUTTONUP, 0L, packWords(-20, -10))
        assertEquals(listOf("capture:1"), native.calls)

        input.onButton(WIN32_WM_RBUTTONUP, 0L, packWords(18, 28))
        input.onButton(WIN32_WM_RBUTTONUP, 0L, packWords(18, 28))
        assertEquals(listOf("capture:1", "release:1"), native.calls)
    }

    @Test
    fun foreignCaptureChangeDropsBookkeepingWithoutReleasingTheNewOwner() {
        val native = NativeFake()
        val input = native.create()
        input.onButton(WIN32_WM_LBUTTONDOWN, 0L, packWords(15, 25))

        input.onCaptureChanged(2L)
        val released = input.onButton(WIN32_WM_LBUTTONUP, 0L, packWords(15, 25))

        assertEquals(
            listOf(
                WindowEvent.PointerButton(
                    MouseButton.LEFT,
                    ButtonState.RELEASED,
                    PhysicalPosition(15, 25),
                ),
            ),
            released,
        )
        assertEquals(listOf("capture:1"), native.calls)
    }

    @Test
    fun focusLossReleasesCaptureWithoutSyntheticButtonEvents() {
        val native = NativeFake()
        val input = native.create()
        input.onButton(WIN32_WM_LBUTTONDOWN, 0L, packWords(15, 25))

        input.onFocusLost()

        assertEquals(listOf("capture:1", "release:1"), native.calls)
    }

    @Test
    fun wheelUsesScreenConversionAndCurrentNativeSettings() {
        val native = NativeFake()
        val input = native.create()

        assertEquals(
            listOf(
                WindowEvent.Scroll(
                    ScrollDelta.Lines(0.0, -3.0),
                    PhysicalPosition(40, 50),
                ),
            ),
            input.onWheel(
                WIN32_WM_MOUSEWHEEL,
                wheelWParam(120),
                packWords(140, 250),
                pageWidthPx = 800,
                pageHeightPx = 600,
            ),
        )
        assertEquals(listOf("screen:140,250", "settings"), native.calls)
    }

    private class NativeFake {
        val calls = mutableListOf<String>()

        fun create(hwnd: Long = 1L): Win32PointerInput = Win32PointerInput(
            hwnd = hwnd,
            trackLeave = { calls += "track:$it" },
            cancelLeave = { calls += "cancel:$it" },
            capture = { calls += "capture:$it" },
            releaseCapture = { calls += "release:$it" },
            screenToClient = { _, x, y ->
                calls += "screen:$x,$y"
                Win32Point(x - 100, y - 200)
            },
            wheelSettings = {
                calls += "settings"
                Win32WheelSettings(verticalLines = 3L, horizontalCharacters = 2L)
            },
        )
    }

    private fun packWords(x: Int, y: Int): Long =
        (x.toLong() and 0xFFFFL) or ((y.toLong() and 0xFFFFL) shl 16)

    private fun wheelWParam(delta: Int): Long = (delta.toLong() and 0xFFFFL) shl 16
}
