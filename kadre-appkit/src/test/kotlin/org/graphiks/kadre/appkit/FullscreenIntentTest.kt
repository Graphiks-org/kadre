package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fullscreen state machine, without AppKit: what is pinned here is when a request may reach the
 * platform and when it must wait for the single native toggle already in flight.
 */
class FullscreenIntentTest {
    @Test
    fun askingForTheStateAlreadyRequestedIsANoOp() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        assertFalse(intent.request(wantsFullscreen = false))
        assertTrue(intent.request(wantsFullscreen = true))
        assertFalse(intent.request(wantsFullscreen = true))
    }

    @Test
    fun aContradictoryRequestIsDeferredWhileAToggleIsInFlight() {
        val intent = FullscreenIntent(requestedAtCreation = false)
        assertTrue(intent.request(wantsFullscreen = true))

        assertFalse(intent.request(wantsFullscreen = false))
        assertTrue(intent.isTransitionPending)
        assertFalse(intent.isRequested)
        assertTrue(intent.observe(reportedFullscreen = true))
        assertTrue(intent.consumeReconciliation())
        assertTrue(intent.isTransitionPending)
    }

    @Test
    fun anAnimationInFlightDoesNotResetTheIntent() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        assertTrue(intent.request(wantsFullscreen = true))
        assertFalse(intent.observe(reportedFullscreen = false))

        assertTrue(intent.isRequested)
        assertFalse(intent.request(wantsFullscreen = true))
        assertFalse(intent.consumeReconciliation())
    }

    @Test
    fun aCompletedTransitionIsObserved() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        intent.request(wantsFullscreen = true)
        assertTrue(intent.observe(reportedFullscreen = true))

        assertTrue(intent.isRequested)
        assertFalse(intent.isTransitionPending)
        assertFalse(intent.consumeReconciliation())
        assertFalse(intent.request(wantsFullscreen = true))
    }

    @Test
    fun aTransitionDrivenByTheSystemIsNoticed() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        intent.request(wantsFullscreen = true)
        intent.observe(reportedFullscreen = true)
        intent.observe(reportedFullscreen = false)

        assertFalse(intent.isRequested)
        assertFalse(intent.request(wantsFullscreen = false))
        assertTrue(intent.request(wantsFullscreen = true))
    }

    @Test
    fun aWindowCreatedFullscreenReconcilesItsInitialToggle() {
        val intent = FullscreenIntent(requestedAtCreation = true)

        assertTrue(intent.isRequested)
        assertTrue(intent.isTransitionPending)
        assertFalse(intent.request(wantsFullscreen = true))
        assertFalse(intent.request(wantsFullscreen = false))
        assertTrue(intent.observe(reportedFullscreen = true))
        assertTrue(intent.consumeReconciliation())
        assertFalse(intent.isRequested)
    }

    @Test
    fun theLatestIntentNeedsOnlyOneNativeToggleAtATime() {
        val intent = FullscreenIntent(requestedAtCreation = false)
        assertTrue(intent.request(wantsFullscreen = true))
        assertFalse(intent.request(wantsFullscreen = false))
        assertFalse(intent.request(wantsFullscreen = true))

        assertTrue(intent.observe(reportedFullscreen = true))
        assertFalse(intent.consumeReconciliation())
        assertFalse(intent.isTransitionPending)
        assertTrue(intent.isRequested)

        assertTrue(intent.request(wantsFullscreen = false))
        assertTrue(intent.observe(reportedFullscreen = false))
        assertFalse(intent.consumeReconciliation())
        assertFalse(intent.isTransitionPending)
        assertFalse(intent.isRequested)
    }

    @Test
    fun aReassertedEnterWaitsForTheExitToggleThenReconciles() {
        val intent = FullscreenIntent(requestedAtCreation = false)
        assertTrue(intent.request(wantsFullscreen = true))
        assertFalse(intent.request(wantsFullscreen = false))
        assertTrue(intent.observe(reportedFullscreen = true))
        assertTrue(intent.consumeReconciliation())

        assertFalse(intent.request(wantsFullscreen = true))
        assertTrue(intent.isRequested)
        assertTrue(intent.observe(reportedFullscreen = false))
        assertTrue(intent.consumeReconciliation())
        assertTrue(intent.isRequested)
        assertTrue(intent.isTransitionPending)
    }
}
