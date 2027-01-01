package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

class Win32DisplayTopologyTest {
    @Test
    fun initialBaselineHasStableNonNullIdsAndAnUnchangedRefreshIsSilent() {
        val current = listOf(sample(1, primary = true), sample(2))
        val tracker = tracker { current }

        val first = tracker.topology()
        assertEquals(
            listOf(MonitorId("test-1"), MonitorId("test-2")),
            first.monitors().map { it.id },
        )
        assertEquals(MonitorId("test-1"), first.primary?.id)
        assertSame(first, tracker.topology())
        assertEquals(emptyList(), tracker.refresh())
        assertSame(first, tracker.topology())
    }

    @Test
    fun refreshPublishesImmutableSnapshotsBeforeReturningChanges() {
        var current = listOf(sample(1), sample(2))
        val tracker = tracker { current }
        val before = tracker.topology()
        val unchanged = before.monitors()[1]

        current = listOf(sample(1, width = 1024, height = 768), sample(2), sample(3))
        val events = tracker.refresh()

        assertEquals(2, events.size)
        val changed = events[0] as DisplayEvent.Changed
        val added = events[1] as DisplayEvent.Added
        assertEquals(MonitorId("test-1"), changed.monitor.id)
        assertEquals(PhysicalSize(1024, 768), changed.monitor.sizePx)
        assertEquals(MonitorId("test-3"), added.monitor.id)

        val after = tracker.topology()
        assertNotSame(before, after)
        assertEquals(PhysicalSize(800, 500), before.monitors()[0].sizePx)
        assertEquals(PhysicalSize(1024, 768), after.monitors()[0].sizePx)
        assertSame(unchanged, after.monitors()[1])
        assertSame(changed.monitor, after.monitors()[0])
        assertSame(added.monitor, after.monitors()[2])
    }

    @Test
    fun removalCarriesTheLastSnapshotAndReplugGetsAFreshId() {
        var current = listOf(sample(1), sample(2))
        val tracker = tracker { current }
        val initial = tracker.topology()
        val originalId = initial.monitors()[0].id

        current = listOf(sample(1, width = 1024, height = 768), sample(2))
        tracker.refresh()
        val changedTopology = tracker.topology()
        current = listOf(sample(2))
        val removed = tracker.refresh().single() as DisplayEvent.Removed

        assertEquals(originalId, removed.monitor.id)
        assertEquals(PhysicalSize(1024, 768), removed.monitor.sizePx)
        assertNull(tracker.topology().monitors().firstOrNull { it.id == originalId })
        assertEquals(2, changedTopology.monitors().size)
        assertEquals(2, initial.monitors().size)

        current = listOf(sample(2), sample(1))
        val added = tracker.refresh().single() as DisplayEvent.Added
        assertTrue(added.monitor.id != originalId)
        assertEquals(MonitorId("test-3"), added.monitor.id)
        assertNull(tracker.currentSample(removed.monitor))
        assertEquals(1L, tracker.currentSample(added.monitor)?.monitor)
    }

    @Test
    fun sameBatchReplacementEmitsAdditionsBeforeRemovals() {
        var current = listOf(sample(1), sample(2))
        val tracker = tracker { current }
        val before = tracker.topology()
        val removedId = before.monitors()[0].id

        current = listOf(sample(2), sample(3))
        val events = tracker.refresh()

        assertEquals(2, events.size)
        assertTrue(events[0] is DisplayEvent.Added)
        assertTrue(events[1] is DisplayEvent.Removed)
        assertEquals(MonitorId("test-3"), (events[0] as DisplayEvent.Added).monitor.id)
        assertEquals(removedId, (events[1] as DisplayEvent.Removed).monitor.id)
    }

    @Test
    fun nativeOnlyChangesReuseThePortableSnapshotWithoutAnEvent() {
        val initialMode = nativeMode(key = 1, bits = 32)
        var current = listOf(sample(1, modes = listOf(initialMode), current = initialMode))
        val tracker = tracker { current }
        val before = tracker.topology()
        val snapshot = before.monitors().single()

        val replacementMode = nativeMode(key = 2, bits = 24)
        current = listOf(sample(1, modes = listOf(replacementMode), current = replacementMode))
        assertEquals(emptyList(), tracker.refresh())

        val after = tracker.topology()
        assertNotSame(before, after)
        assertSame(snapshot, after.monitors().single())
        assertEquals(2L, tracker.currentSample(snapshot)?.modes?.single()?.key)
    }

