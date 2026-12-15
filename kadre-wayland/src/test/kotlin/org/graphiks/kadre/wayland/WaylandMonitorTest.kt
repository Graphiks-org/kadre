package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kffi.wayland.managed.WaylandOutputMode
import org.graphiks.kffi.wayland.managed.WaylandOutputState

/**
 * Output state is pushed by the compositor, and the negative index it uses for "no current mode" is
 * the trap this covers: indexing a list with -1 silently returns the last mode, which would report a
 * 4K monitor as the current size of a 720p headless output.
 */
class WaylandMonitorTest {

    private fun state(currentModeIndex: Int): WaylandOutputState = WaylandOutputState(
        geometryX = 0,
        geometryY = 0,
        physicalWidthMm = 300,
        physicalHeightMm = 200,
        subpixel = 0,
        transform = 0,
        scale = 2,
        name = "HEADLESS-1",
        description = "Headless output 1",
        modes = listOf(
            WaylandOutputMode(flags = 1, width = 1280, height = 720, refreshMillihertz = 60_000),
            WaylandOutputMode(flags = 0, width = 1920, height = 1080, refreshMillihertz = 50_000),
        ),
        currentModeIndex = currentModeIndex,
    )

    @Test
    fun reportsTheModeTheCompositorMarkedAsCurrent() {
        val monitor = WaylandMonitor()
        monitor.accept(state(currentModeIndex = 1))

        assertEquals("HEADLESS-1", monitor.name)
        assertEquals(PhysicalSize(1920, 1080), monitor.sizePx)
        assertEquals(2.0, monitor.scale.value)
        assertEquals(50_000, monitor.requireNotNullCurrent().refreshRateMilliHertz)
        assertEquals(2, monitor.videoModes().size)
    }

    @Test
    fun anUnsetCurrentModeReportsNoGeometryRatherThanTheLastMode() {
        val monitor = WaylandMonitor()
        monitor.accept(state(currentModeIndex = -1))

        assertEquals(PhysicalSize(0, 0), monitor.sizePx)
        assertNull(monitor.currentVideoMode())
    }

    @Test
    fun aMonitorWithoutStateReportsNothing() {
        val monitor = WaylandMonitor()

        assertNull(monitor.name)
        assertEquals(PhysicalSize(0, 0), monitor.sizePx)
        assertEquals(emptyList(), monitor.videoModes())
        assertNull(monitor.currentVideoMode())
        // The default scale is 1, not the 2 the snapshot carries: nothing has arrived yet.
        assertEquals(1.0, monitor.scale.value)
    }

    private fun WaylandMonitor.requireNotNullCurrent() =
        requireNotNull(currentVideoMode()) { "expected a current video mode" }
}
