package org.graphiks.kadre.wayland

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

internal enum class WindowLifecycleState { OPEN, CLOSE_QUEUED, DESTROYING, CLOSED }

internal class WaylandWindowLifecycle {
    private val state = AtomicReference(WindowLifecycleState.OPEN)
    val isOpen: Boolean get() = state.get() == WindowLifecycleState.OPEN
    val isCloseQueued: Boolean get() = state.get() == WindowLifecycleState.CLOSE_QUEUED
    fun tryQueue(): Boolean =
        state.compareAndSet(WindowLifecycleState.OPEN, WindowLifecycleState.CLOSE_QUEUED)
    fun beginDestroy(): Boolean =
        state.compareAndSet(WindowLifecycleState.CLOSE_QUEUED, WindowLifecycleState.DESTROYING)
    fun markClosed() { state.set(WindowLifecycleState.CLOSED) }
}

internal enum class CloseOffer { QUEUED, DEFERRED_TO_SWEEP, ALREADY_CLOSED }

internal class WaylandCloseCommand(
    val lifecycle: WaylandWindowLifecycle,
    private val destroyAction: () -> Unit,
) {
    fun destroyOnLoop() {
        if (!lifecycle.beginDestroy()) return
        try { destroyAction() } finally { lifecycle.markClosed() }
    }
}

internal class WaylandCloseQueue {
    private val lock = Any()
    private val registered = mutableListOf<WaylandCloseCommand>()
    private val pending = ArrayDeque<WaylandCloseCommand>()
    private val failures = ConcurrentLinkedQueue<Throwable>()
    private var cutOff = false

    fun register(command: WaylandCloseCommand) = synchronized(lock) {
        check(!cutOff) { "cannot register a window after close-queue cutoff" }
        registered += command
    }

    fun offer(command: WaylandCloseCommand, signal: () -> Unit): CloseOffer = synchronized(lock) {
        when {
            !command.lifecycle.tryQueue() -> CloseOffer.ALREADY_CLOSED
            cutOff -> CloseOffer.DEFERRED_TO_SWEEP
            else -> {
                pending.addLast(command)
                try { signal() } catch (failure: Throwable) { failures.add(failure) }
                CloseOffer.QUEUED
            }
        }
    }

    fun drain(): Pair<List<WaylandCloseCommand>, List<Throwable>> = synchronized(lock) {
        val commands = pending.toList()
        val errors = failures.toList()
        pending.clear(); failures.clear()
        commands to errors
    }

    fun cutOffAndSweep(): Pair<List<WaylandCloseCommand>, List<Throwable>> = synchronized(lock) {
        cutOff = true
        val commands = registered.filter { it.lifecycle.tryQueue() || it.lifecycle.isCloseQueued }
        val errors = failures.toList()
        pending.clear(); failures.clear()
        commands to errors
    }
}
