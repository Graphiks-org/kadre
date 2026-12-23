package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.LogicalPosition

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

    private companion object {
        const val MAIN_HEIGHT = 1080.0
    }
}
