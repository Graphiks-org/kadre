package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

class AppKitPositionMappingTest {
    @Test
    fun globalPrimaryCoordinatesCoverEveryScreenArrangement() {
        assertEquals(
            LogicalPosition(100.0, 1030.0),
            appKitTopLeft(LogicalPosition(100.0, 50.0), MAIN_HEIGHT),
        )
        assertEquals(
            LogicalPosition(100.0, 2080.0),
            appKitTopLeft(LogicalPosition(100.0, -1000.0), MAIN_HEIGHT),
        )
        assertEquals(
            LogicalPosition(-1900.0, 980.0),
            appKitTopLeft(LogicalPosition(-1900.0, 100.0), MAIN_HEIGHT),
        )
        assertEquals(
            LogicalPosition(50.0, -20.0),
            appKitTopLeft(LogicalPosition(50.0, 1100.0), MAIN_HEIGHT),
        )
    }

    @Test
    fun theGlobalPointMappingIsSymmetric() {
        val position = LogicalPosition(-1900.0, -1000.0)
        val appKit = appKitTopLeft(position, MAIN_HEIGHT)
        assertEquals(position, appKitTopLeft(requireNotNull(appKit), MAIN_HEIGHT))
    }

    @Test
    fun nonFinitePositionsAreRefused() {
        val positions = listOf(
            LogicalPosition(Double.NaN, 0.0),
            LogicalPosition(0.0, Double.NaN),
            LogicalPosition(Double.POSITIVE_INFINITY, 0.0),
            LogicalPosition(0.0, Double.NEGATIVE_INFINITY),
        )
        positions.forEach { position ->
            assertNull(appKitTopLeft(position, MAIN_HEIGHT), position.toString())
        }
    }

