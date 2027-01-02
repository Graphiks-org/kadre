package org.graphiks.kadre.appkit

import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalBounds
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

/**
 * The physical-bounds honesty rules of the AppKit display pass.
 *
 * The samples are injected, so none of this needs AppKit: what is checked is that physical bounds
 * derive from the exact logical ones only under a uniform scale, keep null in mixed-DPI topologies
 * rather than fabricating an origin, and round the origin the same way the physical size rounds.
 */
class AppKitPhysicalBoundsTest {

    private fun reading(
        address: Long,
        scale: Double,
        bounds: LogicalBounds? = LogicalBounds(LogicalPosition(0.0, 0.0), LogicalSize(800.0, 600.0)),
        sizePx: PhysicalSize = PhysicalSize(800, 600),
    ) = ScreenReading(
        address = address,
        name = "Screen $address",
        scale = ScaleFactor(scale),
        sizePx = sizePx,
        bounds = bounds,
    )

    @Test
    fun uniformScaleDerivesPhysicalBoundsFromTheExactLogicalOnes() {
        val readings = listOf(
            reading(
                address = 1, scale = 2.0,
                bounds = LogicalBounds(LogicalPosition(0.0, 0.0), LogicalSize(800.0, 600.0)),
                sizePx = PhysicalSize(1600, 1200),
            ),
            reading(
                address = 2, scale = 2.0,
                bounds = LogicalBounds(LogicalPosition(-400.0, 300.5), LogicalSize(500.0, 400.0)),
                sizePx = PhysicalSize(1000, 800),
            ),
        )

        val result = readings.withAppKitPhysicalBounds()

        assertEquals(
            PhysicalBounds(origin = PhysicalPosition(0, 0), size = PhysicalSize(1600, 1200)),
            result[0].boundsPx,
        )
        assertEquals(
            PhysicalBounds(
                origin = PhysicalPosition((-400.0 * 2.0).roundToInt(), (300.5 * 2.0).roundToInt()),
                size = PhysicalSize(1000, 800),
            ),
            result[1].boundsPx,
        )
    }

    @Test
    fun mixedScaleKeepsEveryPhysicalBoundNull() {
        val result = listOf(
            reading(address = 1, scale = 1.0),
            reading(address = 2, scale = 2.0),
        ).withAppKitPhysicalBounds()

        assertTrue(result.all { it.boundsPx == null },
            "mixed-DPI topologies must not fabricate a physical origin: $result")
    }

    @Test
    fun aReadingWithoutHonestLogicalBoundsKeepsPhysicalBoundsNull() {
        val result = listOf(reading(address = 1, scale = 2.0, bounds = null))
            .withAppKitPhysicalBounds()

        assertNull(result.single().boundsPx)
    }

    @Test
    fun fractionalScaleRoundsTheOriginLikeThePhysicalSize() {
        val result = listOf(
            reading(
                address = 1, scale = 1.5,
                bounds = LogicalBounds(LogicalPosition(100.25, -200.75), LogicalSize(800.0, 600.0)),
                sizePx = PhysicalSize(1200, 900),
            ),
        ).withAppKitPhysicalBounds()

        assertEquals(
            PhysicalBounds(
                origin = PhysicalPosition(
                    (100.25 * 1.5).roundToInt(),
                    (-200.75 * 1.5).roundToInt(),
                ),
                size = PhysicalSize(1200, 900),
            ),
            result.single().boundsPx,
        )
    }

    @Test
    fun anEmptyTopologyStaysEmpty() {
        assertTrue(emptyList<ScreenReading>().withAppKitPhysicalBounds().isEmpty())
    }

    @Test
    fun aNonPositiveScaleIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            listOf(reading(address = 1, scale = 0.0)).withAppKitPhysicalBounds()
        }
    }
}
