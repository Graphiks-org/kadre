package org.graphiks.kadre.appkit

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Internal suspend/resume queue and delivery controller for the AppKit backend.
 *
 * Owns the FIFO of actual [AppKitSuspendTransition] edges derived by [AppKitSuspendTransitions]
 * from the independent hidden and occluded causes. Native observer callbacks only convert, update,
 * enqueue and wake — they never call the [org.graphiks.kadre.Application] directly and never throw
 * across the native callback boundary; failures are recorded and rethrown on the loop thread at the
 * next [drain].
 *
 * Edges are queued FIFO and [wakeUp] is invoked once per enqueued edge, outside all locks, so a
 * blocked loop wakes promptly; duplicate causes produce neither an edge nor a wake. [drain] runs on
 * the loop thread, delivers one edge at a time until the queue is quiet (so re-entrant edges are
 * delivered in the same drain), and delivers outside the lock. A throwing delivery leaves later
 * edges queued for the final cleanup drain.
 *
 * The initial hidden cause is sampled once by the caller post-launch and passed as [initialHidden];
 * when true exactly one initial [AppKitSuspendTransition.SUSPENDED] is enqueued (and woken, so even
 * a Wait-mode loop's first pump cannot sleep through it) and an initial RESUMED is never enqueued.
 * Occlusion starts as `false` and [readOcclusionRaw] is never called at registration — only when an
 * occlusion notification arrives — so map-time occlusion-to-visible reads match the initial false
 * and produce no spurious edge.
 *
 * Same-app focus is deliberately not an input. [close] is idempotent, blocks late edges and wakes,
 * and preserves already-queued edges for the final drain; [clear] defensively empties the queue.
 */
internal class AppKitSuspendController(
    initialHidden: Boolean,
    private val wakeUp: () -> Unit,
    private val readOcclusionRaw: () -> Long,
) {
    private val lock = ReentrantLock()
    private val transitions = AppKitSuspendTransitions(
        initialHidden = initialHidden,
        initialOccluded = false,
    )
    private val queue = ArrayDeque<AppKitSuspendTransition>()
    private var closed = false
    private var failure: Throwable? = null

    init {
        if (initialHidden) {
            // Exactly one initial SUSPENDED, never an initial RESUMED.
            queue.addLast(AppKitSuspendTransition.SUSPENDED)
            wakeOutsideLock()
        }
    }

    /** The current derived suspended state, `hidden || occluded`. */
    fun currentSuspended(): Boolean = lock.withLock { transitions.currentSuspended() }

    /** Records a hidden-cause update from a hide/unhide notification; enqueues and wakes on an edge. */
    fun hiddenChanged(hidden: Boolean) {
        val edge = lock.withLock {
            if (closed) return
            val emitted = transitions.hiddenChanged(hidden)
            if (emitted != null) queue.addLast(emitted)
            emitted
        }
        if (edge != null) wakeOutsideLock()
    }

    /**
     * Reads and converts the raw occlusion state for an occlusion notification, then records the
     * cause update. The reader runs outside the lock and is never called at registration. A reader
     * failure skips this cause update and records the failure. Sentinel/error raw values (negative,
     * e.g. -1) are never converted: they record an [IllegalStateException], skip the cause update and
     * produce no edge or wake, and are rethrown at the next [drain] exactly like a reader failure.
     * Once closed the notification is ignored entirely — before any read or conversion — so a read
     * racing teardown records nothing (the close/read race). `occluded = (raw and Visible) == 0`.
     */
    fun occlusionChanged() {
        // Fast path: never read a torn-down application once closed (the close/read race).
        if (lock.withLock { closed }) return
        val raw = try {
            readOcclusionRaw()
        } catch (error: Throwable) {
            // A read that fails only because teardown raced in is not a defect; record when still open.
            if (!lock.withLock { closed }) recordFailure(error)
            return
        }
        val edge = lock.withLock {
            if (closed) return
            // Sentinel/error raw values (negative, e.g. -1) are never converted: record, skip this
            // cause update, and produce no edge or wake; rethrown at the next drain like a read failure.
            if (raw < 0L) {
                recordFailure(IllegalStateException("invalid occlusion raw value: $raw"))
                return
            }
            val occluded = (raw and OCCLUSION_VISIBLE_BIT) == 0L
            val emitted = transitions.occludedChanged(occluded)
            if (emitted != null) queue.addLast(emitted)
            emitted
        }
        if (edge != null) wakeOutsideLock()
    }

    /**
     * Loop-thread drain: rethrows any recorded observer failure, then delivers queued edges FIFO one
     * at a time until quiet, outside the lock. A throwing [deliver] leaves later edges queued.
     */
    fun drain(deliver: (AppKitSuspendTransition) -> Unit) {
        takeFailure()?.let { throw it }
        while (true) {
            val edge = lock.withLock { if (queue.isEmpty()) null else queue.removeFirst() }
            if (edge == null) return
            deliver(edge)
        }
    }

    /** Idempotent; blocks late edges and wakes but preserves already-queued edges for the final drain. */
    fun close() {
        lock.withLock { closed = true }
    }

    /** Defensive empty of the queue after the final drain; nothing may dispatch afterwards. */
    fun clear() {
        lock.withLock { queue.clear() }
    }

    /** Records a failure from the native callback path so it can be rethrown on the loop thread. */
    internal fun recordFailure(error: Throwable) {
        lock.withLock {
            val previous = failure
            failure = if (previous == null) error else {
                previous.addSuppressed(error)
                previous
            }
        }
    }

    /** Takes and clears the recorded failure so it is rethrown exactly once. */
    private fun takeFailure(): Throwable? = lock.withLock {
        val recorded = failure
        failure = null
        recorded
    }

    /** Invokes [wakeUp] outside all locks; a failure leaves the edge queued and is recorded. */
    private fun wakeOutsideLock() {
        try {
            wakeUp()
        } catch (error: Throwable) {
            recordFailure(error)
        }
    }

    private companion object {
        /** `NSApplicationOcclusionStateVisible` (1 << 1); the only occlusion flag kffi exposes. */
        const val OCCLUSION_VISIBLE_BIT: Long = 2L
    }
}
