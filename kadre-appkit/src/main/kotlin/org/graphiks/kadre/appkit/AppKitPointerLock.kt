@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.CGAssociateMouseAndMouseCursorPosition
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventField
import org.graphiks.kffi.objc.CGEventType
import org.graphiks.kffi.objc.appkit.CGListenOnlyEventTap
import org.graphiks.kffi.objc.appkit.EventTapPermissionState
import org.graphiks.kffi.posix.DarwinProcess

/** The copied fields of one CoreGraphics event; no borrowed native event escapes the callback. */
internal data class AppKitPointerNativeEvent(
    val type: CGEventType,
    val dx: Long,
    val dy: Long,
    val sourceUserData: Long = 0L,
)

/** The small part of a listen-only tap used by the pointer-lock owner. */
internal interface AppKitPointerTap : AutoCloseable {
    fun reenable()

    override fun close()
}

/** Native operations are behind this interface so ownership and failure paths stay testable. */
internal interface AppKitPointerNative {
    fun permissionGranted(): Boolean

    fun setAssociation(associated: Boolean): CGError

    fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap
}

/**
 * AppKit pointer-lock owner for one event-loop host.
 *
 * CoreGraphics disassociates the mouse and cursor for the whole process, not for one NSWindow.
 * Consequently only one window can own the lock. Each AppKitHost owns one manager, and the
 * process-wide active-loop guard prevents hosts from overlapping. Native callbacks only copy deltas
 * into a queue; application callbacks are made by the event loop on its normal turn.
 */
