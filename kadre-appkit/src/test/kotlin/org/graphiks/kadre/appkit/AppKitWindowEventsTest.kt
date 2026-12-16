package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowEvent

/**
 * The mapping from a geometry change to contract events.
 *
 * These are decisions about what the contract promises, not restatements of the implementation:
 * `WindowEvent.Resized` is the logical size, `ScaleFactorChanged` the ratio, `SurfaceEvent.Resized`
 * the drawable size, and a move between two displays varies them independently.
 */
class AppKitWindowEventsTest {
    @Test
    fun anUnchangedGeometryProducesNoEvent() {
        assertEquals(
            emptyList(),
            windowGeometryEvents(
                previousSizePx = PhysicalSize(800, 600),
                previousScale = ScaleFactor(1.0),
                sizePx = PhysicalSize(800, 600),
                scale = ScaleFactor(1.0),
            ),
        )
    }

    @Test
    fun aResizeAtAConstantScaleReportsTheLogicalSizeAndTheDrawable() {
        assertEquals(
            listOf(
                WindowEvent.Resized(LogicalSize(1024.0, 768.0), ScaleFactor(1.0)),
                WindowEvent.Surface(SurfaceEvent.Resized(PhysicalSize(1024, 768), ScaleFactor(1.0))),
            ),
            windowGeometryEvents(
                previousSizePx = PhysicalSize(800, 600),
                previousScale = ScaleFactor(1.0),
                sizePx = PhysicalSize(1024, 768),
                scale = ScaleFactor(1.0),
            ),
        )
    }

    @Test
    fun aMoveToALowerScaleScreenHavingTheSameLayoutSizeIsOnlyAScaleChange() {
        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(ScaleFactor(1.0), PhysicalSize(800, 500)),
                WindowEvent.Surface(SurfaceEvent.Resized(PhysicalSize(800, 500), ScaleFactor(1.0))),
            ),
            windowGeometryEvents(
                previousSizePx = PhysicalSize(1600, 1000),
                previousScale = ScaleFactor(2.0),
                sizePx = PhysicalSize(800, 500),
                scale = ScaleFactor(1.0),
            ),
        )
    }

    @Test
    fun aScaleChangeThatAlsoMovesTheLayoutReportsBoth() {
        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(ScaleFactor(1.0), PhysicalSize(1200, 800)),
                WindowEvent.Resized(LogicalSize(1200.0, 800.0), ScaleFactor(1.0)),
                WindowEvent.Surface(SurfaceEvent.Resized(PhysicalSize(1200, 800), ScaleFactor(1.0))),
            ),
            windowGeometryEvents(
                previousSizePx = PhysicalSize(1600, 1000),
                previousScale = ScaleFactor(2.0),
                sizePx = PhysicalSize(1200, 800),
                scale = ScaleFactor(1.0),
            ),
        )
    }

    @Test
    fun aScaleChangeThatLeavesTheDrawableSizeAloneDoesNotTouchTheSurface() {
        assertEquals(
            listOf(
                WindowEvent.ScaleFactorChanged(ScaleFactor(1.0), PhysicalSize(1600, 1000)),
                WindowEvent.Resized(LogicalSize(1600.0, 1000.0), ScaleFactor(1.0)),
            ),
            windowGeometryEvents(
                previousSizePx = PhysicalSize(1600, 1000),
                previousScale = ScaleFactor(2.0),
                sizePx = PhysicalSize(1600, 1000),
                scale = ScaleFactor(1.0),
            ),
        )
    }
}
