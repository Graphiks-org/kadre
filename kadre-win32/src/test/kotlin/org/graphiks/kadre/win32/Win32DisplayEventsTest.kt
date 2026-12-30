package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.Application
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceChange
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceEvent

class Win32DisplayEventsTest {
    @Test
    fun displayEventsAreDeliveredAfterTheFinalTopologyIsPublished() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        fixture.current = listOf(
            displaySample(1, width = 1024, height = 768),
            displaySample(2),
        )

        fixture.refresh()

        assertEquals(2, fixture.app.events.size)
        assertTrue(fixture.app.events[0] is DisplayEvent.Changed)
        assertTrue(fixture.app.events[1] is DisplayEvent.Added)
        val expectedIds: List<MonitorId?> = listOf(MonitorId("events-1"), MonitorId("events-2"))
        assertEquals(listOf(expectedIds, expectedIds), fixture.app.topologyIds)
        assertEquals(0, fixture.app.windowCallbacks)
    }

    @Test
    fun removedEventCarriesTheLastSnapshotAndIsAbsentDuringItsCallback() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        val originalId = fixture.host.displays().monitors().single().id
        fixture.current = listOf(displaySample(1, width = 1024, height = 768))
        fixture.refresh()
        fixture.app.events.clear()
        fixture.app.topologyIds.clear()

        fixture.current = emptyList()
        fixture.refresh()

        val removed = fixture.app.events.single() as DisplayEvent.Removed
        assertEquals(originalId, removed.monitor.id)
        assertEquals(PhysicalSize(1024, 768), removed.monitor.sizePx)
        assertEquals(listOf(emptyList<MonitorId?>()), fixture.app.topologyIds)
        assertNull(fixture.host.displays().monitors().firstOrNull { it.id == originalId })
    }

    @Test
    fun identicalNotificationBatchIsCoalescedWithoutDuplicateEvents() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        fixture.current = listOf(displaySample(1), displaySample(2))

        fixture.host.enqueueDisplayRefresh()
        fixture.host.enqueueDisplayRefresh()
        fixture.host.dispatchPending(fixture.app)

        val added = fixture.app.events.single() as DisplayEvent.Added
        assertEquals(MonitorId("events-2"), added.monitor.id)
        assertEquals(2, fixture.readCount)
    }

    @Test
    fun removalAndArrivalBatchRetiresTheOldGenerationBeforeOneSample() {
        val initial = displaySample(1)
        val fixture = Fixture(listOf(initial))
        fixture.host.openDisplays()
        val originalId = fixture.host.displays().monitors().single().id
        val identity = checkNotNull(initial.identity)

        fixture.host.enqueueDisplayRefresh(
            Win32DisplayDeviceEvent(Win32DisplayDeviceChange.REMOVAL, identity),
        )
        fixture.host.enqueueDisplayRefresh(
            Win32DisplayDeviceEvent(Win32DisplayDeviceChange.ARRIVAL, identity),
        )
        fixture.host.dispatchPending(fixture.app)

        assertEquals(2, fixture.readCount)
        assertEquals(2, fixture.app.events.size)
        val added = fixture.app.events[0] as DisplayEvent.Added
        val removed = fixture.app.events[1] as DisplayEvent.Removed
        assertEquals(originalId, removed.monitor.id)
        assertTrue(added.monitor.id != originalId)
        val expectedTopologyIds: List<List<MonitorId?>> = listOf(
            listOf(added.monitor.id),
            listOf(added.monitor.id),
        )
        assertEquals(expectedTopologyIds, fixture.app.topologyIds)
        assertNull(fixture.host.currentDisplaySample(removed.monitor))
        assertEquals(identity, fixture.host.currentDisplaySample(added.monitor)?.identity)
    }

    @Test
    fun exitInsideADisplayCallbackStopsTheRemainingBatchAndFinishDropsIt() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        fixture.current = listOf(displaySample(2))
        fixture.app.onEvent = { fixture.host.exit() }

        fixture.refresh()
        assertEquals(1, fixture.app.events.size)
        assertTrue(fixture.app.events.single() is DisplayEvent.Added)

        fixture.host.finish(fixture.app)
        assertEquals(1, fixture.app.events.size)
        assertTrue(fixture.app.events.single() is DisplayEvent.Added)
    }

    @Test
    fun cancellationBetweenDisplayEventsStopsDelivery() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        fixture.current = listOf(displaySample(2))
        var checks = 0

        fixture.host.enqueueDisplayRefresh()
        fixture.host.dispatchPending(
            application = fixture.app,
            isCancelled = { ++checks >= 4 },
        )

        assertEquals(1, fixture.app.events.size)
        assertTrue(fixture.app.events.single() is DisplayEvent.Added)
        fixture.host.finish(fixture.app)
        assertEquals(1, fixture.app.events.size)
    }

    @Test
    fun finishDropsAQueuedRefreshWithoutSamplingOrSynthesizingRemoval() {
        val fixture = Fixture(listOf(displaySample(1)))
        fixture.host.openDisplays()
        val readsBeforeClose = fixture.readCount
        fixture.current = emptyList()
        fixture.host.enqueueDisplayRefresh()

        fixture.host.finish(fixture.app)

        assertEquals(readsBeforeClose, fixture.readCount)
        assertEquals(emptyList(), fixture.app.events)
        assertEquals(1, fixture.host.displays().monitors().size)
    }

    @Test
    fun queuedCallbackCannotResolveRemovalBeforeRefreshDispatch() {
        val mode = exclusiveMode(key = 7L)
        val initial = exclusiveSample(
            monitor = 1L,
            identity = "presence-a",
            modes = listOf(mode),
            current = mode,
        )
        val fixture = Fixture(listOf(initial))
        fixture.host.openDisplays()
        val monitor = fixture.host.displays().monitors().single()
        var freshReads = 0
        val resolver = Win32ExclusiveDisplayResolver(fixture.host.displayTracker) {
            freshReads++
            fixture.current
        }
        var resolutionCalls = 0
        fixture.app.onDevice = { event ->
            if (event is DeviceEvent.RawPointerMotion) {
                resolutionCalls++
                assertInvalidResult(
                    resolver.resolve(null, FullscreenMode.Exclusive(monitor, null)),
                )
            }
        }
        fixture.host.enqueue(
            Win32HostCommand.Device(DeviceEvent.RawPointerMotion(1.0, 1.0)),
        )

        fixture.host.enqueueDisplayRefresh(
            Win32DisplayDeviceEvent(Win32DisplayDeviceChange.REMOVAL, "presence-a"),
        )
        fixture.host.dispatchPending(fixture.app)

        assertEquals(1, resolutionCalls)
        assertEquals(0, freshReads)
    }

    private class Fixture(
        initial: List<Win32DisplaySample>,
    ) {
        var current: List<Win32DisplaySample> = initial
        var readCount: Int = 0
            private set

        private var nextIdentity = 1L
        private val tracker = Win32DisplayTracker(
            read = {
                readCount++
                current
            },
            allocateId = { MonitorId("events-${nextIdentity++}") },
        )
        val host = Win32Host(onWakeUp = {}, displayTracker = tracker)
        val app = RecordingApplication(host)

        fun refresh() {
            host.enqueueDisplayRefresh()
            host.dispatchPending(app)
        }
    }

    private class RecordingApplication(
        private val host: Win32Host,
    ) : Application {
        val events = mutableListOf<DisplayEvent>()
        val topologyIds = mutableListOf<List<MonitorId?>>()
        var windowCallbacks: Int = 0
            private set
        var onEvent: (DisplayEvent) -> Unit = {}
        var onDevice: (DeviceEvent) -> Unit = {}

        override fun onDeviceEvent(event: DeviceEvent) {
            onDevice(event)
            if (event !is DisplayEvent) return
            events += event
            topologyIds += host.displays().monitors().map { it.id }
            onEvent(event)
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            windowCallbacks++
        }
    }
}

private fun displaySample(
    monitor: Long,
    identity: String? = "event-display-$monitor",
    primary: Boolean = false,
    width: Int = 800,
    height: Int = 500,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    identity = identity,
    deviceName = "DISPLAY$monitor",
    primary = primary,
    left = 0,
    top = 0,
    right = width,
    bottom = height,
    sizePx = PhysicalSize(width, height),
    scale = ScaleFactor.ONE,
    modes = emptyList(),
    current = null,
)
