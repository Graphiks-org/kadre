package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize

class AppKitMultiWindowPlacementTest {
    @Test
    fun compactLandscapeFitsFramesAndContentCentersUsingNativeHeight() {
        val display = displayBounds(1024.0, 768.0)

        val placement = placeMultiWindowFrames(display, FRAME_A, FRAME_B)

        assertEquals(
            MultiWindowFramePlacement(
                positionA = LogicalPosition(40.0, 40.0),
                positionB = LogicalPosition(692.0, 40.0),
            ),
            placement,
        )
        assertFrameOnScreen(display, placement.positionA, FRAME_A)
        assertFrameOnScreen(display, placement.positionB, FRAME_B)
        assertTrue(framesSeparated(placement, FRAME_A, FRAME_B))
        assertEquals(
            LogicalPosition(360.0, 308.0),
            contentCenter(placement.positionA, FRAME_A, CONTENT_A),
        )
        assertEquals(
            LogicalPosition(852.0, 188.0),
            contentCenter(placement.positionB, FRAME_B, CONTENT_B),
        )
        assertPointOnScreen(
            display,
            contentCenter(placement.positionA, FRAME_A, CONTENT_A),
        )
        assertPointOnScreen(
            display,
            contentCenter(placement.positionB, FRAME_B, CONTENT_B),
        )

        // At 768 points high, the existing AppKit fallback candidate (15, 384) maps to this same
        // logical point. A's retained 40-point leading margin keeps it outside the 20-point
        // exclusion around both frames, so the existing fallback hit-test remains meaningful.
        val fallback = LogicalPosition(15.0, 384.0)
        assertFalse(pointNearFrame(fallback, placement.positionA, FRAME_A))
        assertFalse(pointNearFrame(fallback, placement.positionB, FRAME_B))
    }

    @Test
    fun largeDisplayKeepsPreviousSideBySidePositions() {
        val display = displayBounds(1920.0, 1080.0)

        val placement = placeMultiWindowFrames(display, FRAME_A, FRAME_B)

        assertEquals(
            MultiWindowFramePlacement(
                positionA = LogicalPosition(40.0, 40.0),
                positionB = LogicalPosition(740.0, 40.0),
            ),
            placement,
        )
        assertFrameOnScreen(display, placement.positionA, FRAME_A)
        assertFrameOnScreen(display, placement.positionB, FRAME_B)
        assertTrue(framesSeparated(placement, FRAME_A, FRAME_B))
        assertEquals(
            LogicalPosition(900.0, 188.0),
            contentCenter(placement.positionB, FRAME_B, CONTENT_B),
        )
    }

    @Test
    fun narrowTallDisplayStacksBelowActualNativeFrame() {
        val display = displayBounds(800.0, 1200.0)

        val placement = placeMultiWindowFrames(display, FRAME_A, FRAME_B)

        assertEquals(
            MultiWindowFramePlacement(
                positionA = LogicalPosition(40.0, 40.0),
                positionB = LogicalPosition(40.0, 668.0),
            ),
            placement,
        )
        assertFrameOnScreen(display, placement.positionA, FRAME_A)
        assertFrameOnScreen(display, placement.positionB, FRAME_B)
        assertTrue(framesSeparated(placement, FRAME_A, FRAME_B))
        assertEquals(
            LogicalPosition(200.0, 816.0),
            contentCenter(placement.positionB, FRAME_B, CONTENT_B),
        )
        assertPointOnScreen(
            display,
            contentCenter(placement.positionB, FRAME_B, CONTENT_B),
        )
    }

    @Test
    fun impossibleGeometryFailsWithExplicitPrecondition() {
        val error = assertFailsWith<IllegalArgumentException> {
            placeMultiWindowFrames(displayBounds(800.0, 600.0), FRAME_A, FRAME_B)
        }

        val message = error.message.orEmpty()
        assertTrue(message.contains("multi-window geometry precondition"), message)
        assertTrue(message.contains("800.0x600.0"), message)
        assertTrue(message.contains("640.0x508.0"), message)
        assertTrue(message.contains("320.0x268.0"), message)
    }

    @Test
    fun displayOriginOffsetsTheWholePlacement() {
        val display = LogicalBounds(
            origin = LogicalPosition(1920.0, -120.0),
            size = LogicalSize(1920.0, 1080.0),
        )

        val placement = placeMultiWindowFrames(display, FRAME_A, FRAME_B)

        assertEquals(
            MultiWindowFramePlacement(
                positionA = LogicalPosition(1960.0, -80.0),
                positionB = LogicalPosition(2660.0, -80.0),
            ),
            placement,
        )
        assertFrameOnScreen(display, placement.positionA, FRAME_A)
        assertFrameOnScreen(display, placement.positionB, FRAME_B)
    }

    private fun displayBounds(width: Double, height: Double): LogicalBounds = LogicalBounds(
        origin = LogicalPosition(0.0, 0.0),
        size = LogicalSize(width, height),
    )

    private fun contentCenter(
        frameTopLeft: LogicalPosition,
        frameSize: LogicalSize,
        contentSize: LogicalSize,
    ): LogicalPosition {
        val titleBarHeight = frameSize.height - contentSize.height
        return LogicalPosition(
            frameTopLeft.x + frameSize.width / 2.0,
            frameTopLeft.y + titleBarHeight + contentSize.height / 2.0,
        )
    }

    private fun assertFrameOnScreen(
        display: LogicalBounds,
        topLeft: LogicalPosition,
        frameSize: LogicalSize,
    ) {
        assertTrue(
            topLeft.x >= display.origin.x &&
                topLeft.y >= display.origin.y &&
                topLeft.x + frameSize.width <= display.origin.x + display.size.width &&
                topLeft.y + frameSize.height <= display.origin.y + display.size.height,
            "frame at $topLeft with size $frameSize must fit inside $display",
        )
    }

    private fun assertPointOnScreen(display: LogicalBounds, point: LogicalPosition) {
        assertTrue(
            point.x >= display.origin.x &&
                point.y >= display.origin.y &&
                point.x <= display.origin.x + display.size.width &&
                point.y <= display.origin.y + display.size.height,
            "content center $point must be inside $display",
        )
    }

    private fun framesSeparated(
        placement: MultiWindowFramePlacement,
        frameA: LogicalSize,
        frameB: LogicalSize,
    ): Boolean {
        val a = placement.positionA
        val b = placement.positionB
        return a.x + frameA.width <= b.x ||
            b.x + frameB.width <= a.x ||
            a.y + frameA.height <= b.y ||
            b.y + frameB.height <= a.y
    }

    private fun pointNearFrame(
        point: LogicalPosition,
        frameTopLeft: LogicalPosition,
        frameSize: LogicalSize,
    ): Boolean {
        val margin = 20.0
        return point.x >= frameTopLeft.x - margin &&
            point.x <= frameTopLeft.x + frameSize.width + margin &&
            point.y >= frameTopLeft.y - margin &&
            point.y <= frameTopLeft.y + frameSize.height + margin
    }

    private companion object {
        val FRAME_A = LogicalSize(640.0, 508.0)
        val FRAME_B = LogicalSize(320.0, 268.0)
        val CONTENT_A = LogicalSize(640.0, 480.0)
        val CONTENT_B = LogicalSize(320.0, 240.0)
    }
}
