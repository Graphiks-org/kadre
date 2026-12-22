package org.graphiks.kadre.appkit

/**
 * The fullscreen state a window reports, tracked as an intent rather than read from the style mask.
 *
 * `-[NSWindow toggleFullScreen:]` animates and only adds `NSWindowStyleMaskFullScreen` when the
 * animation ends, so a request compared against the mask either repeats a toggle that is already in
 * flight or drops one. The intent is tracked instead, and reconciled with the mask only when the mask
 * *changes*: that is how a transition driven by the system UI rather than by this backend (green
 * button, Mission Control) is noticed, without mistaking an animation in flight for a refusal.
 *
 * A refusal AppKit does not announce cannot be observed from here; the ones this backend knows about
 * are refused up front by `AppKitChrome.setFullscreen`.
 */
internal class FullscreenIntent(requestedAtCreation: Boolean) {
    private var requested: Boolean = requestedAtCreation
    private var observed: Boolean = false

    val isRequested: Boolean get() = requested

    /**
     * Records a request and returns `true` when it has to reach AppKit. Asking for the state already
     * requested returns `false`: the call is then a no-op that keeps its word.
     */
    fun request(wantsFullscreen: Boolean): Boolean {
        if (wantsFullscreen == requested) return false
        requested = wantsFullscreen
        return true
    }

    /**
     * Reconciles with the style mask. Only a change of the mask says a transition has finished, so an
     * animation still in flight leaves the intent alone. Returns `true` only for that change, which
     * lets the chrome apply writes deferred during the transition.
     */
    fun observe(reportedFullscreen: Boolean): Boolean {
        if (reportedFullscreen == observed) return false
        observed = reportedFullscreen
        requested = reportedFullscreen
        return true
    }
}
