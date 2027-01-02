package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * The global display geometry contract of [Monitor.bounds].
 *
 * The first fake implements [Monitor] without overriding `bounds`, like every backend that
 * cannot sample global geometry: it compiles unchanged against the new member and must report
 * `null`, never a fabricated origin. The second test pins the exactness promise: bounds keep
 * the fractional logical size of the native sample instead of a value derived back from the
 * rounded physical size.
 */
class MonitorGeometryTest {
    @Test
    fun aMonitorWithoutAnOverrideReportsNoGlobalGeometry() {
        val monitor = FakeMonitorWithoutBoundsOverride()

        assertNull(
            monitor.bounds,
            "a backend that cannot honestly provide global geometry must answer null, not (0, 0)",
        )
    }

    @Test
    fun exactBoundsRetainTheirFractionalLogicalSize() {
        val expected = LogicalBounds(
            origin = LogicalPosition(0.0, -800.5),
            size = LogicalSize(1000.25, 800.5),
        )
        val monitor: Monitor = object : Monitor {
            override val name: String? = "fractional"
            override val sizePx: PhysicalSize = PhysicalSize(1500, 1201)
            override val scale: ScaleFactor = ScaleFactor(1.5)
            override val bounds: LogicalBounds = expected
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertEquals(expected, monitor.bounds)
        assertEquals(LogicalPosition(0.0, -800.5), monitor.bounds?.origin)
        assertEquals(LogicalSize(1000.25, 800.5), monitor.bounds?.size)
    }

    @Test
    fun aMonitorWithoutAnOverrideReportsNoPhysicalGeometry() {
        val monitor = FakeMonitorWithoutBoundsOverride()

        assertNull(
            monitor.boundsPx,
            "a backend that cannot honestly provide physical geometry must answer null, not (0, 0)",
        )
    }

    @Test
    fun exactPhysicalBoundsRetainTheirWholePixelValues() {
        val expected = PhysicalBounds(
            origin = PhysicalPosition(-600, 900),
            size = PhysicalSize(1500, 1201),
        )
        val monitor: Monitor = object : Monitor {
            override val name: String? = "physical"
            override val sizePx: PhysicalSize = PhysicalSize(1500, 1201)
            override val scale: ScaleFactor = ScaleFactor(1.5)
            override val boundsPx: PhysicalBounds = expected
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertEquals(expected, monitor.boundsPx)
        assertEquals(PhysicalPosition(-600, 900), monitor.boundsPx?.origin)
        assertEquals(PhysicalSize(1500, 1201), monitor.boundsPx?.size)
    }

    @Test
    fun snapshotEqualityCoversPhysicalBounds() {
        val base = MonitorSnapshot(
            id = MonitorId("display-1"), name = "display",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = emptyList(), currentMode = null,
        )
        val physical = PhysicalBounds(PhysicalPosition(0, 0), PhysicalSize(1920, 1080))
        val withPhysical = MonitorSnapshot(
            id = MonitorId("display-1"), name = "display",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = emptyList(), currentMode = null,
            bounds = null, boundsPx = physical,
        )
        val samePhysical = MonitorSnapshot(
            id = MonitorId("display-1"), name = "display",
            sizePx = PhysicalSize(1920, 1080), scale = ScaleFactor.ONE,
            modes = emptyList(), currentMode = null,
            bounds = null, boundsPx = physical,
        )

        assertNull(base.boundsPx)
        assertNotEquals(base, withPhysical)
        assertEquals(withPhysical, samePhysical)
        assertEquals(withPhysical.hashCode(), samePhysical.hashCode())
        assertEquals(physical, withPhysical.boundsPx)
    }
}

/** A [Monitor] that implements only the pre-existing members, with no `bounds` override. */
private class FakeMonitorWithoutBoundsOverride : Monitor {
    override val name: String? = "fake"
    override val sizePx: PhysicalSize = PhysicalSize(1920, 1080)
    override val scale: ScaleFactor = ScaleFactor.ONE
    override fun videoModes(): List<VideoMode> = emptyList()
    override fun currentVideoMode(): VideoMode? = null
}
