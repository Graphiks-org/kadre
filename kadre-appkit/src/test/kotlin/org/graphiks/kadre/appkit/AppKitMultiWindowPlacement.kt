package org.graphiks.kadre.appkit

import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize

internal data class MultiWindowFramePlacement(
    val positionA: LogicalPosition,
    val positionB: LogicalPosition,
)

/** Places full native frames in the contract's global top-left logical point space. */
internal fun placeMultiWindowFrames(
    display: LogicalBounds,
    frameSizeA: LogicalSize,
    frameSizeB: LogicalSize,
): MultiWindowFramePlacement {
    val precondition = geometryPrecondition(display, frameSizeA, frameSizeB)
    require(
        display.origin.x.isFinite() && display.origin.y.isFinite() &&
            display.size.width.isFinite() && display.size.width > 0.0 &&
            display.size.height.isFinite() && display.size.height > 0.0 &&
            frameSizeA.width.isFinite() && frameSizeA.width > 0.0 &&
            frameSizeA.height.isFinite() && frameSizeA.height > 0.0 &&
            frameSizeB.width.isFinite() && frameSizeB.width > 0.0 &&
            frameSizeB.height.isFinite() && frameSizeB.height > 0.0,
    ) { precondition }

    val left = display.origin.x + PREFERRED_MARGIN
    val top = display.origin.y + PREFERRED_MARGIN
    val right = display.origin.x + display.size.width
    val bottom = display.origin.y + display.size.height
    fun placementAt(x: Double, y: Double) = MultiWindowFramePlacement(
        positionA = LogicalPosition(left, top),
        positionB = LogicalPosition(x, y),
    )

    val horizontalExtra = right - (left + frameSizeA.width + frameSizeB.width)
    if (top + maxOf(frameSizeA.height, frameSizeB.height) <= bottom) {
        if (horizontalExtra >= PREFERRED_HORIZONTAL_GAP + PREFERRED_MARGIN) {
            return placementAt(left + frameSizeA.width + PREFERRED_HORIZONTAL_GAP, top)
        }
        // Keep A's 40-point leading margin so the existing x=15 fallback probe stays outside
        // the 20-point frame exclusion. Split only the gap and trailing margin adaptively.
        if (horizontalExtra >= 2.0 * COMPACT_MINIMUM_SPACE) {
            return placementAt(left + frameSizeA.width + horizontalExtra / 2.0, top)
        }
    }

    val verticalExtra = bottom - (top + frameSizeA.height + frameSizeB.height)
    if (left + maxOf(frameSizeA.width, frameSizeB.width) <= right) {
        if (verticalExtra >= PREFERRED_VERTICAL_GAP + PREFERRED_MARGIN) {
            return placementAt(left, top + frameSizeA.height + PREFERRED_VERTICAL_GAP)
        }
        if (verticalExtra >= 2.0 * COMPACT_MINIMUM_SPACE) {
            return placementAt(left, top + frameSizeA.height + verticalExtra / 2.0)
        }
    }
    throw IllegalArgumentException("$precondition; no non-overlapping horizontal or vertical layout fits")
}

private fun geometryPrecondition(
    display: LogicalBounds,
    frameSizeA: LogicalSize,
    frameSizeB: LogicalSize,
): String =
    "multi-window geometry precondition failed: " +
        "display origin=${display.origin} size=${display.size.width}x${display.size.height}, " +
        "actual native frame A=${frameSizeA.width}x${frameSizeA.height}, " +
        "actual native frame B=${frameSizeB.width}x${frameSizeB.height}; " +
        "fixed frames must be finite, positive, fully on screen, and non-overlapping"

private const val PREFERRED_MARGIN = 40.0
private const val PREFERRED_HORIZONTAL_GAP = 60.0
private const val PREFERRED_VERTICAL_GAP = 120.0
private const val COMPACT_MINIMUM_SPACE = 8.0
