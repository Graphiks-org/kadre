package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

class Win32DisplayBoundsTest {
    @Test
    fun uniformScaleComputesPrimaryRelativeFractionalBounds() {
        val primary = sample(
            monitor = 1,
            primary = true,
            left = 100,
            top = -200,
            right = 1700,
            bottom = 880,
            scale = 1.5,
        )
        val secondary = sample(
            monitor = 2,
            left = -500,
            top = 400,
            right = 300,
            bottom = 1000,
            scale = 1.5,
        )

        val result = listOf(primary, secondary).withWin32LogicalBounds()

        assertEquals(
            LogicalBounds(
                origin = LogicalPosition(0.0, 0.0),
                size = LogicalSize(1600 / 1.5, 1080 / 1.5),
            ),
            result[0].bounds,
        )
        assertEquals(
            LogicalBounds(
                origin = LogicalPosition(-600 / 1.5, 600 / 1.5),
                size = LogicalSize(800 / 1.5, 600 / 1.5),
            ),
            result[1].bounds,
        )
    }

    @Test
    fun mixedScaleKeepsEveryBoundNull() {
        val result = listOf(
            sample(monitor = 1, primary = true, scale = 1.5),
            sample(monitor = 2, left = 800, right = 1600, scale = 1.0),
        ).withWin32LogicalBounds()

        assertTrue(result.all { it.bounds == null })
    }

    @Test
    fun missingPrimaryKeepsBoundsNull() {
        val result = listOf(sample(monitor = 1, left = 100, top = 200))
            .withWin32LogicalBounds()

        assertNull(result.single().bounds)
    }

    @Test
    fun nonFiniteScaleIsRejected() {
        val samples = listOf(sample(monitor = 1, primary = true, scale = Double.POSITIVE_INFINITY))

        assertFailsWith<IllegalArgumentException> { samples.withWin32LogicalBounds() }
    }

    @Test
    fun trackerPublishesBoundsInMonitorSnapshots() {
        val samples = listOf(
            sample(monitor = 1, primary = true, right = 1500, bottom = 1200, scale = 1.5),
        ).withWin32LogicalBounds()
        var nextId = 0L
        val tracker = Win32DisplayTracker(
            allocateId = { MonitorId("bounds-${++nextId}") },
            read = { samples },
        )

        assertEquals(samples.single().bounds, tracker.topology().monitors().single().bounds)
    }
}

private fun sample(
    monitor: Long,
    primary: Boolean = false,
    left: Int = 0,
    top: Int = 0,
    right: Int = 800,
    bottom: Int = 500,
    scale: Double = 1.0,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    identity = "test-display-$monitor",
    deviceName = "DISPLAY$monitor",
    primary = primary,
    left = left,
    top = top,
    right = right,
    bottom = bottom,
    sizePx = PhysicalSize(right - left, bottom - top),
    scale = ScaleFactor(scale),
    modes = emptyList(),
    current = null,
)
