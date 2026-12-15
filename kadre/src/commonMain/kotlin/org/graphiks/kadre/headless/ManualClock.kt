package org.graphiks.kadre.headless

import kotlin.time.Duration

/**
 * A clock that only moves when it is told to.
 *
 * The headless backend is deterministic by construction: time, events and surface transitions are
 * all driven by the caller. That is what makes it usable in CI, where no compositor exists, and it
 * is also the reason [HeadlessToolkit] takes this type rather than a system clock — a fake backend
 * that mixes simulated time with wall-clock time produces tests that pass on a fast machine and fail
 * on a loaded one.
 */
public class ManualClock(public var now: Duration = Duration.ZERO) {
    init {
        require(now >= Duration.ZERO) { "a manual clock cannot start in the past" }
    }

    /** Move forward by [duration]. Moving backwards is a programming error, not a platform quirk. */
    public fun advance(duration: Duration) {
        require(duration >= Duration.ZERO) { "cannot move a manual clock backwards, got $duration" }
        now += duration
    }

    /** Move to [deadline] if it is ahead of the current time, otherwise do nothing. */
    public fun advanceTo(deadline: Duration) {
        if (deadline > now) {
            now = deadline
        }
    }
}
