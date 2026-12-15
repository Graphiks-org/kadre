package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GeometryTest {
    @Test
    fun physicalToLogicalRoundTripsAtFractionalScale() {
        val scale = ScaleFactor(1.5)
        val physical = PhysicalSize(1920, 1080)

        val logical = physical.toLogical(scale)

        assertEquals(1280.0, logical.width, 1e-9)
        assertEquals(720.0, logical.height, 1e-9)
        assertEquals(physical, logical.toPhysical(scale))
    }

    @Test
    fun oneAndAQuarterScaleKeepsPixelCount() {
        val physical = PhysicalSize(1250, 750)
        val logical = physical.toLogical(ScaleFactor(1.25))

        assertEquals(1000.0, logical.width, 1e-9)
        assertEquals(600.0, logical.height, 1e-9)
    }

    @Test
    fun logicalToPhysicalRoundsAndDoesNotTruncate() {
        // 100.7 * 1.0 is 100.7: rounding gives 101, truncation gives 100. The library must round,
        // otherwise a logical layout drifts by one pixel per window and edges get clipped.
        assertEquals(PhysicalSize(101, 51), LogicalSize(100.7, 50.7).toPhysical(ScaleFactor.ONE))
        assertEquals(PhysicalSize(50, 27), LogicalSize(33.3, 17.8).toPhysical(ScaleFactor(1.5)))
    }

    @Test
    fun negativeSizesAreRejectedEagerly() {
        assertFailsWith<IllegalArgumentException> { PhysicalSize(-1, 720) }
        assertFailsWith<IllegalArgumentException> { LogicalSize(-0.5, 720.0) }
    }

    @Test
    fun scaleFactorMustBeStrictlyPositive() {
        assertFailsWith<IllegalArgumentException> { ScaleFactor(0.0) }
        assertFailsWith<IllegalArgumentException> { ScaleFactor(-2.0) }
    }

    @Test
    fun insetsDefaultToZero() {
        assertEquals(Insets.ZERO, Insets())
        assertEquals(0, Insets.ZERO.bottom)
    }

    @Test
    fun surfaceSizesNeverGoNegativeAfterConversion() {
        val size = LogicalSize(0.2, 0.2).toPhysical(ScaleFactor.ONE)

        assertEquals(PhysicalSize(0, 0), size)
        assertTrue(size.width >= 0 && size.height >= 0)
    }
}
