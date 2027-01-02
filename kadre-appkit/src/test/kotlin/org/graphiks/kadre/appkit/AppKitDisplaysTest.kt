package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalBounds
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

/**
 * The stability of the handles `DisplayTopology` hands out.
 *
 * The samples are injected, so none of this needs AppKit: what is checked is the contract promise
 * that a [org.graphiks.kadre.Monitor] stays the same object for as long as the topology keeps that
 * display, which is what lets a consumer key a map on it.
 */
class AppKitDisplaysTest {
    private var reading: List<ScreenReading> = emptyList()
    private val displays = AppKitDisplays { reading }

    @Test
    fun aHandleSurvivesRepeatedQueries() {
        reading = listOf(screen(address = 1), screen(address = 2))
        val first = displays.monitors()
        val second = displays.monitors()

        assertEquals(2, second.size)
        assertSame(first[0], second[0])
        assertSame(first[1], second[1])
    }

    @Test
    fun aModeChangeUpdatesTheHandleInsteadOfReplacingIt() {
        reading = listOf(screen(address = 1, width = 800, height = 600))
        val before = displays.monitors().single()

        reading = listOf(screen(address = 1, width = 1024, height = 768))
        val after = displays.monitors().single()

        assertSame(before, after)
        assertEquals(PhysicalSize(1024, 768), after.sizePx)
    }

    @Test
    fun anUnpluggedScreenLosesItsHandleAndTheOthersKeepTheirs() {
        reading = listOf(screen(address = 1), screen(address = 2))
        val first = displays.monitors()
        val kept = first[1]

        reading = listOf(screen(address = 2))
        val remaining = displays.monitors()

        assertEquals(1, remaining.size)
        assertSame(kept, remaining.single())
        assertTrue(remaining.none { it === first[0] })
    }

    @Test
    fun aRepluggedScreenGetsANewHandle() {
        reading = listOf(screen(address = 1))
        val before = displays.monitors().single()

        reading = emptyList()
        assertEquals(emptyList(), displays.monitors())

        reading = listOf(screen(address = 1))
        val after = displays.monitors().single()

        assertNotSame(before, after)
        assertEquals(before.sizePx, after.sizePx)
    }

    @Test
    fun thePrimaryMonitorIsTheFirstOfTheList() {
        reading = listOf(screen(address = 7), screen(address = 9))

        assertSame(displays.monitors().first(), displays.primary)
    }

    @Test
    fun boundsAreExposedOnTheHandle() {
        val bounds = LogicalBounds(LogicalPosition(1920.0, -120.0), LogicalSize(1440.0, 900.0))
        reading = listOf(screen(address = 1, bounds = bounds))

        assertEquals(bounds, displays.monitors().single().bounds)
    }

    @Test
    fun physicalBoundsAreExposedOnTheHandle() {
        val boundsPx = PhysicalBounds(PhysicalPosition(3840, -240), PhysicalSize(2880, 1800))
        reading = listOf(screen(address = 1, boundsPx = boundsPx))

        assertEquals(boundsPx, displays.monitors().single().boundsPx)
    }

    @Test
    fun aMonitorWithoutSampledGeometryReportsNull() {
        reading = listOf(screen(address = 1))

        assertNull(displays.monitors().single().bounds)
        assertNull(displays.monitors().single().boundsPx)
    }

    @Test
    fun aGeometryChangeRefreshesBoundsOnTheSameHandle() {
        val before = LogicalBounds(LogicalPosition(1920.0, -120.0), LogicalSize(1440.0, 900.0))
        reading = listOf(screen(address = 1, bounds = before))
        val handle = displays.monitors().single()

        val after = LogicalBounds(LogicalPosition(0.0, -800.5), LogicalSize(1000.25, 800.5))
        reading = listOf(screen(address = 1, bounds = after))
        val refreshed = displays.monitors().single()

        assertSame(handle, refreshed)
        assertEquals(after, refreshed.bounds)
    }

