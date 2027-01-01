package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.generated.IsWindowVisible
import org.graphiks.kffi.win32.generated.init
import org.graphiks.kffi.win32.managed.Win32WindowCloaking

/** One detached visibility/cloaking observation used by the Win32 suspend policy. */
internal data class Win32SuspendWindowSample(
    val visible: Boolean,
    val cloaked: Boolean,
) {
    val isVisibleUncloaked: Boolean get() = visible && !cloaked
}

/** Reads current native state without changing visibility, cloaking, power, or focus. */
internal fun readWin32SuspendWindowSample(hwnd: Long): Win32SuspendWindowSample {
    init()
    val handle = MemorySegment.ofAddress(hwnd)
    check(IsWindow(handle) != 0) { "native window is not live" }
    val cloaked = Win32WindowCloaking.read(hwnd).isCloaked
    return Win32SuspendWindowSample(
        visible = IsWindowVisible(handle) != 0,
        cloaked = cloaked,
    )
}

/** Returns true as soon as one owned HWND is visible and uncloaked. */
internal fun win32HasVisibleUncloakedWindow(
    samples: Sequence<Win32SuspendWindowSample>,
): Boolean = samples.any(Win32SuspendWindowSample::isVisibleUncloaked)

/**
 * Owns the Win32 suspend FIFO and delivers edges only on the event-loop thread.
 *
 * The caller samples after `onStart`, so creating a hidden window and showing it during startup
 * does not fabricate a suspend/resume pair. [start] emits exactly one initial SUSPENDED when no
 * owned HWND is visible and uncloaked, and never emits a synthetic initial RESUMED. Later samples
 * are de-duplicated by [Win32SuspendTransitions]. Native producers only sample, enqueue and wake;
 * application callbacks run from [drain] outside the lock. A throwing delivery leaves later edges
 * queued for the final drain.
 *
 * [close] is idempotent, blocks late samples and failures, issues no wake, and preserves already
 * queued edges for terminal delivery. [clear] defensively empties the queue after that drain.
 */
internal class Win32SuspendController(
    private val wakeUp: () -> Unit,
) {
    private val lock = ReentrantLock()
    private val queue = ArrayDeque<Win32SuspendTransition>()
    private var transitions: Win32SuspendTransitions? = null
    private var started: Boolean = false
    private var closed: Boolean = false
    private var failure: Throwable? = null

    val isStarted: Boolean
        get() = lock.withLock { started }

    fun currentSuspended(): Boolean = lock.withLock {
        transitions?.currentSuspended() ?: false
    }

    /** Takes the post-`onStart` baseline and queues only an actual initial suspended state. */
    fun start(hasVisibleUncloakedWindow: Boolean) {
        val edge = lock.withLock {
            if (closed || started) return
            val initialSuspended = !hasVisibleUncloakedWindow
            transitions = Win32SuspendTransitions(initialSuspended)
            started = true
            if (initialSuspended) {
                queue.addLast(Win32SuspendTransition.SUSPENDED)
                Win32SuspendTransition.SUSPENDED
            } else {
                null
            }
        }
        if (edge != null) wakeOutsideLock()
    }

    /** Records a fresh aggregate sample and queues/wakes only on a derived-state edge. */
    fun refresh(hasVisibleUncloakedWindow: Boolean) {
        val edge = lock.withLock {
            if (closed || !started) return
            val emitted = checkNotNull(transitions).visibleWindowChanged(hasVisibleUncloakedWindow)
            if (emitted != null) queue.addLast(emitted)
            emitted
        }
        if (edge != null) wakeOutsideLock()
    }

    /**
     * Rethrows a recorded sampling failure, then delivers queued edges FIFO until quiet.
     * Cancellation is checked before each removal and leaves the current and later edges queued.
     */
    fun drain(
        isCancelled: () -> Boolean = { false },
        deliver: (Win32SuspendTransition) -> Unit,
    ) {
        rethrowFailure()
        while (!isCancelled()) {
            val edge = lock.withLock { if (queue.isEmpty()) null else queue.removeFirst() }
            if (edge == null) return
            deliver(edge)
        }
    }

    /** Records a failure without waking, for teardown and wake-error paths. */
    fun recordFailure(error: Throwable) {
        lock.withLock {
            if (closed) return
            recordFailureLocked(error)
        }
    }

    /** Records a sampling failure and earns one outside-lock wake while the loop is started. */
    fun recordFailureAndWake(error: Throwable) {
        val earnedWake = lock.withLock {
            if (closed) return
            recordFailureLocked(error)
            started
        }
        if (earnedWake) wakeOutsideLock()
    }

    /** Takes the recorded failure once so normal and terminal paths cannot rethrow it twice. */
    fun takeFailure(): Throwable? = lock.withLock {
        val current = failure
        failure = null
        current
    }

    /** Rethrows the recorded failure exactly once, preserving it as the primary failure. */
    fun rethrowFailure() {
        takeFailure()?.let { throw it }
    }

    /** Blocks late input while preserving actual pending edges for the final drain. */
    fun close() {
        lock.withLock { closed = true }
    }

    /** Empties the queue after terminal delivery; nothing may dispatch afterwards. */
    fun clear() {
        lock.withLock { queue.clear() }
    }

    private fun recordFailureLocked(error: Throwable) {
        val previous = failure
        failure = if (previous == null) {
            error
        } else {
            if (previous !== error) previous.addSuppressed(error)
            previous
        }
    }

    private fun wakeOutsideLock() {
        try {
            wakeUp()
        } catch (error: Throwable) {
            recordFailure(error)
        }
    }
}
