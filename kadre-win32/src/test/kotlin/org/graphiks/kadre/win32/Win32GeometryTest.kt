package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowEvent

class Win32GeometryTest {
    @Test
    fun constantScaleResizeEmitsLogicalThenDrawableEvents() {
        val scale = ScaleFactor.ONE
        val size = PhysicalSize(400, 300)
        val events = win32GeometryEvents(PhysicalSize(320, 240), scale, size, scale)

        assertEquals(
            listOf(
                WindowEvent.Resized(LogicalSize(400.0, 300.0), scale),
                WindowEvent.Surface(SurfaceEvent.Resized(size, scale)),
            ),
            events,
        )
    }

    @Test
    fun dpiChangeWithStableLogicalSizeOmitsLogicalResize() {
        val previousScale = ScaleFactor.ONE
        val scale = ScaleFactor(1.5)
        val size = PhysicalSize(480, 360)
        val events = win32GeometryEvents(PhysicalSize(320, 240), previousScale, size, scale)

        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(scale, size),
                WindowEvent.Surface(SurfaceEvent.Resized(size, scale)),
            ),
            events,
        )
    }

    @Test
    fun dpiChangeWithStableDrawableSizeStillEmitsLogicalResize() {
        val previousScale = ScaleFactor.ONE
        val scale = ScaleFactor(2.0)
        val size = PhysicalSize(320, 240)
        val events = win32GeometryEvents(size, previousScale, size, scale)

        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(scale, size),
                WindowEvent.Resized(LogicalSize(160.0, 120.0), scale),
            ),
            events,
        )
    }

    @Test
    fun combinedGeometryChangeUsesAppKitEventOrder() {
        val previousScale = ScaleFactor.ONE
        val scale = ScaleFactor(1.5)
        val size = PhysicalSize(600, 450)
        val events = win32GeometryEvents(PhysicalSize(320, 240), previousScale, size, scale)

        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(scale, size),
                WindowEvent.Resized(LogicalSize(400.0, 300.0), scale),
                WindowEvent.Surface(SurfaceEvent.Resized(size, scale)),
            ),
            events,
        )
    }

    @Test
    fun unchangedGeometryEmitsNothing() {
        val scale = ScaleFactor(1.5)
        val size = PhysicalSize(480, 360)
        assertTrue(win32GeometryEvents(size, scale, size, scale).isEmpty())
    }

    @Test
    fun borderlessStyleRemovesFrameBitsAndPreservesVisibility() {
        val visible = 0x10000000
        val decorated = WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or
            WS_MAXIMIZEBOX or WS_THICKFRAME or visible

        val borderless = win32BorderlessStyle(decorated)

        assertEquals(WS_POPUP or visible, borderless)
        assertTrue(borderless and WS_POPUP != 0)
        assertEquals(
            0,
            borderless and (WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or
                WS_MAXIMIZEBOX or WS_THICKFRAME),
        )
        assertEquals(borderless, win32BorderlessStyle(borderless))
    }

    @Test
    fun borderlessExtendedStyleRemovesOnlyFrameBits() {
        val acceptFiles = 0x00000010
        val decorated = WS_EX_DLGMODALFRAME or WS_EX_WINDOWEDGE or WS_EX_CLIENTEDGE or
            WS_EX_STATICEDGE or WS_EX_TOPMOST or acceptFiles

        val borderless = win32BorderlessExtendedStyle(decorated)

        assertEquals(WS_EX_TOPMOST or acceptFiles, borderless)
        assertEquals(borderless, win32BorderlessExtendedStyle(borderless))
    }

    @Test
    fun styleIntentsRemainIndependentAndPreserveUnrelatedBits() {
        val visible = 0x10000000
        val decoratedResizable = WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or
            WS_MAXIMIZEBOX or WS_THICKFRAME or visible

        val undecoratedResizable = win32WindowStyle(decoratedResizable, true, false)
        assertEquals(WS_THICKFRAME or visible, undecoratedResizable)

        val decoratedFixed = win32WindowStyle(decoratedResizable, false, true)
        assertEquals(WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or visible, decoratedFixed)

        val undecoratedFixed = win32WindowStyle(decoratedResizable, false, false)
        assertEquals(visible, undecoratedFixed)

        assertEquals(
            decoratedResizable,
            win32WindowStyle(undecoratedFixed, resizable = true, decorations = true),
        )
    }
}
