package org.graphiks.kadre.appkit

/**
 * The fullscreen state a window reports, tracked as an intent rather than read from the style mask.
 *
 * `-[NSWindow toggleFullScreen:]` animates and only adds `NSWindowStyleMaskFullScreen` when the
 * animation ends. At most one toggle is in flight: a contradictory request updates the latest intent
 * and waits for that transition instead of sending another toggle that AppKit could merge or drop.
 * When the current transition ends, a differing latest intent is reconciled with one new toggle.
 * A mask change with no toggle in flight is adopted as a system-driven transition.
 *
 * A refusal AppKit does not announce cannot be observed from here; the ones this backend knows about
 * are refused up front by `AppKitChrome.setFullscreen`. Likewise, a dropped toggle without a mask
 * edge cannot be distinguished from one that is still animating. If the system UI changes the mask
 * while a reconciliation toggle is in flight, the edge source is ambiguous too: AppKit can merge the
 * two transitions, and a later edge can be adopted as system-driven. The final native state remains
 * self-consistent, but an earlier request can be superseded; a new explicit request overrides it.
 */
internal class FullscreenIntent(requestedAtCreation: Boolean) {
    private var requested: Boolean = requestedAtCreation
    private var observed: Boolean = false
    // Creation sends its initial toggle directly; later immediate toggles go through request().
    private var toggleInFlight: Boolean = requestedAtCreation
    private var reconciliationRequested: Boolean = false

    val isRequested: Boolean get() = requested
    val isTransitionPending: Boolean get() = toggleInFlight

    /**
     * Records the latest intent. Returns `true` only when the caller must send a toggle immediately;
     * `false` means either a no-op or an intent deferred behind the toggle already in flight.
     */
    fun request(wantsFullscreen: Boolean): Boolean {
        if (wantsFullscreen == requested) return false
        requested = wantsFullscreen
        if (toggleInFlight) return false
        toggleInFlight = true
        return true
    }

    /**
     * Reconciles with the style mask. A mask edge completes the current toggle, if any. A differing
     * latest intent then arms exactly one reconciliation toggle; otherwise a change with no toggle
     * in flight is adopted as system-driven. Returns `true` only for a mask edge.
     */
    fun observe(reportedFullscreen: Boolean): Boolean {
        if (reportedFullscreen == observed) return false
        observed = reportedFullscreen
        if (toggleInFlight) {
            toggleInFlight = false
            if (requested != observed) {
                toggleInFlight = true
                reconciliationRequested = true
            }
        } else {
            requested = reportedFullscreen
        }
        return true
    }

    /** Returns `true` once for each reconciliation toggle the chrome must send. */
    fun consumeReconciliation(): Boolean {
        if (!reconciliationRequested) return false
        reconciliationRequested = false
        return true
    }
}
