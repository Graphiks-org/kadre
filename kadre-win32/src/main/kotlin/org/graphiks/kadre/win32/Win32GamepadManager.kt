package org.graphiks.kadre.win32

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.GamepadInfo
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32XInputEvent
import org.graphiks.kffi.win32.managed.Win32XInputGamepad

/** Opens the KFFI monitor while keeping its callbacks replaceable by detached test events. */
internal typealias Win32GamepadMonitorOpener = (
    onFailure: (Throwable) -> Unit,
    onEvent: (Win32XInputEvent) -> Unit,
) -> AutoCloseable

private const val INITIAL_POLL_MILLIS: Long = 10L

/**
 * Owns one XInput monitor and folds its detached events on the event-loop thread.
 *
 * Native callbacks only append to a lock-protected FIFO and wake the loop outside that lock.
 * Opening waits for the first KFFI snapshot, so already-connected pads are visible from
 * [gamepads] during `onStart` without delivering application events before it. The wait is
 * cancellation-aware, so a secondary-thread close also releases startup and closes the monitor. Each connection
 * emits Connected followed by every recognized button and axis in stable enum order. Portable ids
 * are allocated here, never derived from the XInput slot or native identity; an observed
 * reconnection receives a fresh id and snapshot.
 *
 * Changes are diffs against the last delivered portable state. Packet-number-only changes and
 * duplicate observations are suppressed, as are late events after disconnect or close. Close is
 * terminal and idempotent, drops pending and undelivered events without synthetic disconnects,
 * and closes the monitor outside the queue lock. Observation failures are rethrown on the loop
 * thread; construction and close preserve the primary failure with cleanup failures suppressed.
 *
 * Rumble is not implemented: [setRumble] returns Unsupported while active and Invalid after close,
 * without calling XInput vibration APIs.
 */
