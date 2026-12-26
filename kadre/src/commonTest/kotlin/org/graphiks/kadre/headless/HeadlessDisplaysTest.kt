package org.graphiks.kadre.headless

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
}
