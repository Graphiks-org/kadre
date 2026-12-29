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
 * next [drain]. A reader or negative-sentinel failure recorded while still open also wakes outside
 * all locks, so a blocked Wait/WaitUntil loop rethrows it promptly instead of sleeping through it.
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
 * Same-app focus is deliberately not an input. [close] is idempotent: it sets closed under the lock,
 * blocking late edges and late reader-path failure records, issues no wake of its own, and preserves
 * already-queued edges for the final drain; [clear] defensively empties the queue.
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
     * fabricate no edge or state change. Both failure kinds record only while still open — close
     * winning first means no record — and then wake outside all locks exactly when the record
     * occurred, so a blocked loop rethrows the original failure promptly; a wake failure is
     * suppressed into the original, which stays primary. Once closed the notification is ignored
     * entirely — before any read or conversion — so a read racing teardown records nothing (the
     * close/read race). `occluded = (raw and Visible) == 0`.
     */
    fun occlusionChanged() {
        // Fast path: never read a torn-down application once closed (the close/read race).
        if (lock.withLock { closed }) return
        val raw = try {
            readOcclusionRaw()
        } catch (error: Throwable) {
            // A read that fails only because teardown raced in is not a defect: close winning before
            // the record means no record and no wake. The wake is earned only by an actual record and
            // runs outside all locks, so a blocked loop rethrows the original failure promptly.
            if (recordFailureIfOpen(error)) wakeOutsideLock()
            return
        }
        // Sentinel/error raw values (negative, e.g. -1) are never converted: they record only when
        // still open, skip this cause update, fabricate no edge and no state change, and wake outside
        // all locks exactly when the record occurred; rethrown at the next drain like a read failure.
        if (raw < 0L) {
            if (recordFailureIfOpen(IllegalStateException("invalid occlusion raw value: $raw"))) {
                wakeOutsideLock()
            }
            return
        }
        val edge = lock.withLock {
            if (closed) return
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
        rethrowFailure()
        while (true) {
            val edge = lock.withLock { if (queue.isEmpty()) null else queue.removeFirst() }
            if (edge == null) return
            deliver(edge)
        }
    }

    /**
     * Idempotent; sets closed under the lock, blocking late edges and late reader-path failure
     * records. Issues no wake of its own and preserves already-queued edges for the final drain.
     */
    fun close() {
        lock.withLock { closed = true }
    }

    /** Defensive empty of the queue after the final drain; nothing may dispatch afterwards. */
    fun clear() {
        lock.withLock { queue.clear() }
    }

    /** Records a failure from the native callback path so it can be rethrown on the loop thread. */
    internal fun recordFailure(error: Throwable) {
        lock.withLock { recordFailureLocked(error) }
    }

    /**
     * Atomically records [error] only when the controller is still open, under one lock acquisition.
     * Returns true when the record occurred — and only then does the caller owe the outside-lock
     * wake — or false when close won the race, in which case nothing is recorded and no wake occurs.
     * An already-earned wake still runs if close races in afterward.
     */
    private fun recordFailureIfOpen(error: Throwable): Boolean = lock.withLock {
        if (closed) return@withLock false
        recordFailureLocked(error)
        true
    }

    /**
     * Records [error] under [lock], which the caller must hold, preserving first-failure primary and
     * later-suppressed ordering. Generic [recordFailure] never wakes; only the reader/sentinel path
     * earns a wake, through [recordFailureIfOpen].
     */
    private fun recordFailureLocked(error: Throwable) {
        val previous = failure
        failure = if (previous == null) error else {
            previous.addSuppressed(error)
            previous
        }
    }

    /**
     * Rethrows any recorded failure exactly once without delivering edges. [drain] uses it, and so
     * does the pre-start cleanup path, where no edge may be delivered but a failure recorded after
     * observer registration must still propagate instead of being cleared without rethrow.
     */
    internal fun rethrowFailure() {
        takeFailure()?.let { throw it }
    }

    /** Takes and clears the recorded failure so it is rethrown exactly once. */
    private fun takeFailure(): Throwable? = lock.withLock {
        val recorded = failure
        failure = null
        recorded
    }

    /** Invokes [wakeUp] outside all locks; a wake failure is recorded, suppressed into any primary. */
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