internal class Win32GamepadManager(
    opener: Win32GamepadMonitorOpener,
    private val onWakeUp: () -> Unit,
    private val isLoopThread: () -> Boolean,
    private val isCancelled: () -> Boolean = { false },
    initialTimeoutMillis: Long = 5_000L,
) : GamepadSource, AutoCloseable {
    private val lock = ReentrantLock()
    private val pending = ArrayDeque<Win32XInputEvent>()
    private val failures = ArrayDeque<Throwable>()
    private val initialObserved = CountDownLatch(1)
    private var closed = false
    private var monitor: AutoCloseable? = null

    // Loop-thread-confined state. Native callbacks never touch these collections.
    private val outbox = ArrayDeque<DeviceEvent>()
    private val devices = LinkedHashMap<Long, DeviceState>()
    private var nextPortableId = 1L

    init {
        require(initialTimeoutMillis > 0) { "the initial XInput timeout must be positive" }
        try {
            monitor = opener(::onNativeFailure, ::onNativeEvent)
            awaitInitialSnapshot(initialTimeoutMillis)
            rethrowFailure()
        } catch (failure: Throwable) {
            lock.withLock {
                closed = true
                pending.clear()
            }
            outbox.clear()
            devices.clear()
            try {
                monitor?.close()
            } catch (closeFailure: Throwable) {
                throw accumulateFailure(failure, closeFailure)
            }
            throw failure
        }
    }

    /** Returns current immutable info after folding pending observations on the loop thread. */
    override fun gamepads(): List<GamepadInfo> {
        checkLoopThread()
        foldPending()
        return devices.values.map { state -> state.info }
    }

    /** Drains portable events on the loop thread, after pointer events in the host. */
    fun drain(): List<DeviceEvent> {
        checkLoopThread()
        foldPending()
        val events = outbox.toList()
        outbox.clear()
        return events
    }

    /** Rethrows the oldest observation failure on the loop thread, suppressing later failures. */
    fun rethrowFailure() {
        checkLoopThread()
        val pendingFailures = lock.withLock {
            val copied = failures.toList()
            failures.clear()
            copied
        }
        if (pendingFailures.isEmpty()) return
        var primary = pendingFailures.first()
        for (failure in pendingFailures.drop(1)) {
            primary = accumulateFailure(primary, failure)
        }
        throw primary
    }

    override fun setRumble(
        id: GamepadId,
        left: Double,
        right: Double,
        durationMillis: Long,
    ): RequestResult<Unit> = if (lock.withLock { closed }) {
        RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
    } else {
        RequestResult.Failure(
            RequestError.Unsupported("Win32 gamepad rumble is not implemented in this backend"),
        )
    }

    override fun close() {
        checkLoopThread()
        val closeState = lock.withLock {
            if (closed) {
                null
            } else {
                closed = true
                pending.clear()
                val pendingFailures = failures.toList()
                failures.clear()
                CloseState(monitor, pendingFailures).also { monitor = null }
            }
        } ?: return
        outbox.clear()
        devices.clear()
        var failure: Throwable? = closeState.failures.firstOrNull()
        for (pendingFailure in closeState.failures.drop(1)) {
            failure = accumulateFailure(failure, pendingFailure)
        }
        try {
            closeState.monitor?.close()
        } catch (closeFailure: Throwable) {
            failure = accumulateFailure(failure, closeFailure)
        }
        failure?.let { throw it }
    }

    private fun awaitInitialSnapshot(timeoutMillis: Long) {
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val pollNanos = TimeUnit.MILLISECONDS.toNanos(INITIAL_POLL_MILLIS)
        val deadline = System.nanoTime() + timeoutNanos
        while (true) {
            if (isCancelled()) throw IllegalStateException("Win32 gamepad startup was cancelled")
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) {
                throw IllegalStateException(
                    "the XInput monitor did not deliver its initial snapshot before the timeout",
                )
            }
            val completed = initialObserved.await(
                minOf(remaining, pollNanos),
                TimeUnit.NANOSECONDS,
            )
            if (completed) {
                if (isCancelled()) {
                    throw IllegalStateException("Win32 gamepad startup was cancelled")
                }
                return
            }
        }
    }

    private fun onNativeEvent(event: Win32XInputEvent) {
        val accepted = lock.withLock {
            if (closed) {
                false
            } else {
                pending.addLast(event)
                true
            }
        }
        if (!accepted) return
        if (event is Win32XInputEvent.Snapshot) initialObserved.countDown()
        onWakeUp()
    }

    private fun onNativeFailure(failure: Throwable) {
        val accepted = lock.withLock {
            if (closed) {
                false
            } else {
                failures.addLast(failure)
                true
            }
        }
        if (!accepted) return
        initialObserved.countDown()
        onWakeUp()
    }

    private fun foldPending() {
        while (true) {
            val event = lock.withLock {
                if (closed) null else pending.removeFirstOrNull()
            } ?: break
            when (event) {
                is Win32XInputEvent.Snapshot -> event.gamepads.forEach(::applyConnected)
                is Win32XInputEvent.Connected -> applyConnected(event.gamepad)
                is Win32XInputEvent.Changed -> applyChanged(event.gamepad)
                is Win32XInputEvent.Disconnected ->
                    applyDisconnected(event.slot, event.identity)
            }
        }
    }

    private fun applyConnected(gamepad: Win32XInputGamepad) {
        if (devices.containsKey(gamepad.identity)) return
        if (devices.values.any { state -> state.slot == gamepad.slot }) return
        val controls = Win32GamepadMapping.map(gamepad) ?: return
        val state = DeviceState(
            slot = gamepad.slot,
            portableId = GamepadId(nextPortableId++),
            controls = controls,
        )
        devices[gamepad.identity] = state
        outbox.addLast(DeviceEvent.GamepadConnected(state.portableId))
        emitSnapshot(state)
    }

    private fun emitSnapshot(state: DeviceState) {
        for (button in GamepadButton.entries) {
            val pressed = state.lastButtons[button] ?: continue
            outbox.addLast(
                DeviceEvent.GamepadButtonChanged(
                    state.portableId,
                    button,
                    pressed.toButtonState(),
                ),
            )
        }
        for (axis in GamepadAxis.entries) {
            val value = state.lastAxes[axis] ?: continue
            outbox.addLast(DeviceEvent.GamepadAxisChanged(state.portableId, axis, value))
        }
    }

    private fun applyChanged(gamepad: Win32XInputGamepad) {
        val state = devices[gamepad.identity] ?: return
        if (state.slot != gamepad.slot) return
        val controls = Win32GamepadMapping.map(gamepad) ?: return
        for (button in GamepadButton.entries) {
            val previous = state.lastButtons[button] ?: continue
            val current = controls.buttons[button] ?: continue
            if (previous == current) continue
            state.lastButtons[button] = current
            outbox.addLast(
                DeviceEvent.GamepadButtonChanged(
                    state.portableId,
                    button,
                    current.toButtonState(),
                ),
            )
        }
        for (axis in GamepadAxis.entries) {
            val previous = state.lastAxes[axis] ?: continue
            val current = controls.axes[axis] ?: continue
            if (previous == current) continue
            state.lastAxes[axis] = current
            outbox.addLast(DeviceEvent.GamepadAxisChanged(state.portableId, axis, current))
        }
    }

    private fun applyDisconnected(slot: Int, identity: Long) {
        val state = devices[identity] ?: return
        if (state.slot != slot) return
        devices.remove(identity)
        outbox.addLast(DeviceEvent.GamepadDisconnected(state.portableId))
    }

    private fun checkLoopThread() {
        check(isLoopThread()) { "Win32 gamepad state must be accessed from the event loop thread" }
    }

    private fun Boolean.toButtonState(): ButtonState =
        if (this) ButtonState.PRESSED else ButtonState.RELEASED

    private fun accumulateFailure(previous: Throwable?, error: Throwable): Throwable {
        if (previous == null) return error
        if (previous !== error) previous.addSuppressed(error)
        return previous
    }

    private data class CloseState(
        val monitor: AutoCloseable?,
        val failures: List<Throwable>,
    )

    private class DeviceState(
        val slot: Int,
        val portableId: GamepadId,
        controls: Win32GamepadControls,
    ) {
        val lastButtons = controls.buttons.toMutableMap()
        val lastAxes = controls.axes.toMutableMap()

        val info: GamepadInfo
            get() = GamepadInfo(
                id = portableId,
                name = null,
                buttonCount = lastButtons.size,
                axisCount = lastAxes.size,
            )
    }
}
