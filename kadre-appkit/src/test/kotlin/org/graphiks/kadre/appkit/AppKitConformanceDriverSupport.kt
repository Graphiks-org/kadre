package org.graphiks.kadre.appkit

import kotlin.math.abs
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kffi.objc.appkit.AppKitWindowGeometryReadResult

/**
 * Test-only support for the AppKit conformance driver's native window identity and geometry
 * readback. Internal to the test source set: no production code and no public ABI surface.
 */

/** Result of a title selection: the unique match, or null when zero or duplicate matches exist. */
internal data class TitleSelection<T>(val match: T?, val matchCount: Int)

/**
 * Selects the single item whose title equals [targetTitle]. Exactly one match is required: zero or
 * duplicate matches select nothing (never an index-0 fallback), so an ambiguous lookup can never
 * resize, move or read another window. [matchCount] carries the diagnostics.
 */
internal fun <T> selectExactlyOneByTitle(
    items: List<T>,
    titleOf: (T) -> String?,
    targetTitle: String,
): TitleSelection<T> {
    val matches = items.filter { titleOf(it) == targetTitle }
    return TitleSelection(if (matches.size == 1) matches.single() else null, matches.size)
}

/** Result of bounded geometry polling: the last raw read plus attempt/timeout metadata. */
internal data class PollResult(
    val lastRead: AppKitWindowGeometryReadResult?,
    val attempts: Int,
    val timedOut: Boolean,
    val elapsedNanos: Long,
)

/**
 * The single strict coordinate predicate shared by bounded polling and the final native assertion:
 * only a nonnull [AppKitWindowGeometryReadResult.Read] whose bounds lie strictly within 1.0 point
 * of [target] on both axes matches; exactly 1.0, greater distances and NaN never match.
 */
internal fun geometryReadMatchesTarget(
    read: AppKitWindowGeometryReadResult?,
    target: LogicalPosition,
): Boolean {
    val bounds = (read as? AppKitWindowGeometryReadResult.Read)?.bounds ?: return false
    return abs(bounds.x - target.x) < 1.0 && abs(bounds.y - target.y) < 1.0
}

/**
 * Bounded geometry polling with injected clock, turn, read and sleep functions. [timeoutNanos] is
 * a duration measured from the helper start, not an absolute deadline. The run loop turns before
 * every read so a pending Window Server publication can land. After each read the elapsed time is
 * computed FIRST: a read that completes at or after the budget times out — the deadline wins ties —
 * even when its geometry matches, and a match is accepted only while elapsed < [timeoutNanos].
 * Sleep requests are clamped to the remaining budget, but turn/read execution itself takes real
 * time and can overshoot; such late reads time out. On timeout the LAST raw read plus attempt and
 * timeout metadata is still returned; timeout is never converted to success.
 */
internal fun pollGeometryUntil(
    target: LogicalPosition,
    timeoutNanos: Long,
    intervalNanos: Long,
    nowNanos: () -> Long,
    turnRunLoop: () -> Unit,
    read: () -> AppKitWindowGeometryReadResult,
    sleepNanos: (Long) -> Unit,
): PollResult {
    require(timeoutNanos >= 0L) { "timeoutNanos must be non-negative" }
    require(intervalNanos > 0L) { "intervalNanos must be positive so the clock can advance" }
    val start = nowNanos()
    var attempts = 0
    while (true) {
        turnRunLoop()
        val current = read()
        attempts++
        val elapsed = nowNanos() - start
        if (elapsed >= timeoutNanos) {
            // The deadline wins ties: a read completing at or after the budget times out even when
            // its geometry matches; the last raw read and attempt metadata are still returned.
            return PollResult(current, attempts, timedOut = true, elapsedNanos = elapsed)
        }
        if (geometryReadMatchesTarget(current, target)) {
            return PollResult(current, attempts, timedOut = false, elapsedNanos = elapsed)
        }
        // Clamp the sleep request to the remaining budget; turn/read execution can still overshoot.
        sleepNanos(minOf(intervalNanos, timeoutNanos - elapsed))
    }
}
