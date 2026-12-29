package org.graphiks.kadre.win32

import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32TextServices

/** Owns the STA text services shared by the windows of one Win32 event loop. */
internal class Win32TextRuntime private constructor(
    private val services: Win32TextServices,
    private val onWakeUp: () -> Unit,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private val failureLock = Any()
    private var pendingFailure: Throwable? = null
    private var closed = false

    /** Creates one receiver for an owned HWND on the loop thread. */
    fun createInput(
        hwnd: Long,
        deliver: (WindowEvent) -> Unit,
    ): Win32TextInput {
        check(Thread.currentThread() === ownerThread) {
            "Win32 text receivers must be created on the event loop thread"
        }
        check(!closed) { "the Win32 text runtime is closed" }
        return Win32TextInput.open(
            services = services,
            hwnd = hwnd,
            deliver = deliver,
            reportFailure = ::recordFailure,
        )
    }

    /** Rethrows a native or document failure on the owner thread, never inside a WNDPROC upcall. */
    fun rethrowFailure() {
        val failure = synchronized(failureLock) {
            pendingFailure.also { pendingFailure = null }
        } ?: return
        throw failure
    }

    override fun close() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 text services must be closed on the event loop thread"
        }
        if (closed) return
        closed = true
        var failure: Throwable? = synchronized(failureLock) {
            pendingFailure.also { pendingFailure = null }
        }
        try {
            services.close()
        } catch (error: Throwable) {
            failure = if (failure == null) error else failure.also { it.addSuppressed(error) }
        }
        val lateFailure = synchronized(failureLock) {
            pendingFailure.also { pendingFailure = null }
        }
        if (lateFailure != null) {
            val primary = failure
            failure = if (primary == null) {
                lateFailure
            } else {
                primary.addSuppressed(lateFailure)
                primary
            }
        }
        failure?.let { throw it }
    }

    private fun recordFailure(failure: Throwable) {
        synchronized(failureLock) {
            val previous = pendingFailure
            pendingFailure = if (previous == null) {
                failure
            } else {
                previous.addSuppressed(failure)
                previous
            }
        }
        if (!closed) onWakeUp()
    }

    internal companion object {
        fun open(onWakeUp: () -> Unit): Win32TextRuntime =
            Win32TextRuntime(Win32TextServices.open(), onWakeUp)
    }
}
