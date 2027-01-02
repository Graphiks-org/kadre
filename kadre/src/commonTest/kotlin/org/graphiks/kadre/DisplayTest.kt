package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisplayTest {
    @Test
    fun monitorIdDefaultsToNullWhenBackendDoesNotOverride() {
        val monitor = object : Monitor {
            override val name: String? = "test"
            override val sizePx: PhysicalSize = PhysicalSize(1920, 1080)
            override val scale: ScaleFactor = ScaleFactor.ONE
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertNull(monitor.id)
    }

    @Test
    fun monitorIdEqualityIsByValue() {
        assertEquals(MonitorId("display-1"), MonitorId("display-1"))
        assertTrue(MonitorId("display-1") != MonitorId("display-2"))
        assertEquals(MonitorId("display-1").hashCode(), MonitorId("display-1").hashCode())
    }

    @Test
    fun monitorIdCanBeOverriddenWithNonNullValue() {
        val monitor = object : Monitor {
            override val id: MonitorId = MonitorId("display-1")
            override val name: String? = "test"
            override val sizePx: PhysicalSize = PhysicalSize(1920, 1080)
            override val scale: ScaleFactor = ScaleFactor.ONE
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertEquals(MonitorId("display-1"), monitor.id)
    }

    @Test
    fun monitorSnapshotExposesAllMonitorContractMembers() {
        val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val bounds = LogicalBounds(
            origin = LogicalPosition(-1920.0, 0.0),
            size = LogicalSize(1920.0, 1080.0),
        )
        val snapshot = MonitorSnapshot(
            id = MonitorId("display-1"),
            name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080),
            scale = ScaleFactor(1.5),
            modes = listOf(mode, VideoMode(PhysicalSize(1280, 720), 60_000)),
            currentMode = mode,
            bounds = bounds,
        )

        assertEquals(MonitorId("display-1"), snapshot.id)
        assertEquals("HDMI-1", snapshot.name)
        assertEquals(PhysicalSize(1920, 1080), snapshot.sizePx)
        assertEquals(ScaleFactor(1.5), snapshot.scale)
        assertEquals(bounds, snapshot.bounds)
        assertEquals(2, snapshot.videoModes().size)
        assertEquals(mode, snapshot.currentVideoMode())
    }

    @Test
    fun monitorSnapshotEqualityCoversEveryPortableField() {
        val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val bounds = LogicalBounds(
            origin = LogicalPosition(-1920.0, 0.0),
            size = LogicalSize(1920.0, 1080.0),
        )
        val base = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode, bounds = bounds,
        )
        val same = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode, bounds = bounds,
        )
        val differentSize = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1280, 720), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode, bounds = bounds,
        )
        val differentScale = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor(2.0),
            modes = listOf(mode), currentMode = mode, bounds = bounds,
        )
        val differentName = MonitorSnapshot(
            id = MonitorId("display-1"), name = "DP-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode, bounds = bounds,
        )
        val differentModes = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = emptyList(), currentMode = mode, bounds = bounds,
        )
        val differentBounds = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode,
            bounds = LogicalBounds(
                origin = LogicalPosition(0.0, 0.0),
                size = LogicalSize(1920.0, 1080.0),
            ),
        )

        assertEquals(base, same)
        assertEquals(base.hashCode(), same.hashCode())
        assertTrue(base != differentSize)
        assertTrue(base != differentScale)
        assertTrue(base != differentName)
        assertTrue(base != differentModes)
        assertTrue(base != differentBounds)
    }

    @Test
    fun mutatingTheCallerModesListDoesNotAffectAPublishedSnapshot() {
        val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val callerModes = mutableListOf(mode)
        val snapshot = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = callerModes, currentMode = mode,
        )
        val hashBefore = snapshot.hashCode()

        callerModes.add(VideoMode(PhysicalSize(1280, 720), 60_000))
        callerModes.clear()

        assertEquals(listOf(mode), snapshot.videoModes())
        assertEquals(hashBefore, snapshot.hashCode())

        val independent = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode,
        )
        assertEquals(snapshot, independent)
    }

    @Test
    fun monitorSnapshotAcceptsNullNameAndNullCurrentMode() {
        val snapshot = MonitorSnapshot(
            id = MonitorId("display-1"), name = null,
            sizePx = PhysicalSize(0, 0), scale = ScaleFactor.ONE,
            modes = emptyList(), currentMode = null,
        )

        assertNull(snapshot.name)
        assertNull(snapshot.bounds)
        assertNull(snapshot.boundsPx)
        assertNull(snapshot.currentVideoMode())
        assertTrue(snapshot.videoModes().isEmpty())
    }

    @Test
    fun displayEventsAreDeviceEventsCarryingSnapshots() {
        val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val snapshot = MonitorSnapshot(
            id = MonitorId("display-1"), name = "HDMI-1",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode,
        )

        val added: DeviceEvent = DisplayEvent.Added(snapshot)
        val removed: DeviceEvent = DisplayEvent.Removed(snapshot)
        val changed: DeviceEvent = DisplayEvent.Changed(snapshot)

        assertEquals(snapshot, (added as DisplayEvent.Added).monitor)
        assertEquals(snapshot, (removed as DisplayEvent.Removed).monitor)
        assertEquals(snapshot, (changed as DisplayEvent.Changed).monitor)
    }

    @Test
    fun displayEventVariantsAreDistinctTypes() {
        val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val snapshot = MonitorSnapshot(
            id = MonitorId("display-1"), name = null,
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = listOf(mode), currentMode = mode,
        )

        assertTrue(DisplayEvent.Added(snapshot) != DisplayEvent.Removed(snapshot))
        assertTrue(DisplayEvent.Added(snapshot) != DisplayEvent.Changed(snapshot))
        assertEquals(DisplayEvent.Added(snapshot), DisplayEvent.Added(snapshot))
    }

    @Test
    fun displayHotplugCapabilityExists() {
        assertEquals("DISPLAY_HOTPLUG", Capability.DISPLAY_HOTPLUG.name)
        assertTrue(Capability.entries.contains(Capability.DISPLAY_HOTPLUG))
    }
}
