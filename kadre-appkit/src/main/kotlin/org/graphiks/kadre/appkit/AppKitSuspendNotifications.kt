@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.graphiks.kffi.objc.NSApplicationDidChangeOcclusionStateNotification
import org.graphiks.kffi.objc.NSApplicationDidHideNotification
import org.graphiks.kffi.objc.NSApplicationDidUnhideNotification
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.managed.observe

/**
 * Native owner of the application notification observers that feed [AppKitSuspendController].
 *
 * Registered after `ensureLaunched` and before `onStart` so map-time edges are not missed. Only
 * hide, unhide and occlusion-change are observed; active/inactive notifications and window focus
 * are deliberately never wired into suspension.
 *
 * Every callback wraps its whole body so nothing throws across the native callback boundary;
 * unexpected failures are recorded into the controller for rethrow on the loop thread. Observer
 * callbacks only convert, update, enqueue and wake — they never call the Application directly.
 * [close] is idempotent and safe after partial registration; on a partial-registration failure the
 * close failures are attached directly to the rethrown registration error, while any failure already
 * recorded in the controller is propagated failure-only by the pre-start cleanup through the loop's
 * cleanup accumulator.
 */
internal class AppKitSuspendNotifications(
    private val controller: AppKitSuspendController,
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val observations = mutableListOf<AutoCloseable>()
    private var closed = false

    init {
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        try {
            observations += center.observe(name = NSApplicationDidHideNotification) { _ ->
                guarded { controller.hiddenChanged(true) }
            }
            observations += center.observe(name = NSApplicationDidUnhideNotification) { _ ->
                guarded { controller.hiddenChanged(false) }
            }
            observations += center.observe(name = NSApplicationDidChangeOcclusionStateNotification) { _ ->
                guarded { controller.occlusionChanged() }
            }
        } catch (error: Throwable) {
            // Safe after partial registration: close what was registered and attach any close failures
            // directly to the primary registration error. Any failure already recorded in the
            // controller is not lost either: the pre-start cleanup rethrows it failure-only through
            // the loop's cleanup accumulator, so both diagnostics always propagate.
            closeRegistered().forEach { closeFailure -> error.addSuppressed(closeFailure) }
            throw error
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
        }
        // Normal teardown: the loop drains the controller, which rethrows any recorded close failure.
        closeRegistered().forEach { controller.recordFailure(it) }
    }

    /** Closes every registered observer, returning any close failures; safe after partial registration. */
    private fun closeRegistered(): List<Throwable> {
        val toClose = lock.withLock {
            val copy = observations.toList()
            observations.clear()
            copy
        }
        return toClose.mapNotNull { observation ->
            runCatching { observation.close() }.exceptionOrNull()
        }
    }

    /** Runs [body] so that nothing throws across the native callback boundary. */
    private fun guarded(body: () -> Unit) {
        try {
            body()
        } catch (error: Throwable) {
            controller.recordFailure(error)
        }
    }
}