internal class AppKitPointerLockManager(
    private val native: AppKitPointerNative = CoreGraphicsPointerNative,
    private val isMainThread: () -> Boolean = { DarwinProcess.isMainThread() },
    private val onQueue: () -> Unit = {},
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val windowLocks = mutableMapOf<WindowId, AppKitWindowPointerLock>()
    private var owner: WindowId? = null
    private var activeTap: AppKitPointerTap? = null
    private var activeToken: Long = 0L
    private var nextToken: Long = 0L
    private var closed: Boolean = false

    private var pending: Boolean = false
    private var pendingDx: Double = 0.0
    private var pendingDy: Double = 0.0
    private var pendingFailure: Throwable? = null

    /** AppKitWindow calls this once for each window id; closed ids are not reused by the host. */
    fun forWindow(id: WindowId): AppKitWindowPointerLock = lock.withLock {
        windowLocks.getOrPut(id) { AppKitWindowPointerLock(this, id) }
    }

    /**
     * Returns at most one event, coalescing all motion accumulated since the previous drain.
     * A failure recorded by a native callback is thrown here, on the event-loop thread, rather
     * than across the native callback boundary.
     */
    fun drain(): List<DeviceEvent> {
        consumeFailure()?.let { throw it }
        return lock.withLock {
            if (!pending) {
                emptyList()
            } else {
                val event = DeviceEvent.RawPointerMotion(pendingDx, pendingDy)
                clearPending()
                listOf(event)
            }
        }
    }

    override fun close() {
        val transition = lock.withLock {
            if (closed) {
                PointerTransition(RequestResult.Success(Unit))
            } else {
                clearPending()
                if (owner == null) {
                    closed = true
                    closeWindowLocks()
                    PointerTransition(RequestResult.Success(Unit), activeTap).also {
                        activeTap = null
                        activeToken = 0L
                    }
                } else {
                    val association = try {
                        association(true)
                    } catch (error: Throwable) {
                        return@withLock PointerTransition(
                            platformFailure(
                                0L,
                                "AppKit could not restore mouse/cursor association",
                                error,
                            ),
                        )
                    }
                    if (association != CGError.kCGErrorSuccess) {
                        // Keep the owner and tap alive: the process is still disassociated and a
                        // later close can retry the restoration.
                        PointerTransition(
                            RequestResult.Failure(
                                RequestError.Platform(
                                    association.value,
                                    "AppKit could not restore mouse/cursor association: $association",
                                ),
                            ),
                        )
                    } else {
                        val tap = activeTap
                        owner = null
                        activeTap = null
                        activeToken = 0L
                        closed = true
                        closeWindowLocks()
                        PointerTransition(RequestResult.Success(Unit), tap)
                    }
                }
            }
        }
        complete(transition).let { result ->
            if (result is RequestResult.Failure) {
                throw IllegalStateException(result.error.message)
            }
        }
    }

    internal fun isLocked(id: WindowId): Boolean = lock.withLock {
        !closed && owner == id
    }

    /** Native transitions require the main thread; idempotent and non-owner no-ops call nothing. */
    internal fun setLocked(
        windowLock: AppKitWindowPointerLock,
        locked: Boolean,
    ): RequestResult<Unit> {
        val transition = lock.withLock {
            when {
                windowLock.closed -> PointerTransition(closedWindow())
                closed -> PointerTransition(
                    RequestResult.Failure(
                        RequestError.Invalid("the event loop is already exiting"),
                    ),
                )

                owner == windowLock.id && locked -> PointerTransition(RequestResult.Success(Unit))
                !locked && owner != windowLock.id -> PointerTransition(RequestResult.Success(Unit))
                !isMainThread() -> PointerTransition(
                    RequestResult.Failure(
                        RequestError.Invalid(
                            "AppKit pointer lock requests must run on the process main thread",
                        ),
                    ),
                )

                locked -> lock(windowLock)
                else -> unlock(windowLock)
            }
        }
        return complete(transition)
    }

    internal fun onFocus(windowLock: AppKitWindowPointerLock, focused: Boolean) {
        if (focused) return
        val transition = lock.withLock {
            if (windowLock.closed || closed || owner != windowLock.id) {
                PointerTransition(RequestResult.Success(Unit))
            } else {
                clearPending()
                unlock(windowLock)
            }
        }
        val result = complete(transition)
        if (result is RequestResult.Failure) {
            // Keep the owner and tap when reassociation fails, and report the error on the next
            // event-loop turn instead of throwing through the native focus delegate.
            recordFailure(IllegalStateException(result.error.message))
        }
    }

    internal fun markClosed(windowLock: AppKitWindowPointerLock) {
        val transition = lock.withLock {
            windowLock.closed = true
            if (closed || owner != windowLock.id) {
                PointerTransition(RequestResult.Success(Unit))
            } else {
                clearPending()
                unlock(windowLock)
            }
        }
        val result = complete(transition)
        lock.withLock {
            // A failed reassociation keeps the owner and its closed marker so late callbacks are
            // dropped and manager.close() can retry. Otherwise the window no longer needs an entry.
            if (owner != windowLock.id) windowLocks.remove(windowLock.id)
        }
        if (result is RequestResult.Failure) {
            throw IllegalStateException(result.error.message)
        }
    }

    /** Called with [lock] held. The returned tap is closed by [complete], outside that lock. */
    private fun lock(windowLock: AppKitWindowPointerLock): PointerTransition {
        if (owner != null) {
            return PointerTransition(
                RequestResult.Failure(
                    RequestError.Invalid("another window already owns the AppKit pointer lock"),
                ),
            )
        }

        val granted = try {
            native.permissionGranted()
        } catch (error: Throwable) {
            return PointerTransition(platformFailure(0L, "AppKit Input Monitoring preflight failed", error))
        }
        if (!granted) {
            return PointerTransition(
                RequestResult.Failure(
                    RequestError.Platform(0L, INPUT_MONITORING_MESSAGE),
                ),
            )
        }

        // The token invalidates this tap's callbacks as soon as ownership changes, even before
        // the native close has finished waiting for already-admitted callbacks.
        val token = ++nextToken
        val newTap = try {
            native.install(POINTER_EVENT_MASK) { event -> onNativeEvent(token, event) }
        } catch (error: Throwable) {
            return PointerTransition(platformFailure(0L, "AppKit could not install the event tap", error))
        }
        val association = try {
            association(false)
        } catch (error: Throwable) {
            return PointerTransition(
                platformFailure(0L, "AppKit could not disassociate the mouse and cursor", error),
                newTap,
            )
        }
        if (association != CGError.kCGErrorSuccess) {
            return PointerTransition(
                RequestResult.Failure(
                    RequestError.Platform(
                        association.value,
                        "AppKit could not disassociate the mouse and cursor: $association",
                    ),
                ),
                newTap,
            )
        }

        owner = windowLock.id
        activeTap = newTap
        activeToken = token
        clearPending()
        return PointerTransition(RequestResult.Success(Unit))
    }

    /** Called with [lock] held. A failed reassociation deliberately leaves all state untouched. */
    private fun unlock(windowLock: AppKitWindowPointerLock): PointerTransition {
        if (owner != windowLock.id) return PointerTransition(RequestResult.Success(Unit))
        val association = try {
            association(true)
        } catch (error: Throwable) {
            return PointerTransition(
                platformFailure(0L, "AppKit could not restore mouse/cursor association", error),
            )
        }
        if (association != CGError.kCGErrorSuccess) {
            return PointerTransition(
                RequestResult.Failure(
                    RequestError.Platform(
                        association.value,
                        "AppKit could not restore mouse/cursor association: $association",
                    ),
                ),
            )
        }
        val tap = activeTap
        owner = null
        activeTap = null
        activeToken = 0L
        clearPending()
        return PointerTransition(RequestResult.Success(Unit), tap)
    }

    private fun association(associated: Boolean): CGError = native.setAssociation(associated)

    private fun onNativeEvent(token: Long, event: AppKitPointerNativeEvent) {
        if (event.type == CGEventType.kCGEventTapDisabledByTimeout ||
            event.type == CGEventType.kCGEventTapDisabledByUserInput
        ) {
            val failure: Throwable? = lock.withLock {
                if (!closed && token == activeToken && owner != null) {
                    try {
                        activeTap?.reenable()
                        null
                    } catch (error: Throwable) {
                        error
                    }
                } else {
                    null
                }
            }
            if (failure != null) recordFailure(failure)
            return
        }
        if (event.type !in POINTER_MOTION_TYPES || (event.dx == 0L && event.dy == 0L)) return

        var wake = false
        lock.withLock {
            val ownerLock = windowLocks[owner]
            if (closed || token != activeToken || owner == null || activeTap == null ||
                ownerLock?.closed == true
            ) {
                return@withLock
            }
            if (!pending) {
                pending = true
                wake = true
            }
            pendingDx += event.dx.toDouble()
            pendingDy += event.dy.toDouble()
        }
        if (wake) onQueue()
    }

    private fun complete(transition: PointerTransition): RequestResult<Unit> {
        val tap = transition.tapToClose ?: return transition.result
        try {
            // CGListenOnlyEventTap.close waits for admitted callbacks. Never hold our lock here:
            // one of those callbacks may be waiting for it.
            tap.close()
            return transition.result
        } catch (cleanup: Throwable) {
            val result = transition.result
            if (result is RequestResult.Failure) {
                val error = result.error
                val message = "${error.message}; event tap cleanup also failed: ${cleanup.message}"
                val combined = when (error) {
                    is RequestError.Platform -> RequestError.Platform(error.code, message)
                    is RequestError.Invalid -> RequestError.Invalid(message)
                    is RequestError.Unsupported -> RequestError.Unsupported(message)
                }
                return RequestResult.Failure(combined)
            }
            return RequestResult.Failure(
                RequestError.Platform(
                    0L,
                    "AppKit pointer lock changed state but the event tap could not be closed: " +
                        (cleanup.message ?: cleanup.toString()),
                ),
            )
        }
    }

    private fun consumeFailure(): Throwable? = lock.withLock {
        val failure = pendingFailure
        pendingFailure = null
        failure
    }

    private fun recordFailure(failure: Throwable) {
        lock.withLock {
            val previous = pendingFailure
            if (previous == null) {
                pendingFailure = failure
            } else if (previous !== failure) {
                previous.addSuppressed(failure)
            }
        }
        onQueue()
    }

    private fun clearPending() {
        pending = false
        pendingDx = 0.0
        pendingDy = 0.0
    }

    private fun closeWindowLocks() {
        windowLocks.values.forEach { it.closed = true }
        windowLocks.clear()
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))

    private fun platformFailure(code: Long, message: String, error: Throwable): RequestResult.Failure =
        RequestResult.Failure(
            RequestError.Platform(code, "$message: ${error.message ?: error}"),
        )

    private class PointerTransition(
        val result: RequestResult<Unit>,
        val tapToClose: AppKitPointerTap? = null,
    )

}

