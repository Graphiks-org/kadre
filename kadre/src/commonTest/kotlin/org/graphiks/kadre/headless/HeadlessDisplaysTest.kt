package org.graphiks.kadre.headless

import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HeadlessDisplaysTest {
    private val mode = VideoMode(PhysicalSize(1920, 1080), 60_000)

    @Test
    fun defaultTopologyHasOneMonitorWithNonNullId() {
        val displays = HeadlessDisplays()
        val topology = displays.snapshot()

        assertEquals(1, topology.monitors().size)
        assertNotNull(topology.monitors().first().id)
        assertEquals(PhysicalSize(1920, 1080), topology.primary?.sizePx)
    }

    @Test
    fun addedMonitorGetsStableUniqueId() {
        val displays = HeadlessDisplays()
        val first = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)
        val second = displays.add("DP-1", PhysicalSize(2560, 1440), ScaleFactor.ONE, listOf(mode), mode)

        assertTrue(first.id != second.id)
        assertEquals(3, displays.snapshot().monitors().size)
    }

    @Test
    fun changeKeepsTheSameId() {
        val displays = HeadlessDisplays()
        val added = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)
        val changed = displays.change(
            added.id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(2.0), listOf(mode), mode,
        )

        assertEquals(added.id, changed.id)
        assertEquals(PhysicalSize(1280, 720), changed.sizePx)
        assertEquals(ScaleFactor(2.0), changed.scale)
    }

    @Test
    fun anIdenticalChangeReturnsTheExistingSnapshot() {
        val displays = HeadlessDisplays()
        val added = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)

        val unchanged = displays.change(
            added.id, "HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode,
        )

        assertSame(added, unchanged)
    }

    @Test
    fun removeThenReaddGetsANewId() {
        val displays = HeadlessDisplays()
        val first = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)
        displays.remove(first.id)
        val replugged = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)

        assertTrue(first.id != replugged.id)
    }

    @Test
    fun removeReturnsLastKnownSnapshot() {
        val displays = HeadlessDisplays()
        val added = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor(1.5), listOf(mode), mode)
        displays.change(added.id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(1.5), listOf(mode), mode)

        val removed = displays.remove(added.id)

        assertEquals(added.id, removed.id)
        assertEquals(PhysicalSize(1280, 720), removed.sizePx)
    }

    @Test
    fun earlierSnapshotsKeepTheirOwnTopology() {
        val displays = HeadlessDisplays()
        val before = displays.snapshot()
        val added = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)
        val after = displays.snapshot()

        assertEquals(1, before.monitors().size)
        assertEquals(2, after.monitors().size)
        assertNull(before.monitors().firstOrNull { it.id == added.id })
        assertNotNull(after.monitors().firstOrNull { it.id == added.id })
    }

    @Test
    fun primaryFollowsFirstMonitorInStableOrder() {
        val displays = HeadlessDisplays()
        val defaultPrimary = requireNotNull(displays.snapshot().primary)
        val defaultId = requireNotNull(defaultPrimary.id)
        val added = displays.add("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor.ONE, listOf(mode), mode)

        assertEquals(defaultId, displays.snapshot().primary?.id)

        displays.remove(defaultId)
        assertEquals(added.id, displays.snapshot().primary?.id)
    }

    @Test
    fun addMonitorDeliversAddedEventThroughOnDeviceEvent() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        val events = mutableListOf<DeviceEvent>()
        val app = object : Application {
            override fun onDeviceEvent(event: DeviceEvent) { events.add(event) }
        }
        loop.step(app)

        val id = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)

        assertEquals(1, events.size)
        val added = events.first() as DisplayEvent.Added
        assertEquals(id, added.monitor.id)
        assertEquals("HDMI-1", added.monitor.name)
    }

    @Test
    fun changeMonitorDeliversChangedWithSameId() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        val events = mutableListOf<DeviceEvent>()
        val app = object : Application {
            override fun onDeviceEvent(event: DeviceEvent) { events.add(event) }
        }
        loop.step(app)

        val id = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)
        loop.changeMonitor(id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(2.0))
        loop.step(app)

        assertEquals(2, events.size)
        val changed = events[1] as DisplayEvent.Changed
        assertEquals(id, changed.monitor.id)
        assertEquals(PhysicalSize(1280, 720), changed.monitor.sizePx)
        assertEquals(ScaleFactor(2.0), changed.monitor.scale)
    }

    @Test
    fun anIdenticalChangeMonitorDeliversNoEvent() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        val events = mutableListOf<DeviceEvent>()
        val app = object : Application {
            override fun onDeviceEvent(event: DeviceEvent) { events.add(event) }
        }
        loop.step(app)

        val id = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)
        assertEquals(1, events.size)

        // Same name, size, scale, modes and current mode as the add: no portable field differs.
        loop.changeMonitor(id, "HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)

        assertEquals(1, events.size, "an identical change must not deliver DisplayEvent.Changed")
    }

    @Test
    fun removeMonitorDeliversRemovedWithLastSnapshot() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        val events = mutableListOf<DeviceEvent>()
        val app = object : Application {
            override fun onDeviceEvent(event: DeviceEvent) { events.add(event) }
        }
        loop.step(app)

        val id = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)
        loop.changeMonitor(id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(1.5))
        loop.step(app)
        loop.removeMonitor(id)
        loop.step(app)

        assertEquals(3, events.size)
        val removed = events[2] as DisplayEvent.Removed
        assertEquals(id, removed.monitor.id)
        assertEquals(PhysicalSize(1280, 720), removed.monitor.sizePx)
        assertEquals(ScaleFactor(1.5), removed.monitor.scale)
    }

    @Test
    fun topologyIsFreshWhenEventIsDelivered() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        lateinit var hostRef: ApplicationHost
        val topologiesAtDelivery = mutableListOf<List<MonitorId?>>()
        val app = object : Application {
            override fun onStart(host: ApplicationHost) { hostRef = host }
            override fun onDeviceEvent(event: DeviceEvent) {
                val topology = requireNotNull(hostRef.displays())
                topologiesAtDelivery.add(topology.monitors().map { it.id })
            }
        }
        loop.step(app)

        val id = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)
        loop.removeMonitor(id)
        loop.step(app)

        assertEquals(2, topologiesAtDelivery.size)
        assertTrue(topologiesAtDelivery[0].contains(id))
        assertTrue(!topologiesAtDelivery[1].contains(id))
    }

    @Test
    fun headlessClaimsDisplayHotplug() {
        assertTrue(HeadlessToolkit().supports(Capability.DISPLAY_HOTPLUG))
    }

    @Test
    fun replugAfterRemoveDeliversAddedWithNewId() {
        val clock = ManualClock()
        val toolkit = HeadlessToolkit(clock)
        val loop = toolkit.createEventLoop() as HeadlessEventLoop
        val events = mutableListOf<DeviceEvent>()
        val app = object : Application {
            override fun onDeviceEvent(event: DeviceEvent) { events.add(event) }
        }
        loop.step(app)

        val firstId = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)
        loop.removeMonitor(firstId)
        loop.step(app)
        val secondId = loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        loop.step(app)

        assertTrue(firstId != secondId)
        assertEquals(3, events.size)
        val readded = events[2] as DisplayEvent.Added
        assertEquals(secondId, readded.monitor.id)
    }
}
