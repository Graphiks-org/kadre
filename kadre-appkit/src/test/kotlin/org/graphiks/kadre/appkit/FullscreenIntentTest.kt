package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fullscreen state machine, without AppKit: what is pinned here is when a request may reach the
 * platform and when it must not, which is the difference between a truthful answer and a silent
 * downgrade.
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
    fun aContradictoryRequestInTheSameFrameStillReachesAppKit() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        assertTrue(intent.request(wantsFullscreen = true))
        // The first toggle is still animating; dropping this one would answer Success for nothing.
        assertTrue(intent.request(wantsFullscreen = false))
    }

    @Test
    fun anAnimationInFlightDoesNotResetTheIntent() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        assertTrue(intent.request(wantsFullscreen = true))
        intent.observe(reportedFullscreen = false)

        assertTrue(intent.isRequested)
        assertFalse(intent.request(wantsFullscreen = true))
    }

    @Test
    fun aCompletedTransitionIsObserved() {
        val intent = FullscreenIntent(requestedAtCreation = false)

        intent.request(wantsFullscreen = true)
        intent.observe(reportedFullscreen = true)

        assertTrue(intent.isRequested)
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
        // Without the reconciliation this request would have been answered Success and dropped.
        assertTrue(intent.request(wantsFullscreen = true))
    }

    @Test
    fun aWindowCreatedFullscreenStartsWithTheIntentSet() {
        val intent = FullscreenIntent(requestedAtCreation = true)

        assertTrue(intent.isRequested)
        assertFalse(intent.request(wantsFullscreen = true))
        assertTrue(intent.request(wantsFullscreen = false))
    }
}