/** Per-window facade; the actual ownership state remains in the process-wide manager. */
internal class AppKitWindowPointerLock internal constructor(
    private val manager: AppKitPointerLockManager,
    internal val id: WindowId,
) : PointerLock {
    internal var closed: Boolean = false

    override val isLocked: Boolean
        get() = manager.isLocked(id)

    override fun setLocked(locked: Boolean): RequestResult<Unit> = manager.setLocked(this, locked)

    fun onFocus(focused: Boolean) = manager.onFocus(this, focused)

    fun markClosed() = manager.markClosed(this)
}

private class CoreGraphicsPointerTap(
    private val tap: CGListenOnlyEventTap,
) : AppKitPointerTap {
    override fun reenable() = tap.reenable()

    override fun close() = tap.close()
}

/**
 * The AppKit raw-motion source. Reads the CoreGraphics unaccelerated integer fields
 * `kCGEventUnacceleratedPointerMovementX` and `kCGEventUnacceleratedPointerMovementY`, converts
 * them to `Double` and sums them without scaling or sign inversion, so positive dx points right
 * and positive dy points down. Values stay backend-native unaccelerated units: no physical-pixel
 * or point conversion, Retina independence, or meaningful deltas for synthetic location-only
 * posts or cursor warps is implied.
 */
