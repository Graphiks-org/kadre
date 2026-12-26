package org.graphiks.kadre.appkit

import java.util.concurrent.atomic.AtomicBoolean

internal object AppKitActiveLoopGuard {
    private val active = AtomicBoolean(false)

    fun acquire() {
        check(active.compareAndSet(false, true)) {
            "an AppKit event loop is already active in this process"
        }
    }

    fun release() {
        active.set(false)
    }
}
