package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Boundary proofs for the native-scenario deadline oracle [observedWithinDeadline]. A transition
 * first observed after the phase deadline is late and must not pass a "within the deadline"
 * assertion; these tests pin the exact boundary so the call sites cannot drift back to a late-PASS.
 */
class AppKitDeadlineOracleTest {
    @Test
    fun observationBeforeDeadlineIsWithin() {
        assertTrue(observedWithinDeadline(observedAtNanos = 900L, phaseDeadlineNanos = 1_000L))
    }

    @Test
    fun observationExactlyAtDeadlineIsWithin() {
        assertTrue(observedWithinDeadline(observedAtNanos = 1_000L, phaseDeadlineNanos = 1_000L))
    }

    @Test
    fun observationOneNanosecondAfterDeadlineIsLate() {
        assertFalse(observedWithinDeadline(observedAtNanos = 1_001L, phaseDeadlineNanos = 1_000L))
    }

    @Test
    fun observationLongAfterDeadlineIsLate() {
        assertFalse(observedWithinDeadline(observedAtNanos = 5_000L, phaseDeadlineNanos = 1_000L))
    }

    @Test
    fun zeroDeadlineRejectsAnyPositiveObservation() {
        assertTrue(observedWithinDeadline(observedAtNanos = 0L, phaseDeadlineNanos = 0L))
        assertFalse(observedWithinDeadline(observedAtNanos = 1L, phaseDeadlineNanos = 0L))
    }

    // --- Fallback-eligibility branch proofs (allowsPointerLockFallback) ---

    @Test
    fun fallbackAllowedForGenuineNoCrossInjectionFailure() {
        // Focus verifiably stayed on B: A not key, B key, B still owns the lock, no focus events.
        assertTrue(
            allowsPointerLockFallback(aKey = false, bKey = true, bLocked = true, focusedA = false, focusedB = false),
        )
    }

    @Test
    fun fallbackForbiddenWhenFocusCrossedButLockReleaseIsLate() {
        // nativeCrossed=true, released=false (B still locked), both focus events arrived: focus
        // crossed but the lock release is late — must FAIL, never receive a fresh deadline.
        assertFalse(
            allowsPointerLockFallback(aKey = true, bKey = false, bLocked = true, focusedA = true, focusedB = true),
        )
    }

    @Test
    fun fallbackForbiddenWhenFocusCrossedButFocusEventsAreMissing() {
        // nativeCrossed=true, released=true, but neither focus event arrived — missing-event variant.
        assertFalse(
            allowsPointerLockFallback(aKey = true, bKey = false, bLocked = false, focusedA = false, focusedB = false),
        )
    }

    @Test
    fun fallbackForbiddenWhenFocusEventsArriveWhileBStillKeyAndLocked() {
        // A focus event arrived yet B is still key and still owns the lock: foreign/inconsistent
        // focus path — must FAIL, never receive a fresh deadline.
        assertFalse(
            allowsPointerLockFallback(aKey = false, bKey = true, bLocked = true, focusedA = true, focusedB = false),
        )
    }
}