    @Test
    fun degenerateMainDisplayHeightsAreRefused() {
        val heights = listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)
        heights.forEach { height ->
            assertNull(appKitTopLeft(LogicalPosition(10.0, 20.0), height), height.toString())
        }
    }

    @Test
    fun frameOriginsConvertForRightAboveAndLeftDisplays() {
        // Expected origins are hand-computed from logicalY = H - frameOriginY - frameHeight,
        // never from the production function. They include negative X and negative Y origins.
        MONITOR_FIXTURES.drop(1).forEach { fixture ->
            assertEquals(
                fixture.expectedLogicalOrigin,
                appKitFrameOriginToLogicalTopLeft(
                    fixture.frameOriginX,
                    fixture.frameOriginY,
                    fixture.frameHeight,
                    MAIN_HEIGHT,
                ),
                fixture.toString(),
            )
        }
    }

    @Test
    fun thePrimaryFrameOriginConvertsToTheGlobalZero() {
        val primary = MONITOR_FIXTURES.first()
        assertEquals(
            LogicalPosition(0.0, 0.0),
            appKitFrameOriginToLogicalTopLeft(
                primary.frameOriginX,
                primary.frameOriginY,
                primary.frameHeight,
                MAIN_HEIGHT,
            ),
        )
    }

    @Test
    fun windowTopLeftRoundTripsFromEveryMonitorBounds() {
        for (fixture in MONITOR_FIXTURES) {
            val origin = fixture.expectedLogicalOrigin
            val target = LogicalPosition(origin.x + 24.0, origin.y + 32.0)
            assertTrue(
                target.x >= origin.x && target.x < origin.x + fixture.frameWidth &&
                    target.y >= origin.y && target.y < origin.y + fixture.frameHeight,
                "target $target must sit inside the fixture bounds starting at $origin",
            )
            val appKitPoint = requireNotNull(appKitTopLeft(target, MAIN_HEIGHT))
            // Simulate the native frame the window lands in: its top-left point is the AppKit
            // point, so the bottom-left frame origin sits one window height lower.
            val simulatedFrameOriginY = appKitPoint.y - WINDOW_HEIGHT
            assertEquals(
                target,
                appKitFrameOriginToLogicalTopLeft(
                    appKitPoint.x,
                    simulatedFrameOriginY,
                    WINDOW_HEIGHT,
                    MAIN_HEIGHT,
                ),
                fixture.toString(),
            )
        }
    }

    @Test
    fun theRightAboveRoundTripMatchesHandComputedPoints() {
        // Right/above monitor: raw frame origin (1920, 300), size 1440x900 at H = 1080, so its
        // logical origin is (1920, 1080 - 300 - 900) = (1920, -120). The debug target
        // (1944, -88) sits 24/32 points inside those bounds.
        val target = LogicalPosition(1944.0, -88.0)
        // Forward, by hand: AppKit top-left y = 1080 - (-88) = 1168.
        assertEquals(LogicalPosition(1944.0, 1168.0), appKitTopLeft(target, MAIN_HEIGHT))
        // A 200-point-high window lands with raw frame origin y = 1168 - 200 = 968; the inverse
        // must read the target back: 1080 - 968 - 200 = -88.
        assertEquals(
            target,
            appKitFrameOriginToLogicalTopLeft(1944.0, 968.0, WINDOW_HEIGHT, MAIN_HEIGHT),
        )
    }

    @Test
    fun backingScaleNeverRescalesTheLogicalPointSpace() {
        // The same raw frame sampled at scale 1 and at scale 2 keeps identical logical bounds;
        // only the rounded physical size changes. Mixed scales must not move logical points.
        val atScaleOne = captureScreenFrameGeometry(1920.0, 300.0, 1440.0, 900.0, ScaleFactor(1.0), MAIN_HEIGHT)
        val atScaleTwo = captureScreenFrameGeometry(1920.0, 300.0, 1440.0, 900.0, ScaleFactor(2.0), MAIN_HEIGHT)

        assertEquals(atScaleOne.bounds, atScaleTwo.bounds)
        assertEquals(LogicalPosition(1920.0, -120.0), atScaleTwo.bounds?.origin)
        assertEquals(PhysicalSize(1440, 900), atScaleOne.sizePx)
        assertEquals(PhysicalSize(2880, 1800), atScaleTwo.sizePx)
    }

    @Test
    fun invalidFrameOrMainHeightIsRejected() {
        val nonFinite = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        nonFinite.forEach { value ->
            assertNull(
                appKitFrameOriginToLogicalTopLeft(value, 0.0, 100.0, MAIN_HEIGHT),
                "frameOriginX=$value",
            )
            assertNull(
                appKitFrameOriginToLogicalTopLeft(0.0, value, 100.0, MAIN_HEIGHT),
                "frameOriginY=$value",
            )
            assertNull(
                appKitFrameOriginToLogicalTopLeft(0.0, 0.0, value, MAIN_HEIGHT),
                "frameHeight=$value",
            )
            assertNull(
                appKitFrameOriginToLogicalTopLeft(0.0, 0.0, 100.0, value),
                "mainDisplayHeight=$value",
            )
        }
        assertNull(
            appKitFrameOriginToLogicalTopLeft(0.0, 0.0, -1.0, MAIN_HEIGHT),
            "negative frame height",
        )
        assertNull(appKitFrameOriginToLogicalTopLeft(0.0, 0.0, 100.0, 0.0), "zero main display height")
        assertNull(
            appKitFrameOriginToLogicalTopLeft(0.0, 0.0, 100.0, -1080.0),
            "negative main display height",
        )
    }

    private data class MonitorFixture(
        val frameOriginX: Double,
        val frameOriginY: Double,
        val frameWidth: Double,
        val frameHeight: Double,
        val expectedLogicalOrigin: LogicalPosition,
    )

    private companion object {
        const val MAIN_HEIGHT = 1080.0
        const val WINDOW_HEIGHT = 200.0

        /**
         * Raw AppKit frames with their hand-computed logical origins at [MAIN_HEIGHT]:
         * logicalY = MAIN_HEIGHT - frameOriginY - frameHeight. Scales (1, 2, 1.5, 2) never
         * enter the point mapping; they only round the physical size.
         */
        val MONITOR_FIXTURES = listOf(
            MonitorFixture(0.0, 0.0, 1920.0, 1080.0, LogicalPosition(0.0, 0.0)),
            MonitorFixture(1920.0, 300.0, 1440.0, 900.0, LogicalPosition(1920.0, -120.0)),
            MonitorFixture(0.0, 1080.0, 1000.25, 800.5, LogicalPosition(0.0, -800.5)),
            MonitorFixture(-1280.0, 100.0, 1280.0, 1024.0, LogicalPosition(-1280.0, -44.0)),
        )
    }
}
