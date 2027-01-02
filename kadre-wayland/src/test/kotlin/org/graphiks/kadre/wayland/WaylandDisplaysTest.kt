package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.wayland.managed.WaylandOutputMode
import org.graphiks.kffi.wayland.managed.WaylandOutputState

class WaylandDisplaysTest {

    private fun state(currentModeIndex: Int, scale: Int = 2): WaylandOutputState = WaylandOutputState(
        geometryX = 0,
        geometryY = 0,
        physicalWidthMm = 300,
        physicalHeightMm = 200,
        subpixel = 0,
        transform = 0,
        scale = scale,
        name = "HEADLESS-1",
        description = "Headless output 1",
        modes = listOf(
            WaylandOutputMode(flags = 1, width = 1280, height = 720, refreshMillihertz = 60_000),
            WaylandOutputMode(flags = 0, width = 1920, height = 1080, refreshMillihertz = 50_000),
        ),
        currentModeIndex = currentModeIndex,
    )

    @Test
    fun theSnapshotReportsTheModeTheCompositorMarkedAsCurrent() {
        val snapshot = state(currentModeIndex = 1).toMonitorSnapshot(MonitorId("wayland-output-1"))

        assertEquals(MonitorId("wayland-output-1"), snapshot.id)
        assertEquals("HEADLESS-1", snapshot.name)
        assertEquals(PhysicalSize(1920, 1080), snapshot.sizePx)
        assertEquals(2.0, snapshot.scale.value)
        assertEquals(50_000, snapshot.currentVideoMode()?.refreshRateMilliHertz)
        assertEquals(2, snapshot.videoModes().size)
    }

    @Test
    fun anUnsetCurrentModeReportsNoGeometryRatherThanTheLastMode() {
        val snapshot = state(currentModeIndex = -1).toMonitorSnapshot(MonitorId("wayland-output-1"))

        assertEquals(PhysicalSize(0, 0), snapshot.sizePx)
        assertNull(snapshot.currentVideoMode())
    }

    @Test
    fun physicalBoundsStayNullWhileOnlyIntegerScalesAreTracked() {
        val snapshot = state(currentModeIndex = 1, scale = 2)
            .toMonitorSnapshot(MonitorId("wayland-output-1"))

        assertNull(
            snapshot.boundsPx,
            "an integer wl_output scale cannot honor a physical origin under fractional scaling",
        )
    }

    @Test
    fun aCallerMutatingTheModesListCannotChangeAPublishedSnapshot() {
        val modes = mutableListOf(VideoMode(PhysicalSize(1280, 720), 60_000))
        val snapshot = MonitorSnapshot(
            id = MonitorId("wayland-output-1"),
            name = "HEADLESS-1",
            sizePx = PhysicalSize(1280, 720),
            scale = ScaleFactor.ONE,
            modes = modes,
            currentMode = modes.firstOrNull(),
        )

        modes.clear()

        assertEquals(1, snapshot.videoModes().size)
    }

    @Test
    fun theTopologyKeepsBindOrderAndItsPrimaryIsTheFirstOutput() {
        val first = state(currentModeIndex = 0).toMonitorSnapshot(MonitorId("wayland-output-1"))
        val second = state(currentModeIndex = 1).toMonitorSnapshot(MonitorId("wayland-output-2"))
        val topology = WaylandDisplays(listOf(first, second))

        assertEquals(listOf(first, second), topology.monitors())
        assertEquals(first, topology.primary)
    }

    @Test
    fun aPublishedTopologyKeepsItsOwnSnapshot() {
        val first = state(currentModeIndex = 0).toMonitorSnapshot(MonitorId("wayland-output-1"))
        val second = state(currentModeIndex = 1).toMonitorSnapshot(MonitorId("wayland-output-2"))
        val before = WaylandDisplays(listOf(first))
        val after = WaylandDisplays(listOf(first, second))

        assertEquals(1, before.monitors().size)
        assertEquals(2, after.monitors().size)
    }
}