internal object CoreGraphicsPointerNative : AppKitPointerNative {
    override fun permissionGranted(): Boolean =
        CGListenOnlyEventTap.preflight() == EventTapPermissionState.Granted

    override fun setAssociation(associated: Boolean): CGError =
        CGAssociateMouseAndMouseCursorPosition(if (associated) 1 else 0)

    override fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap {
        val tap = CGListenOnlyEventTap.install(mask) { type, event ->
            val dx = if (type in POINTER_MOTION_TYPES) {
                event.integerValue(CGEventField.kCGEventUnacceleratedPointerMovementX)
            } else {
                0L
            }
            val dy = if (type in POINTER_MOTION_TYPES) {
                event.integerValue(CGEventField.kCGEventUnacceleratedPointerMovementY)
            } else {
                0L
            }
            val sourceUserData = if (type in POINTER_MOTION_TYPES) {
                event.integerValue(CGEventField.kCGEventSourceUserData)
            } else {
                0L
            }
            handler(AppKitPointerNativeEvent(type, dx, dy, sourceUserData))
        }
        return CoreGraphicsPointerTap(tap)
    }
}

private val POINTER_MOTION_TYPES: Set<CGEventType> = setOf(
    CGEventType.kCGEventMouseMoved,
    CGEventType.kCGEventLeftMouseDragged,
    CGEventType.kCGEventRightMouseDragged,
    CGEventType.kCGEventOtherMouseDragged,
)

private val POINTER_EVENT_MASK: Long = POINTER_MOTION_TYPES.fold(0L) { mask, type ->
    mask or (1L shl type.value.toInt())
}

private const val INPUT_MONITORING_MESSAGE: String =
    "AppKit pointer lock requires Input Monitoring permission; grant it to this process in " +
        "System Settings > Privacy & Security > Input Monitoring, then retry"
