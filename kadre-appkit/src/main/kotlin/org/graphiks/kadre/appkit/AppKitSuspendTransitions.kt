package org.graphiks.kadre.appkit

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The derived suspend/resume edge emitted when the combined cause state actually changes. */
internal enum class AppKitSuspendTransition {
    SUSPENDED,
    RESUMED,
}

/**
 * Isolated suspend state machine for the AppKit backend.
 *
 * The derived suspended state is `hidden || occluded`: hide and occlusion are independent causes,
 * and the machine recomputes the derived state after every cause update. It returns
 * [AppKitSuspendTransition.SUSPENDED] or [AppKitSuspendTransition.RESUMED] only when the derived
 * state actually changes, and null otherwise. A cause update always records the new cause even
 * when it returns null, so a remaining cause never produces a premature resume and a duplicate
 * notification never produces a duplicate callback.
 *
 * Same-app focus is deliberately not an input: intra-app key-window changes must never be wired
 * into this machine. This class is pure cause policy only: edge queueing, wake-up and the final
 * cleanup/drain (including exit) policy are owned by [AppKitSuspendController] and the runBlocking
 * loop in [AppKitToolkit].
 */
internal class AppKitSuspendTransitions(
    initialHidden: Boolean,
    initialOccluded: Boolean,
) {
    private val lock = ReentrantLock()
    private var hidden = initialHidden
    private var occluded = initialOccluded

    /** The current derived suspended state, `hidden || occluded`. */
    fun currentSuspended(): Boolean = lock.withLock { hidden || occluded }

    /** Records a new hidden cause; returns a transition only when the derived state changes. */
    fun hiddenChanged(hidden: Boolean): AppKitSuspendTransition? = lock.withLock {
        val wasSuspended = this.hidden || occluded
        this.hidden = hidden
        transition(wasSuspended)
    }

    /** Records a new occluded cause; returns a transition only when the derived state changes. */
    fun occludedChanged(occluded: Boolean): AppKitSuspendTransition? = lock.withLock {
        val wasSuspended = hidden || this.occluded
        this.occluded = occluded
        transition(wasSuspended)
    }

    /** Called with [lock] held, after the cause was recorded. */
    private fun transition(wasSuspended: Boolean): AppKitSuspendTransition? {
        val nowSuspended = hidden || occluded
        return when {
            !wasSuspended && nowSuspended -> AppKitSuspendTransition.SUSPENDED
            wasSuspended && !nowSuspended -> AppKitSuspendTransition.RESUMED
            else -> null
        }
    }
}
