package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.MonitorId
import org.graphiks.kffi.wayland.managed.WaylandOutputMode
import org.graphiks.kffi.wayland.managed.WaylandOutputState
import org.graphiks.kffi.wayland.managed.WaylandWindowingException

class WaylandOutputTrackerTest {

    private class FakeBoundOutput : BoundOutput {
        var closed = false
        private val listeners = mutableListOf<(WaylandOutputState) -> Unit>()

        override fun addStateListener(listener: (WaylandOutputState) -> Unit): Revocable {
            listeners += listener
            return Revocable { listeners -= listener }
        }

        override fun close() {
            closed = true
        }

        fun deliver(state: WaylandOutputState) {
            listeners.toList().forEach { it(state) }
        }
    }

    private class Fixture(
        private val bindResult: (Int, Int) -> BoundOutput? = { _, _ -> FakeBoundOutput() },
        private val installWakeUp: Boolean = true,
    ) {
        val bindCalls = mutableListOf<Pair<Int, Int>>()
        val bindings = mutableListOf<Pair<Int, FakeBoundOutput>>()
        var roundtripResult = true
        var roundtripCalls = 0
        var onRoundtrip: () -> Unit = {}
        val failures = mutableListOf<String>()
        var wakeCalls = 0
        val tracker: WaylandOutputTracker

        init {
            tracker = WaylandOutputTracker(
                bindOutput = { name, version ->
                    bindCalls += name to version
                    bindResult(name, version)?.also { output ->
                        if (output is FakeBoundOutput) bindings += name to output
                    }
                },
                roundtrip = {
                    roundtripCalls++
                    onRoundtrip()
                    roundtripResult
                },
                reportFailure = { failures += it },
            )
            if (installWakeUp) tracker.installWakeUp { wakeCalls++ }
        }

        fun binding(name: Int, index: Int = 0): FakeBoundOutput =
            bindings.filter { it.first == name }[index].second
    }

    private fun sampleState(
        name: String,
        scale: Int,
        currentModeIndex: Int,
        width: Int = 1920,
        height: Int = 1080,
    ): WaylandOutputState = WaylandOutputState(
        geometryX = 0,
        geometryY = 0,
        physicalWidthMm = 300,
        physicalHeightMm = 200,
        subpixel = 0,
        transform = 0,
        scale = scale,
        name = name,
        description = "Sample output $name",
        modes = listOf(
            WaylandOutputMode(flags = 1, width = width, height = height, refreshMillihertz = 60_000),
            WaylandOutputMode(flags = 0, width = 1280, height = 720, refreshMillihertz = 50_000),
        ),
        currentModeIndex = currentModeIndex,
    )

    @Test
    fun upcallsOnlyRecordAndWake() {
        val fixture = Fixture()

        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.enqueueGlobalRemoved(7)
        fixture.tracker.enqueueState(7, sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))

