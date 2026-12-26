package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kffi.win32.managed.Win32Point
import org.graphiks.kffi.win32.managed.Win32WheelSettings

class Win32PointerMappingTest {
    @Test
    fun clientPositionDecodesSignedWords() {
        assertEquals(
            PhysicalPosition(-15, -20),
            win32ClientPosition(packWords(-15, -20)),
        )
        assertEquals(
            PhysicalPosition(32767, -32768),
            win32ClientPosition(packWords(32767, -32768)),
        )
    }

    @Test
    fun screenPointAndWheelDeltaDecodeSignedHighAndLowWords() {
        assertEquals(Win32Point(-300, 200), win32ScreenPoint(packWords(-300, 200)))
        assertEquals(120, win32WheelDelta(wheelWParam(120)))
        assertEquals(-120, win32WheelDelta(wheelWParam(-120)))
        assertEquals(60, win32WheelDelta(wheelWParam(60)))
        assertEquals(-60, win32WheelDelta(wheelWParam(-60)))
    }

    @Test
    fun mouseButtonsUseMessageTypeAndXButtonIdentity() {
        assertEquals(MouseButton.LEFT, win32MouseButton(WIN32_WM_LBUTTONDOWN, 0L))
        assertEquals(MouseButton.RIGHT, win32MouseButton(WIN32_WM_RBUTTONUP, 0L))
        assertEquals(MouseButton.MIDDLE, win32MouseButton(WIN32_WM_MBUTTONDOWN, 0L))
        assertEquals(MouseButton.BACK, win32MouseButton(WIN32_WM_XBUTTONDOWN, xButtonWParam(1)))
        assertEquals(MouseButton.FORWARD, win32MouseButton(WIN32_WM_XBUTTONUP, xButtonWParam(2)))
        assertEquals(MouseButton.OTHER, win32MouseButton(WIN32_WM_XBUTTONDOWN, xButtonWParam(3)))
        assertNull(win32MouseButton(WIN32_WM_MOUSEMOVE, 0L))
    }

    @Test
    fun buttonStateComesOnlyFromButtonMessages() {
        assertEquals(ButtonState.PRESSED, win32ButtonState(WIN32_WM_LBUTTONDOWN))
        assertEquals(ButtonState.PRESSED, win32ButtonState(WIN32_WM_RBUTTONDOWN))
        assertEquals(ButtonState.PRESSED, win32ButtonState(WIN32_WM_MBUTTONDOWN))
        assertEquals(ButtonState.PRESSED, win32ButtonState(WIN32_WM_XBUTTONDOWN))
        assertEquals(ButtonState.RELEASED, win32ButtonState(WIN32_WM_LBUTTONUP))
        assertEquals(ButtonState.RELEASED, win32ButtonState(WIN32_WM_RBUTTONUP))
        assertEquals(ButtonState.RELEASED, win32ButtonState(WIN32_WM_MBUTTONUP))
        assertEquals(ButtonState.RELEASED, win32ButtonState(WIN32_WM_XBUTTONUP))
        assertNull(win32ButtonState(WIN32_WM_MOUSEWHEEL))
    }

    @Test
    fun verticalWheelLinesUsePortableDirectionAndKeepFractions() {
        val settings = Win32WheelSettings(verticalLines = 3L, horizontalCharacters = 2L)
        assertEquals(
            ScrollDelta.Lines(0.0, -3.0),
            win32ScrollDelta(120, vertical = true, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Lines(0.0, 3.0),
            win32ScrollDelta(-120, vertical = true, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Lines(0.0, -1.5),
            win32ScrollDelta(60, vertical = true, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Lines(0.0, 1.5),
            win32ScrollDelta(-60, vertical = true, settings, 800, 600),
        )
    }

    @Test
    fun horizontalWheelLinesPreserveRightAsPositive() {
        val settings = Win32WheelSettings(verticalLines = 3L, horizontalCharacters = 2L)
        assertEquals(
            ScrollDelta.Lines(2.0, 0.0),
            win32ScrollDelta(120, vertical = false, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Lines(-2.0, 0.0),
            win32ScrollDelta(-120, vertical = false, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Lines(1.0, 0.0),
            win32ScrollDelta(60, vertical = false, settings, 800, 600),
        )
    }

    @Test
    fun pageScrollingUsesTheCurrentViewportInPixels() {
        val settings = Win32WheelSettings(verticalLines = null, horizontalCharacters = null)
        assertEquals(
            ScrollDelta.Pixels(0.0, -600.0),
            win32ScrollDelta(120, vertical = true, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Pixels(0.0, 300.0),
            win32ScrollDelta(-60, vertical = true, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Pixels(800.0, 0.0),
            win32ScrollDelta(120, vertical = false, settings, 800, 600),
        )
        assertEquals(
            ScrollDelta.Pixels(-400.0, 0.0),
            win32ScrollDelta(-60, vertical = false, settings, 800, 600),
        )
    }

    @Test
    fun zeroDeltaAndDisabledAxesProduceNoEvent() {
        val disabled = Win32WheelSettings(verticalLines = 0L, horizontalCharacters = 0L)
        assertNull(win32ScrollDelta(120, vertical = true, disabled, 800, 600))
        assertNull(win32ScrollDelta(120, vertical = false, disabled, 800, 600))
        val enabled = Win32WheelSettings(verticalLines = 3L, horizontalCharacters = 2L)
        assertNull(win32ScrollDelta(0, vertical = true, enabled, 800, 600))
        assertNull(win32ScrollDelta(0, vertical = false, enabled, 800, 600))
    }

    @Test
    fun invalidIncrementsAndPageExtentsAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            win32ScrollDelta(
                120,
                vertical = true,
                Win32WheelSettings(verticalLines = -2L, horizontalCharacters = 2L),
                800,
                600,
            )
        }
        val pages = Win32WheelSettings(verticalLines = null, horizontalCharacters = null)
        assertFailsWith<IllegalArgumentException> {
            win32ScrollDelta(120, vertical = true, pages, 800, 0)
        }
        assertEquals(
            ScrollDelta.Lines(0.0, -3.0),
            win32ScrollDelta(
                120,
                vertical = true,
                Win32WheelSettings(verticalLines = 3L, horizontalCharacters = 2L),
                800,
                0,
            ),
        )
    }

    private fun packWords(x: Int, y: Int): Long =
        (x.toLong() and 0xFFFFL) or ((y.toLong() and 0xFFFFL) shl 16)

    private fun wheelWParam(delta: Int): Long = (delta.toLong() and 0xFFFFL) shl 16

    private fun xButtonWParam(button: Int): Long = button.toLong() shl 16
}
