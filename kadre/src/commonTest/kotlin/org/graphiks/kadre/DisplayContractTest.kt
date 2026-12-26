package org.graphiks.kadre

import org.graphiks.kadre.headless.HeadlessEventLoop
import org.graphiks.kadre.headless.HeadlessToolkit
import org.graphiks.kadre.headless.ManualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The display topology event contract every [Capability.DISPLAY_HOTPLUG] backend must honour,
 * executed against the headless backend.
 *
 * Written from the consumer's point of view: these assert what an application is allowed to rely
 * on when it receives [DisplayEvent] through [Application.onDeviceEvent].
 */
class DisplayContractTest {
    private class DisplayContractFixture {
        val clock: ManualClock = ManualClock()
        val toolkit: HeadlessToolkit = HeadlessToolkit(clock)
        val loop: HeadlessEventLoop = toolkit.createEventLoop() as HeadlessEventLoop
        val app: RecordingApplication = RecordingApplication()

        init {
            loop.step(app)
        }

        val host: ApplicationHost get() = requireNotNull(app.host)
    }

    private class RecordingApplication : Application {
        val deviceEvents: MutableList<DeviceEvent> = mutableListOf()
        val windowEvents: MutableList<Pair<WindowId, WindowEvent>> = mutableListOf()
        var host: ApplicationHost? = null

        override fun onStart(host: ApplicationHost) {
            this.host = host
        }

        override fun onDeviceEvent(event: DeviceEvent) {
            deviceEvents.add(event)
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            windowEvents.add(window to event)
        }

        fun displayEvents(): List<DisplayEvent> = deviceEvents.filterIsInstance<DisplayEvent>()
    }

    @Test
    fun addedEventCarriesSnapshotPresentInFreshTopology() {
        val fixture = DisplayContractFixture()

        val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080), ScaleFactor(1.5))
        fixture.loop.step(fixture.app)

        val added = fixture.app.displayEvents().filterIsInstance<DisplayEvent.Added>().single()
        assertEquals(id, added.monitor.id)
        assertEquals("HDMI-1", added.monitor.name)
        assertEquals(PhysicalSize(1920, 1080), added.monitor.sizePx)
        assertEquals(ScaleFactor(1.5), added.monitor.scale)

        val topology = requireNotNull(fixture.host.displays())
        assertNotNull(topology.monitors().firstOrNull { it.id == id })
    }

    @Test
    fun changedEventKeepsIdentityAndRefreshesTopology() {
        val fixture = DisplayContractFixture()

        val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)
        fixture.loop.changeMonitor(id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(2.0))
        fixture.loop.step(fixture.app)

        val changed = fixture.app.displayEvents().filterIsInstance<DisplayEvent.Changed>().single()
        assertEquals(id, changed.monitor.id)
        assertEquals(PhysicalSize(1280, 720), changed.monitor.sizePx)

        val topology = requireNotNull(fixture.host.displays())
        val current = topology.monitors().first { it.id == id }
        assertEquals(PhysicalSize(1280, 720), current.sizePx)
        assertEquals(ScaleFactor(2.0), current.scale)
    }

    @Test
    fun anIdenticalChangeDeliversNoEvent() {
        val fixture = DisplayContractFixture()

        val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)
        val countAfterAdd = fixture.app.displayEvents().size

        fixture.loop.changeMonitor(id, "HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)

        assertEquals(countAfterAdd, fixture.app.displayEvents().size)
    }

    @Test
    fun removedEventCarriesLastSnapshotAndTopologyDropsTheId() {
        val fixture = DisplayContractFixture()

        val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)
        fixture.loop.changeMonitor(id, "HDMI-1", PhysicalSize(1280, 720), ScaleFactor(1.5))
        fixture.loop.step(fixture.app)
        fixture.loop.removeMonitor(id)
        fixture.loop.step(fixture.app)

        val removed = fixture.app.displayEvents().filterIsInstance<DisplayEvent.Removed>().single()
        assertEquals(id, removed.monitor.id)
        assertEquals(PhysicalSize(1280, 720), removed.monitor.sizePx)
        assertEquals(ScaleFactor(1.5), removed.monitor.scale)

        val topology = requireNotNull(fixture.host.displays())
        assertNull(topology.monitors().firstOrNull { it.id == id })
    }

    @Test
    fun identitySurvivesStateRefreshButNotReplug() {
        val fixture = DisplayContractFixture()

        val firstId = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)
        fixture.loop.changeMonitor(firstId, "HDMI-1", PhysicalSize(1280, 720))
        fixture.loop.step(fixture.app)
        fixture.loop.changeMonitor(firstId, "DP-1", PhysicalSize(2560, 1440), ScaleFactor(2.0))
        fixture.loop.step(fixture.app)

        val changedEvents = fixture.app.displayEvents().filterIsInstance<DisplayEvent.Changed>()
        assertEquals(2, changedEvents.size)
        assertEquals(firstId, changedEvents[0].monitor.id)
        assertEquals(firstId, changedEvents[1].monitor.id)

        fixture.loop.removeMonitor(firstId)
        fixture.loop.step(fixture.app)
        val secondId = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)

        assertTrue(firstId != secondId)
    }

    @Test
    fun earlierTopologySnapshotsAreNotMutatedByLaterChanges() {
        val fixture = DisplayContractFixture()

        val before = requireNotNull(fixture.host.displays())
        val beforeIds = before.monitors().map { it.id }

        val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)

        assertEquals(beforeIds, before.monitors().map { it.id })
        assertNull(before.monitors().firstOrNull { it.id == id })

        val after = requireNotNull(fixture.host.displays())
        assertNotNull(after.monitors().firstOrNull { it.id == id })
    }

    @Test
    fun displayHotplugCapabilityImpliesNonNullMonitorIds() {
        val fixture = DisplayContractFixture()

        if (fixture.toolkit.supports(Capability.DISPLAY_HOTPLUG)) {
            val topology = requireNotNull(fixture.host.displays())
            for (monitor in topology.monitors()) {
                assertNotNull(monitor.id, "DISPLAY_HOTPLUG guarantees a non-null Monitor.id")
            }

            val id = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
            fixture.loop.step(fixture.app)
            val updated = requireNotNull(fixture.host.displays())
            for (monitor in updated.monitors()) {
                assertNotNull(monitor.id, "DISPLAY_HOTPLUG guarantees a non-null Monitor.id")
            }
            assertNotNull(updated.monitors().firstOrNull { it.id == id })
        }
    }

    @Test
    fun primaryFollowsStableOrderAndMovesAfterRemoval() {
        val fixture = DisplayContractFixture()

        val initialPrimary = requireNotNull(requireNotNull(fixture.host.displays()).primary)
        val initialId = requireNotNull(initialPrimary.id)

        val addedId = fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)
        assertEquals(initialId, requireNotNull(fixture.host.displays()).primary?.id)

        fixture.loop.removeMonitor(initialId)
        fixture.loop.step(fixture.app)
        assertEquals(addedId, requireNotNull(fixture.host.displays()).primary?.id)
    }

    @Test
    fun displayEventsArriveThroughOnDeviceEventNotOnWindowEvent() {
        val fixture = DisplayContractFixture()
        fixture.host.createWindow()

        fixture.loop.addMonitor("HDMI-1", PhysicalSize(1920, 1080))
        fixture.loop.step(fixture.app)

        assertTrue(fixture.app.deviceEvents.any { it is DisplayEvent })
        assertTrue(fixture.app.windowEvents.isEmpty())
    }
}