    @Test
    fun primaryOnlyChangePublishesTopologyWithoutAChangedEvent() {
        var current = listOf(sample(1, primary = true), sample(2))
        val tracker = tracker { current }
        val before = tracker.topology()
        assertEquals(MonitorId("test-1"), before.primary?.id)

        current = listOf(sample(1), sample(2, primary = true))
        assertEquals(emptyList(), tracker.refresh())

        val after = tracker.topology()
        assertNotSame(before, after)
        assertEquals(MonitorId("test-1"), before.primary?.id)
        assertEquals(MonitorId("test-2"), after.primary?.id)
        assertSame(before.monitors()[0], after.monitors()[0])
        assertSame(before.monitors()[1], after.monitors()[1])
    }

    @Test
    fun sameIdentityAcrossNativeHandlesRetainsThePortablePresence() {
        var current = listOf(sample(1, identity = "shared", deviceName = "DISPLAY"))
        val tracker = tracker { current }
        val original = tracker.topology().monitors().single()

        current = listOf(sample(2, identity = "shared", deviceName = "DISPLAY"))

        assertEquals(emptyList(), tracker.refresh())
        assertEquals(original.id, tracker.topology().monitors().single().id)
        assertEquals(2L, tracker.currentSample(original)?.monitor)
    }

    @Test
    fun sameHandleWithDifferentIdentityReplacesThePresenceEvenWhenValuesMatch() {
        var current = listOf(sample(1, identity = "identity-a", deviceName = "DISPLAY"))
        val tracker = tracker { current }
        val original = tracker.topology().monitors().single()

        current = listOf(sample(1, identity = "identity-b", deviceName = "DISPLAY"))
        val events = tracker.refresh()

        assertEquals(2, events.size)
        val added = events[0] as DisplayEvent.Added
        val removed = events[1] as DisplayEvent.Removed
        assertTrue(added.monitor.id != original.id)
        assertEquals(original.id, removed.monitor.id)
        assertNull(tracker.currentSample(removed.monitor))
        assertEquals("identity-b", tracker.currentSample(added.monitor)?.identity)
    }

    @Test
    fun retirementBeforeAnIdenticalSampleAllocatesAFreshGenerationAndRejectsTheOldOne() {
        val current = listOf(sample(1))
        val tracker = tracker { current }
        val original = tracker.topology().monitors().single()

        tracker.retire(checkNotNull(current.single().identity))

        assertNull(tracker.currentSample(original))
        assertTrue(tracker.currentSamples().isEmpty())
        val events = tracker.refresh()
        assertEquals(2, events.size)
        val added = events[0] as DisplayEvent.Added
        val removed = events[1] as DisplayEvent.Removed
        assertTrue(added.monitor.id != original.id)
        assertEquals(original.id, removed.monitor.id)
        assertNull(tracker.currentSample(removed.monitor))
        assertEquals(current.single().identity, tracker.currentSample(added.monitor)?.identity)
    }

    @Test
    fun initialAndRepeatedEmptyInventoriesAreSilent() {
        val tracker = tracker { emptyList() }

        val first = tracker.topology()

        assertTrue(first.monitors().isEmpty())
        assertNull(first.primary)
        assertSame(first, tracker.topology())
        assertEquals(emptyList(), tracker.refresh())
        assertSame(first, tracker.topology())
    }

    @Test
    fun duplicateIdentitiesAndNonCanonicalIdentitiesRetainTheLastGoodTopology() {
        var current = listOf(sample(1))
        val tracker = tracker { current }
        val before = tracker.topology()

        current = listOf(
            sample(1, identity = "shared"),
            sample(2, identity = "shared"),
        )
        assertFailsWith<IllegalArgumentException> { tracker.refresh() }
        assertSame(before, tracker.topology())

        current = listOf(sample(1, identity = null))
        assertFailsWith<IllegalArgumentException> { tracker.refresh() }
        assertSame(before, tracker.topology())

        current = listOf(sample(1, identity = "NOT-CANONICAL"))
        assertFailsWith<IllegalArgumentException> { tracker.refresh() }
        assertSame(before, tracker.topology())
    }

    @Test
    fun duplicateNativeHandlesRetainTheLastGoodTopology() {
        var current = listOf(sample(1))
        val tracker = tracker { current }
        val before = tracker.topology()

        current = listOf(sample(1), sample(1, identity = "test-display-2"))
        assertFailsWith<IllegalArgumentException> { tracker.refresh() }
        assertSame(before, tracker.topology())

        current = listOf(sample(1, width = 1024))
        val changed = tracker.refresh().single() as DisplayEvent.Changed
        assertEquals(PhysicalSize(1024, 500), changed.monitor.sizePx)
    }

