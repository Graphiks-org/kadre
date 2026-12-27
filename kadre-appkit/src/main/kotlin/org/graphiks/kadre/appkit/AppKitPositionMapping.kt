@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import org.graphiks.kffi.objc.CGDisplayBoundsTyped
import org.graphiks.kffi.objc.CGMainDisplayID
import org.graphiks.kadre.LogicalPosition

/**
 * Converts the contract's global top-left point space to AppKit's bottom-left screen space.
 *
 * Both spaces use points and share the main display as their origin. Other displays keep their
 * global positive or negative coordinates, so no backing-scale conversion belongs here.
 */
internal fun appKitTopLeft(position: LogicalPosition, mainDisplayHeight: Double): LogicalPosition? {
    if (!position.x.isFinite() || !position.y.isFinite()) return null
    if (!mainDisplayHeight.isFinite() || mainDisplayHeight <= 0.0) return null
    return LogicalPosition(position.x, mainDisplayHeight - position.y)
}

/** The flip constant belongs to CoreGraphics' main display, not to NSScreen array order. */
internal fun readMainDisplayHeight(): Double = Arena.ofConfined().use { arena ->
    CGDisplayBoundsTyped(arena, CGMainDisplayID()).size.height
}

/**
 * Converts an AppKit bottom-left frame origin back into the contract's global top-left point
 * space: the inverse of [appKitTopLeft]. For a frame whose bottom-left origin is
 * `(frameOriginX, frameOriginY)` and whose height is [frameHeight], the frame's top-left corner
 * sits at `(frameOriginX, mainDisplayHeight - frameOriginY - frameHeight)` in the global space.
 *
 * Returns `null` when any input is non-finite, the frame height is negative, or the main display
 * height is not strictly positive: invalid geometry must never fabricate an origin.
 */
internal fun appKitFrameOriginToLogicalTopLeft(
    frameOriginX: Double,
    frameOriginY: Double,
    frameHeight: Double,
    mainDisplayHeight: Double,
): LogicalPosition? {
    if (!frameOriginX.isFinite() || !frameOriginY.isFinite() || !frameHeight.isFinite()) return null
    if (frameHeight < 0.0) return null
    if (!mainDisplayHeight.isFinite() || mainDisplayHeight <= 0.0) return null
    return LogicalPosition(frameOriginX, mainDisplayHeight - frameOriginY - frameHeight)
}