        assertEquals(3, fixture.wakeCalls)
        assertTrue(fixture.bindCalls.isEmpty())
        assertEquals(0, fixture.roundtripCalls)
        assertTrue(fixture.failures.isEmpty())
    }

    @Test
    fun anAdditionBindsAtMostV4AndWaitsForTheFirstDone() {
        val fixture = Fixture()
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 4), fixture.bindCalls)
        assertEquals(1, fixture.roundtripCalls)
        assertTrue(fixture.tracker.drainBatch().isEmpty())
        assertTrue(fixture.tracker.topology.monitors().isEmpty())

        fixture.binding(7).deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        val events = fixture.tracker.drainBatch()

        assertEquals(1, events.size)
        val added = events.single() as DisplayEvent.Added
        assertEquals(MonitorId("wayland-output-1"), added.monitor.id)
        assertEquals("HEADLESS-1", added.monitor.name)
        assertEquals(1, fixture.tracker.topology.monitors().size)
    }

    @Test
    fun theDoneArrivingDuringTheBindRoundtripCompletesTheAdditionInTheSameDrain() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)

        val events = fixture.tracker.drainBatch()

        assertEquals(1, events.size)
        assertTrue(events.single() is DisplayEvent.Added)
        assertEquals(1, fixture.tracker.topology.monitors().size)
    }

    @Test
    fun theTopologyIsPublishedBeforeTheBatchEventsAreReturned() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)

        val events = fixture.tracker.drainBatch()

        assertEquals(1, fixture.tracker.topology.monitors().size)
        assertEquals(
            fixture.tracker.topology.monitors().single().id,
            (events.single() as DisplayEvent.Added).monitor.id,
        )
    }

    @Test
    fun anIdenticalDoneEmitsNothingAndAChangedDoneEmitsChangedUnderTheSameIdentity() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        val output = fixture.binding(7)
        output.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        assertTrue(fixture.tracker.drainBatch().isEmpty())

        output.deliver(sampleState("HEADLESS-1", scale = 2, currentModeIndex = 0))
        val events = fixture.tracker.drainBatch()

        assertEquals(1, events.size)
        val changed = events.single() as DisplayEvent.Changed
        assertEquals(MonitorId("wayland-output-1"), changed.monitor.id)
        assertEquals(2.0, changed.monitor.scale.value)
    }

    @Test
    fun aDuplicateAdditionWhileBoundIsIgnored() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalAdded(7)
        val events = fixture.tracker.drainBatch()

        assertTrue(events.isEmpty())
        assertEquals(listOf(7 to 4), fixture.bindCalls)
        assertEquals(1, fixture.tracker.topology.monitors().size)
    }

    @Test
    fun aFailedBindKeepsTheLastGoodTopologyAndReportsWithoutAPartialEvent() {
        val fixture = Fixture(bindResult = { name, _ -> if (name == 9) null else FakeBoundOutput() })
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalAdded(9)
        val events = fixture.tracker.drainBatch()

        assertTrue(events.isEmpty())
        assertEquals(1, fixture.failures.size)
        assertEquals(1, fixture.tracker.topology.monitors().size)
        assertEquals(MonitorId("wayland-output-1"), fixture.tracker.topology.monitors().single().id)
    }

    @Test
    fun aNullBindOnALiveGlobalIsReportedAndFailsTheInitialDrain() {
        val fixture = Fixture(bindResult = { _, _ -> null })
        fixture.tracker.enqueueGlobalAdded(7)

        assertFailsWith<WaylandWindowingException> {
            fixture.tracker.drainInitial()
        }

        assertEquals(1, fixture.failures.size)
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun aFailedRoundtripAfterBindClosesThePartialOutputAndReports() {
        val fixture = Fixture()
        fixture.roundtripResult = false
        fixture.tracker.enqueueGlobalAdded(7)

        val events = fixture.tracker.drainBatch()

        assertTrue(events.isEmpty())
        assertEquals(1, fixture.failures.size)
        assertTrue(fixture.binding(7).closed)
        assertTrue(fixture.tracker.topology.monitors().isEmpty())

        fixture.roundtripResult = true
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        val retried = fixture.tracker.drainBatch()

        assertEquals(1, retried.size)
        assertTrue(retried.single() is DisplayEvent.Added)
    }

    @Test
    fun aFailedInitialRoundtripFailsTheConnectionDrain() {
        val fixture = Fixture()
        fixture.roundtripResult = false
        fixture.tracker.enqueueGlobalAdded(7)

        assertFailsWith<WaylandWindowingException> {
            fixture.tracker.drainInitial()
        }

        assertEquals(1, fixture.failures.size)
        assertTrue(fixture.binding(7).closed)
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun aRuntimeFailureNeverErodesTheDeliveredBaseline() {
        val fixture = Fixture(bindResult = { name, _ -> if (name == 9) null else FakeBoundOutput() })
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalAdded(9)
        assertTrue(fixture.tracker.drainBatch().isEmpty())

        fixture.binding(7).deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        assertTrue(fixture.tracker.drainBatch().isEmpty())
        assertEquals(
            listOf(MonitorId("wayland-output-1")),
            fixture.tracker.topology.monitors().map { it.id },
        )
    }

    @Test
    fun anUnknownRemovalIsIgnored() {
        val fixture = Fixture()
        fixture.tracker.enqueueGlobalRemoved(42)

        val events = fixture.tracker.drainBatch()

        assertTrue(events.isEmpty())
        assertTrue(fixture.failures.isEmpty())
        assertTrue(fixture.bindCalls.isEmpty())
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun aRemovalClosesTheOutputAndEmitsRemovedWithTheLastKnownSnapshot() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        val output = fixture.binding(7)
        output.deliver(sampleState("HEADLESS-1", scale = 2, currentModeIndex = 0))
        fixture.tracker.enqueueGlobalRemoved(7)
        val events = fixture.tracker.drainBatch()

        assertTrue(output.closed)
        assertEquals(1, events.size)
        val removed = events.single() as DisplayEvent.Removed
        assertEquals(MonitorId("wayland-output-1"), removed.monitor.id)
        assertEquals(2.0, removed.monitor.scale.value)
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun removingAnOutputThatNeverCompletedItsAdditionEmitsNothing() {
        val fixture = Fixture()
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        val output = fixture.binding(7)
        fixture.tracker.enqueueGlobalRemoved(7)
        val events = fixture.tracker.drainBatch()

        assertTrue(output.closed)
        assertTrue(events.isEmpty())
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun anOutputBoundAgainUnderTheSameGlobalNameReceivesANewIdentity() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalRemoved(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalAdded(7)
        val events = fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 4, 7 to 4), fixture.bindCalls)
        assertEquals(1, events.size)
        val added = events.single() as DisplayEvent.Added
        assertEquals(MonitorId("wayland-output-2"), added.monitor.id)
    }

    @Test
    fun aSameBatchReplugEmitsOneAddedAndOneRemovedWithFreshIdentities() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalRemoved(7)
        fixture.tracker.enqueueGlobalAdded(7)
        val events = fixture.tracker.drainBatch()

        assertEquals(2, events.size)
        val added = events[0] as DisplayEvent.Added
        val removed = events[1] as DisplayEvent.Removed
        assertEquals(MonitorId("wayland-output-2"), added.monitor.id)
        assertEquals(MonitorId("wayland-output-1"), removed.monitor.id)
        assertEquals(
            listOf(MonitorId("wayland-output-2")),
            fixture.tracker.topology.monitors().map { it.id },
        )
    }

    @Test
    fun anAdditionRetractedWithinTheSameBatchIsNeverBound() {
        val fixture = Fixture()
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.enqueueGlobalRemoved(7)

        val events = fixture.tracker.drainBatch()

        assertTrue(fixture.bindCalls.isEmpty())
        assertTrue(events.isEmpty())
        assertTrue(fixture.failures.isEmpty())
    }

    @Test
    fun aRemovalDispatchedDuringTheBindRefreshRetractsTheAdditionQuietly() {
        lateinit var fixture: Fixture
        fixture = Fixture(
            bindResult = { name, _ ->
                // The bind refreshes the registry with its own roundtrip first; a removal
                // dispatched by that refresh makes the bind report the global as gone.
                fixture.tracker.enqueueGlobalRemoved(name)
                null
            },
        )
        fixture.tracker.enqueueGlobalAdded(7)

        val events = fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 4), fixture.bindCalls)
        assertTrue(events.isEmpty())
        assertTrue(fixture.failures.isEmpty())
        assertTrue(fixture.tracker.topology.monitors().isEmpty())
    }

    @Test
    fun anUnknownRemovalDoesNotBlockALaterAdditionOfTheSameName() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalRemoved(7)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalAdded(7)
        val events = fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 4), fixture.bindCalls)
        assertEquals(1, events.size)
        assertTrue(events.single() is DisplayEvent.Added)
    }

    @Test
    fun severalChangesInsideOneBatchCoalesceIntoOneFinalChanged() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.drainBatch()

        val output = fixture.binding(7)
        output.deliver(sampleState("HEADLESS-1", scale = 2, currentModeIndex = 0))
        output.deliver(sampleState("HEADLESS-1", scale = 3, currentModeIndex = 0))
        output.deliver(sampleState("HEADLESS-1", scale = 2, currentModeIndex = 0))
        val events = fixture.tracker.drainBatch()

        assertEquals(1, events.size)
        val changed = events.single() as DisplayEvent.Changed
        assertEquals(2.0, changed.monitor.scale.value)
    }

    @Test
    fun batchEventsFollowBindOrderForAdditionsAndDeliveredOrderForRemovals() {
        val fixture = Fixture()
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        fixture.tracker.enqueueGlobalAdded(8)
        fixture.tracker.enqueueGlobalAdded(9)
        fixture.tracker.drainBatch()

        fixture.tracker.enqueueGlobalRemoved(7)
        fixture.tracker.enqueueGlobalRemoved(9)
        fixture.tracker.enqueueGlobalAdded(10)
        fixture.tracker.enqueueGlobalAdded(11)
        val events = fixture.tracker.drainBatch()

        assertEquals(4, events.size)
        assertEquals(
            listOf(MonitorId("wayland-output-4"), MonitorId("wayland-output-5")),
            events.filterIsInstance<DisplayEvent.Added>().map { it.monitor.id },
        )
        assertEquals(
            listOf(MonitorId("wayland-output-1"), MonitorId("wayland-output-3")),
            events.filterIsInstance<DisplayEvent.Removed>().map { it.monitor.id },
        )
        assertTrue(events[0] is DisplayEvent.Added && events[1] is DisplayEvent.Added)
        assertTrue(events[2] is DisplayEvent.Removed && events[3] is DisplayEvent.Removed)
    }

    @Test
    fun aThrowingBindIsReportedLeavesNoPartialTopologyAndAllowsARetry() {
        var fail = true
        val fixture = Fixture(
            bindResult = { _, _ ->
                if (fail) throw WaylandWindowingException("wl_display roundtrip failed while resolving 'wl_output'")
                else FakeBoundOutput()
            },
        )
        fixture.tracker.enqueueGlobalAdded(7)

        val events = fixture.tracker.drainBatch()

        assertTrue(events.isEmpty())
        assertEquals(listOf("wl_display roundtrip failed while resolving 'wl_output'"), fixture.failures)
        assertTrue(fixture.tracker.topology.monitors().isEmpty())

        fail = false
        fixture.onRoundtrip = {
            fixture.bindings.lastOrNull()?.second
                ?.deliver(sampleState("HEADLESS-1", scale = 1, currentModeIndex = 0))
        }
        fixture.tracker.enqueueGlobalAdded(7)
        val retried = fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 4, 7 to 4), fixture.bindCalls)
        assertEquals(1, retried.size)
        val added = retried.single() as DisplayEvent.Added
        assertEquals(MonitorId("wayland-output-1"), added.monitor.id)
    }

    @Test
    fun additionsClampBindsToTheirAdvertisedGlobalVersions() {
        val fixture = Fixture()
        fixture.tracker.enqueueGlobalAdded(7, advertisedVersion = 2)
        fixture.tracker.enqueueGlobalAdded(8, advertisedVersion = 3)
        fixture.tracker.enqueueGlobalAdded(9, advertisedVersion = 5)

        fixture.tracker.drainBatch()

        assertEquals(listOf(7 to 2, 8 to 3, 9 to 4), fixture.bindCalls)
    }

    @Test
    fun installingWakeUpAfterAnUpcallWakesForTheQueuedEvent() {
        val fixture = Fixture(installWakeUp = false)
        fixture.tracker.enqueueGlobalAdded(7)

        assertEquals(0, fixture.wakeCalls)
        fixture.tracker.installWakeUp { fixture.wakeCalls++ }

        assertEquals(1, fixture.wakeCalls)
    }
}
