package org.graphiks.kadre.win32

import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32PointerConfinement
import org.graphiks.kffi.win32.managed.Win32RawInputException
import org.graphiks.kffi.win32.managed.Win32RawInputRouter
import org.graphiks.kffi.win32.managed.Win32RawMotion

/** Scalar operations of one owned raw-input route, injectable without a native window adapter. */
internal class Win32RawInputLease(
    val retarget: (Long) -> Unit,
    val read: (Long, Long) -> Win32RawMotion?,
    val close: () -> Unit,
)

/** Scalar operations of one cursor-confinement lease, distinct from button capture. */
internal class Win32PointerConfinementLease(
    val acquire: () -> Boolean,
    val isActive: () -> Boolean,
    val update: () -> Boolean,
    val release: () -> Unit,
)

/**
 * Owner-thread pointer-lock arbitration for one Win32 event-loop host.
 *
 * Raw input supplies relative motion and ClipCursor supplies confinement; button capture remains an
 * independent mechanism. The raw route is retained across unlock for relock, while confinement is
 * released on unlock, focus loss, hide, geometry loss and close. Application events are drained by
 * the host, never invoked from the native message callback.
 */
internal class Win32PointerLockManager(
    private val acquireRawInput: (Long) -> Win32RawInputLease = ::acquireKffiRawInput,
    private val acquireConfinement: (Long) -> Win32PointerConfinementLease = ::acquireKffiConfinement,
) : AutoCloseable {
    private val ownerThread: Thread = Thread.currentThread()
    private val windowLocks = mutableMapOf<WindowId, Win32WindowPointerLock>()
    private var owner: WindowId? = null
    private var rawInput: Win32RawInputLease? = null
    private var rawInputHwnd: Long = 0L
    private var activeConfinement: Win32PointerConfinementLease? = null
    private var closed: Boolean = false

    private var pending: Boolean = false
    private var pendingDx: Double = 0.0
    private var pendingDy: Double = 0.0
    private var pendingFailure: Throwable? = null

    fun forWindow(id: WindowId, hwnd: Long): Win32WindowPointerLock {
        val existing = windowLocks[id]
        if (existing != null) {
            check(existing.hwnd == hwnd) { "a Win32 window id cannot change its HWND" }
            return existing
        }
        return Win32WindowPointerLock(this, id, hwnd).also { windowLocks[id] = it }
    }

    fun isLocked(id: WindowId): Boolean = !closed && owner == id

    fun setLocked(windowLock: Win32WindowPointerLock, locked: Boolean): RequestResult<Unit> {
        when {
            windowLock.closed -> return closedWindow()
            closed -> return RequestResult.Failure(
                RequestError.Invalid("the event loop is already exiting"),
            )
            owner == windowLock.id && locked -> return RequestResult.Success(Unit)
            !locked && owner != windowLock.id -> return RequestResult.Success(Unit)
            Thread.currentThread() !== ownerThread -> return RequestResult.Failure(
                RequestError.Invalid("Win32 pointer lock requests must run on the window owner thread"),
            )
        }
        return if (locked) lock(windowLock) else unlock(windowLock)
    }

    /** Returns at most one coalesced motion event and surfaces callback failures on the loop thread. */
    fun drain(): List<DeviceEvent> {
        checkOwnerThread()
        consumeFailure()?.let { throw it }
        if (!pending) return emptyList()
        val event = DeviceEvent.RawPointerMotion(pendingDx, pendingDy)
        clearPending()
        return listOf(event)
    }

    fun onRawInput(windowLock: Win32WindowPointerLock, lParam: Long) {
        if (closed || windowLock.closed || owner != windowLock.id || rawInputHwnd != windowLock.hwnd) {
            return
        }
        val route = rawInput ?: return
        try {
            val motion = route.read(windowLock.hwnd, lParam) ?: return
            if (motion.deltaX == 0 && motion.deltaY == 0) return
            pending = true
            pendingDx += motion.deltaX.toDouble()
            pendingDy += motion.deltaY.toDouble()
        } catch (failure: Throwable) {
            recordFailure(failure)
        }
    }

    fun onFocus(windowLock: Win32WindowPointerLock, focused: Boolean) {
        if (focused || windowLock.closed || closed || owner != windowLock.id) return
        clearPending()
        val result = unlock(windowLock)
        if (result is RequestResult.Failure) {
            recordFailure(IllegalStateException(result.error.message))
        }
    }

    fun onVisibilityChanged(windowLock: Win32WindowPointerLock, visible: Boolean) {
        if (!visible) onFocus(windowLock, focused = false)
    }

    fun onGeometryChanged(windowLock: Win32WindowPointerLock) {
        if (closed || windowLock.closed || owner != windowLock.id) return
        val lease = activeConfinement ?: return
        try {
            if (!lease.update()) {
                activeConfinement = null
                owner = null
                clearPending()
                recordFailure(
                    IllegalStateException("Win32 pointer confinement was lost during a geometry change"),
                )
            }
        } catch (failure: Throwable) {
            activeConfinement = null
            owner = null
            clearPending()
            try {
                lease.release()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            recordFailure(failure)
        }
    }

    fun markClosed(windowLock: Win32WindowPointerLock) {
        windowLock.closed = true
        if (closed || owner != windowLock.id) {
            windowLocks.remove(windowLock.id)
            return
        }
        clearPending()
        val result = unlock(windowLock)
        if (owner != windowLock.id) windowLocks.remove(windowLock.id)
        if (result is RequestResult.Failure) {
            throw IllegalStateException(result.error.message)
        }
    }

    /** Releases confinement before closing the retained raw route; failure leaves state retryable. */
    override fun close() {
        checkOwnerThread()
        if (closed) return
        val lease = activeConfinement
        if (owner != null && lease != null) {
            try {
                lease.release()
            } catch (failure: Throwable) {
                throw IllegalStateException("Win32 pointer confinement could not be released", failure)
            }
        }
        closed = true
        owner = null
        activeConfinement = null
        clearPending()
        pendingFailure = null
        windowLocks.values.forEach { it.closed = true }
        windowLocks.clear()
        val route = rawInput
        rawInput = null
        rawInputHwnd = 0L
        route?.close()
    }

    private fun lock(windowLock: Win32WindowPointerLock): RequestResult<Unit> {
        if (owner != null) {
            return RequestResult.Failure(
                RequestError.Invalid("another window already owns the Win32 pointer lock"),
            )
        }
        try {
            ensureRawInput(windowLock.hwnd)
        } catch (failure: Throwable) {
            return nativeFailure("Win32 raw input could not target the window", failure)
        }

        val lease = try {
            acquireConfinement(windowLock.hwnd)
        } catch (failure: Throwable) {
            return nativeFailure("Win32 pointer confinement could not be created", failure)
        }
        try {
            if (!lease.acquire()) {
                return confinementFailure(
                    lease,
                    "Win32 pointer lock requires a foreground window, a visible client area and no foreign cursor clip",
                )
            }
            if (!lease.isActive()) {
                return confinementFailure(lease, "Win32 pointer confinement readback is not active")
            }
        } catch (failure: Throwable) {
            return confinementFailure(lease, "Win32 pointer confinement could not be acquired", failure)
        }

        activeConfinement = lease
        owner = windowLock.id
        clearPending()
        return RequestResult.Success(Unit)
    }

    /** A failed release keeps ownership and pending state so close or a later request can retry. */
    private fun unlock(windowLock: Win32WindowPointerLock): RequestResult<Unit> {
        if (owner != windowLock.id) return RequestResult.Success(Unit)
        val lease = activeConfinement
        if (lease == null) {
            owner = null
            clearPending()
            return RequestResult.Success(Unit)
        }
        try {
            lease.release()
        } catch (failure: Throwable) {
            return nativeFailure("Win32 pointer confinement could not be released", failure)
        }
        activeConfinement = null
        owner = null
        clearPending()
        return RequestResult.Success(Unit)
    }

    private fun ensureRawInput(hwnd: Long) {
        val current = rawInput
        if (current == null) {
            rawInput = acquireRawInput(hwnd)
            rawInputHwnd = hwnd
            return
        }
        if (rawInputHwnd == hwnd) return
        try {
            current.retarget(hwnd)
            rawInputHwnd = hwnd
        } catch (failure: Throwable) {
            if (rawInput === current) {
                rawInput = null
                rawInputHwnd = 0L
            }
            try {
                current.close()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun confinementFailure(
        lease: Win32PointerConfinementLease,
        message: String,
        cause: Throwable? = null,
    ): RequestResult.Failure {
        var failure = cause
        try {
            lease.release()
        } catch (cleanup: Throwable) {
            if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
        }
        val detail = if (failure == null) message else "$message: ${failure.message ?: failure}"
        return RequestResult.Failure(RequestError.Platform(0L, detail))
    }

    private fun nativeFailure(message: String, failure: Throwable): RequestResult.Failure {
        if (failure is IllegalArgumentException) {
            return RequestResult.Failure(
                RequestError.Invalid("$message: ${failure.message ?: failure}"),
            )
        }
        val code = (failure as? Win32RawInputException)?.code?.toUInt()?.toLong() ?: 0L
        return RequestResult.Failure(
            RequestError.Platform(code, "$message: ${failure.message ?: failure}"),
        )
    }

    private fun consumeFailure(): Throwable? {
        val failure = pendingFailure
        pendingFailure = null
        return failure
    }

    private fun recordFailure(failure: Throwable) {
        val previous = pendingFailure
        if (previous == null) {
            pendingFailure = failure
        } else if (previous !== failure) {
            previous.addSuppressed(failure)
        }
    }

    private fun clearPending() {
        pending = false
        pendingDx = 0.0
        pendingDy = 0.0
    }

    private fun checkOwnerThread() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 pointer lock operations are confined to their event-loop thread"
        }
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))
}

/** Per-window facade; ownership and native leases remain in the host manager. */
internal class Win32WindowPointerLock internal constructor(
    private val manager: Win32PointerLockManager,
    internal val id: WindowId,
    internal val hwnd: Long,
) : PointerLock {
    internal var closed: Boolean = false

    override val isLocked: Boolean
        get() = manager.isLocked(id)

    override fun setLocked(locked: Boolean): RequestResult<Unit> = manager.setLocked(this, locked)

    fun onRawInput(lParam: Long) = manager.onRawInput(this, lParam)

    fun onFocus(focused: Boolean) = manager.onFocus(this, focused)

    fun onVisibilityChanged(visible: Boolean) = manager.onVisibilityChanged(this, visible)

    fun onGeometryChanged() = manager.onGeometryChanged(this)

    fun markClosed() = manager.markClosed(this)
}

private fun acquireKffiRawInput(hwnd: Long): Win32RawInputLease {
    val router = Win32RawInputRouter.acquire(hwnd)
    return Win32RawInputLease(
        retarget = router::retarget,
        read = router::read,
        close = router::close,
    )
}

private fun acquireKffiConfinement(hwnd: Long): Win32PointerConfinementLease {
    val confinement = Win32PointerConfinement(hwnd)
    return Win32PointerConfinementLease(
        acquire = confinement::acquire,
        isActive = confinement::isActive,
        update = confinement::update,
        release = confinement::release,
    )
}