    @Test
    fun readFailuresRetainTheLastGoodTopology() {
        var current = listOf(sample(1))
        var failure: RuntimeException? = null
        val tracker = tracker {
            failure?.let { throw it }
            current
        }
        val before = tracker.topology()

        failure = IllegalStateException("display disappeared")
        assertFailsWith<IllegalStateException> { tracker.refresh() }
        assertSame(before, tracker.topology())

        failure = null
        current = listOf(sample(1, width = 1024))
        assertEquals(1, tracker.refresh().size)
        assertNotSame(before, tracker.topology())
    }

    @Test
    fun invalidNativeModesRetainTheLastGoodTopology() {
        val valid = nativeMode(key = 1)
        var current = listOf(sample(1, modes = listOf(valid), current = valid))
        val tracker = tracker { current }
        val before = tracker.topology()

        val invalid = nativeMode(key = 2, hz = -1)
        current = listOf(sample(1, modes = listOf(valid, invalid), current = valid))

        assertFailsWith<IllegalArgumentException> { tracker.refresh() }
        assertSame(before, tracker.topology())
    }

    @Test
    fun earlierSnapshotsResolveOnlyWhileTheirPresenceIsCurrent() {
        var current = listOf(sample(1))
        val tracker = tracker { current }
        val original = tracker.topology().monitors().single()

        current = listOf(sample(1, width = 1024))
        tracker.refresh()
        assertEquals(1024, tracker.currentSample(original)?.sizePx?.width)

        current = emptyList()
        tracker.refresh()
        assertNull(tracker.currentSample(original))
    }

    @Test
    fun aForeignSnapshotDoesNotResolve() {
        val first = tracker(prefix = "first") { listOf(sample(1)) }
        val second = tracker(prefix = "second") { listOf(sample(1)) }
        val foreign = second.topology().monitors().single()

        assertNull(first.currentSample(foreign))
    }

    @Test
    fun closeDropsRefreshesWithoutSyntheticRemovals() {
        var current = listOf(sample(1))
        val tracker = tracker { current }
        val before = tracker.topology()

        tracker.close()
        tracker.close()
        current = emptyList()

        assertEquals(emptyList(), tracker.refresh())
        assertSame(before, tracker.topology())
        assertEquals(1, tracker.topology().monitors().size)
    }

    @Test
    fun videoModeMappingUsesExactMilliHertzAndValidatesNativeValues() {
        assertEquals(59_000, nativeMode(hz = 59).toVideoMode().refreshRateMilliHertz)
        assertEquals(0, nativeMode(hz = 0).toVideoMode().refreshRateMilliHertz)
        assertFailsWith<IllegalArgumentException> { nativeMode(hz = -1).toVideoMode() }
        assertFailsWith<IllegalArgumentException> { nativeMode(hz = Int.MAX_VALUE).toVideoMode() }
        assertFailsWith<IllegalArgumentException> { nativeMode(width = -1).toVideoMode() }
    }
}

private fun tracker(
    prefix: String = "test",
    read: () -> List<Win32DisplaySample>,
): Win32DisplayTracker {
    var nextIdentity = 1L
    return Win32DisplayTracker(
        read = read,
        allocateId = { MonitorId("$prefix-${nextIdentity++}") },
    )
}

private fun sample(
    monitor: Long,
    identity: String? = "test-display-$monitor",
    primary: Boolean = false,
    width: Int = 800,
    height: Int = 500,
    deviceName: String? = "DISPLAY$monitor",
    modes: List<Win32NativeVideoMode> = emptyList(),
    current: Win32NativeVideoMode? = null,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    identity = identity,
    deviceName = deviceName,
    primary = primary,
    left = 0,
    top = 0,
    right = width,
    bottom = height,
    sizePx = PhysicalSize(width, height),
    scale = ScaleFactor.ONE,
    modes = modes,
    current = current,
)

private fun nativeMode(
    key: Long = 1L,
    width: Int = 1920,
    height: Int = 1080,
    hz: Int = 60,
    bits: Int = 32,
): Win32NativeVideoMode = Win32NativeVideoMode(
    key = key,
    width = width,
    height = height,
    hz = hz,
    bits = bits,
)