    @Test
    fun theCompleteFrameIsCapturedAtomicallyForEveryArrangement() {
        // H = 1080. Expected origins are hand-computed as H - frameOriginY - frameHeight and
        // expected sizePx as round(frameSize * scale); the logical size is the exact frame size.
        assertGeometry(
            frameOriginX = 0.0,
            frameOriginY = 0.0,
            frameWidth = 1920.0,
            frameHeight = 1080.0,
            scale = 1.0,
            expectedOrigin = LogicalPosition(0.0, 0.0),
            expectedSize = LogicalSize(1920.0, 1080.0),
            expectedSizePx = PhysicalSize(1920, 1080),
        )
        assertGeometry(
            frameOriginX = 1920.0,
            frameOriginY = 300.0,
            frameWidth = 1440.0,
            frameHeight = 900.0,
            scale = 2.0,
            expectedOrigin = LogicalPosition(1920.0, -120.0),
            expectedSize = LogicalSize(1440.0, 900.0),
            expectedSizePx = PhysicalSize(2880, 1800),
        )
        assertGeometry(
            frameOriginX = 0.0,
            frameOriginY = 1080.0,
            frameWidth = 1000.25,
            frameHeight = 800.5,
            scale = 1.5,
            expectedOrigin = LogicalPosition(0.0, -800.5),
            expectedSize = LogicalSize(1000.25, 800.5),
            expectedSizePx = PhysicalSize(1500, 1201),
        )
        assertGeometry(
            frameOriginX = -1280.0,
            frameOriginY = 100.0,
            frameWidth = 1280.0,
            frameHeight = 1024.0,
            scale = 2.0,
            expectedOrigin = LogicalPosition(-1280.0, -44.0),
            expectedSize = LogicalSize(1280.0, 1024.0),
            expectedSizePx = PhysicalSize(2560, 2048),
        )
    }

    @Test
    fun theExactLogicalSizeIsNotDerivedFromTheRoundedPhysicalSize() {
        // 1000.25x800.5 at scale 1.5 rounds to 1500x1201 px; deriving the logical size back from
        // those pixels would give 1000.0x800.66..., not the sampled 1000.25x800.5.
        val geometry = captureScreenFrameGeometry(0.0, 1080.0, 1000.25, 800.5, ScaleFactor(1.5), MAIN_HEIGHT)

        assertEquals(PhysicalSize(1500, 1201), geometry.sizePx)
        val bounds = requireNotNull(geometry.bounds)
        assertEquals(LogicalSize(1000.25, 800.5), bounds.size)
        assertNotEquals(geometry.sizePx.toLogical(ScaleFactor(1.5)), bounds.size)
    }

    @Test
    fun anInvalidFrameOriginYieldsNullBoundsWithoutFabricatingZero() {
        val geometry = captureScreenFrameGeometry(Double.NaN, 300.0, 1440.0, 900.0, ScaleFactor(2.0), MAIN_HEIGHT)

        assertNull(geometry.bounds)
        assertEquals(PhysicalSize(2880, 1800), geometry.sizePx)
    }

    private fun assertGeometry(
        frameOriginX: Double,
        frameOriginY: Double,
        frameWidth: Double,
        frameHeight: Double,
        scale: Double,
        expectedOrigin: LogicalPosition,
        expectedSize: LogicalSize,
        expectedSizePx: PhysicalSize,
    ) {
        val geometry = captureScreenFrameGeometry(
            frameOriginX,
            frameOriginY,
            frameWidth,
            frameHeight,
            ScaleFactor(scale),
            MAIN_HEIGHT,
        )
        val label = "frame (${frameOriginX}, ${frameOriginY}) ${frameWidth}x$frameHeight @ $scale"
        assertEquals(expectedSizePx, geometry.sizePx, "sizePx of $label")
        val bounds = requireNotNull(geometry.bounds) { "bounds of $label" }
        assertEquals(expectedOrigin, bounds.origin, "origin of $label")
        assertEquals(expectedSize, bounds.size, "size of $label")
    }

    private fun screen(
        address: Long,
        width: Int = 800,
        height: Int = 500,
        name: String = "Screen $address",
        bounds: LogicalBounds? = null,
        boundsPx: PhysicalBounds? = null,
    ) = ScreenReading(
        address = address,
        name = name,
        scale = ScaleFactor(1.0),
        sizePx = PhysicalSize(width, height),
        bounds = bounds,
        boundsPx = boundsPx,
    )

    private companion object {
        const val MAIN_HEIGHT = 1080.0
    }
}
