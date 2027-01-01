package org.graphiks.kadre.win32

/** The application-level edge emitted when visible, uncloaked HWND ownership changes. */
internal enum class Win32SuspendTransition {
    SUSPENDED,
    RESUMED,
}

/**
 * Pure Win32 suspend policy, synchronized by [Win32SuspendController].
 *
 * The application is suspended only when no owned HWND is both visible and uncloaked. Power
 * notifications and intra-application focus are deliberately not inputs: machine suspend is not
 * window occlusion. [visibleWindowChanged] returns an edge only when that derived state changes.
 */
internal class Win32SuspendTransitions(
    initialSuspended: Boolean,
) {
    private var suspended: Boolean = initialSuspended

    fun currentSuspended(): Boolean = suspended

    fun visibleWindowChanged(hasVisibleUncloakedWindow: Boolean): Win32SuspendTransition? {
        val nowSuspended = !hasVisibleUncloakedWindow
        if (nowSuspended == suspended) return null
        suspended = nowSuspended
        return if (nowSuspended) {
            Win32SuspendTransition.SUSPENDED
        } else {
            Win32SuspendTransition.RESUMED
        }
    }
}
