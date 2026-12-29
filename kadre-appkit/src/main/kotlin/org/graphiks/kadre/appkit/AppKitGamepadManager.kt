package org.graphiks.kadre.appkit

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
import org.graphiks.kffi.posix.DarwinProcess

/**
 * The AppKit gamepad manager: one [GamepadSource] per event-loop host.
 *
 * Native callbacks — lifecycle notifications and physical-input observations — only append
 * detached events to a lock-protected FIFO and call [onWakeUp] outside that lock; they never call
 * the application and never touch manager state. All state transitions happen on the loop thread
 * when pending events are folded, which [drain] does together with pointer events and which
 * [gamepads] also does so a pad connected before `onStart` is already visible there.
 *
 * The kffi monitor registers controllers that were already connected when it opened without
 * emitting a Connected event, so initialization additionally enumerates the session's
 * [AppKitGamepadNativeSession.controllers] snapshot into the same FIFO, with one wake for the
 * whole batch; a live Connected replay of the same native id is deduplicated at fold time.
 *
 * Folding preserves per-source FIFO order and button press/release pairs, suppresses samples equal
 * to the last delivered state, and drops input that arrives after its controller disconnected or
 * after close. A connect emits [DeviceEvent.GamepadConnected] followed by a complete initial
 * button/axis snapshot — neutral values included, in stable enum order — documented as snapshot
 * notifications, not physical transitions during launch. A disconnect emits exactly one
 * [DeviceEvent.GamepadDisconnected], removes the info and closes that observation; a reconnect
 * allocates a fresh portable [GamepadId] and a fresh snapshot. Portable ids are allocated here,
 * never derived from the opaque native identity.
 *
 * Fold-time native calls are failure-isolated: an unexpected [AppKitGamepadNativeSession.observeInput]
 * failure degrades to the snapshot-only connection, and an observation close failure during a
 * disconnect never aborts the fold — owed events are still delivered and the loop stays alive.
 * Such failures are recorded and rethrown at [close] as the primary failure, never silently.
 * Construction is likewise exception-safe: any failure after the native session opened closes it
 * before rethrowing.
 *
 * Rumble is intentionally not implemented: [setRumble] returns [RequestError.Unsupported] while
 * the source is active and [RequestError.Invalid] after close, and makes no haptics calls.
 */
internal class AppKitGamepadManager(
    opener: AppKitGamepadNativeOpener,
    private val onWakeUp: () -> Unit,
    namesProvider: () -> Map<AppKitNativeControlName, String>,
    private val isLoopThread: () -> Boolean = { DarwinProcess.isMainThread() },
) : GamepadSource, AutoCloseable {

    // Declared before the session on purpose: the opener synchronously delivers initial
    // controllers into onNativeLifecycle, which only appends to this queue under this lock.
    private val lock = ReentrantLock()
    private val pending = ArrayDeque<PendingNativeEvent>()
    private var closed = false

    private val session: AppKitGamepadNativeSession = opener.open(::onNativeLifecycle)

    // Resolved after the session opened: creating the monitor is what loads the GameController
    // framework whose GCInput* name symbols are resolved. Any failure after the open — the
    // controllers() snapshot, the initial enqueue wake, name resolution or mapping construction —
    // closes the session before rethrowing, so no observer or retained controller leaks; the
    // primary failure is preserved with any close failure suppressed, and closed=true drops
    // already-admitted late callbacks without a wake.
    private val mapping: AppKitGamepadMapping = try {
        enqueueInitial(session.controllers())
        AppKitGamepadMapping(namesProvider())
    } catch (failure: Throwable) {
        lock.withLock {
            closed = true
            pending.clear()
        }
        try {
            session.close()
        } catch (closeFailure: Throwable) {
            failure.addSuppressed(closeFailure)
        }
        throw failure
    }

    // Loop-thread-confined state; native callbacks never touch any of it.
    private val outbox = ArrayDeque<DeviceEvent>()
    private val devices = LinkedHashMap<AppKitGamepadNativeId, DeviceState>()
    private var nextPortableId = 1L

    /**
     * Fold-time native failures, recorded instead of thrown through a fold so owed events are
     * still delivered and the loop stays alive. Surfaced at [close] as the primary failure, with
     * any close failure suppressed — the same accumulation [close] already used.
     */
    private var pendingFailure: Throwable? = null

    /**
     * Current pads with their recognized button/axis counts. Folds pending native events first, so
     * a pad that connected before `onStart` is visible during it; empty after [close].
     */
    override fun gamepads(): List<GamepadInfo> {
        check(isLoopThread()) { "AppKit gamepads() must be called from the event loop thread" }
        foldPending()
        return devices.values.map { state -> state.info }
    }

    /**
     * Rumble is not implemented on AppKit in this PR: [RequestError.Unsupported] while the source
     * is active, [RequestError.Invalid] after close. No haptics call is ever made.
     */
    override fun setRumble(
        id: GamepadId,
        left: Double,
        right: Double,
        durationMillis: Long,
    ): RequestResult<Unit> = if (lock.withLock { closed }) {
        RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
    } else {
        RequestResult.Failure(
            RequestError.Unsupported("AppKit gamepad rumble is not implemented in this backend"),
        )
    }

    /** Drains folded events on the loop thread, delivered after pointer events. */
    fun drain(): List<DeviceEvent> {
        foldPending()
        val events = outbox.toList()
        outbox.clear()
        return events
    }

    /**
     * Terminal cleanup on the loop thread: drops every pending and undelivered event without a
     * synthetic disconnect, then closes each observation and finally the session, outside the
     * lock. Idempotent; late native callbacks are dropped by [enqueue]. A failure recorded during
     * a fold is rethrown here as the primary failure, with any close failure suppressed, so a
     * degraded fold is never silent.
     */
    override fun close() {
        val observations = lock.withLock {
            if (closed) {
                null
            } else {
                closed = true
                pending.clear()
                devices.values.mapNotNull { state -> state.observation }.also { devices.clear() }
            }
        } ?: return
        outbox.clear()
        var failure: Throwable? = pendingFailure.also { pendingFailure = null }
        for (observation in observations) {
            try {
                observation.close()
            } catch (error: Throwable) {
                failure = accumulateFailure(failure, error)
            }
        }
        try {
            session.close()
        } catch (error: Throwable) {
            failure = accumulateFailure(failure, error)
        }
        failure?.let { throw it }
    }

    /** Native lifecycle callback: append only, wake outside the lock. */
    private fun onNativeLifecycle(event: AppKitNativeLifecycle) {
        when (event) {
            is AppKitNativeLifecycle.Connected -> enqueue(PendingNativeEvent.Connected(event.gamepad))
            is AppKitNativeLifecycle.Disconnected ->
                enqueue(PendingNativeEvent.Disconnected(event.id))
        }
    }

    /** Native input callback: append only, wake outside the lock. */
    private fun onNativeInput(event: AppKitNativeInputEvent) {
        enqueue(PendingNativeEvent.Input(event))
    }

    private fun enqueue(event: PendingNativeEvent) {
        val accepted = lock.withLock {
            if (closed) {
                false
            } else {
                pending.addLast(event)
                true
            }
        }
        if (accepted) onWakeUp()
    }

    /** Appends the initial controller snapshot under one lock acquisition, with at most one wake. */
    private fun enqueueInitial(gamepads: List<AppKitNativeGamepad>) {
        if (gamepads.isEmpty()) return
        val accepted = lock.withLock {
            if (closed) {
                false
            } else {
                for (gamepad in gamepads) {
                    pending.addLast(PendingNativeEvent.Connected(gamepad))
                }
                true
            }
        }
        if (accepted) onWakeUp()
    }

    /** Folds every queued native event into loop-thread state, in FIFO order. */
    private fun foldPending() {
        while (true) {
            val event = lock.withLock { pending.removeFirstOrNull() } ?: break
            apply(event)
        }
    }

    private fun apply(event: PendingNativeEvent) {
        when (event) {
            is PendingNativeEvent.Connected -> applyConnected(event.gamepad)
            is PendingNativeEvent.Disconnected -> applyDisconnected(event.id)
            is PendingNativeEvent.Input -> applyInput(event.event)
        }
    }

    private fun applyConnected(gamepad: AppKitNativeGamepad) {
        if (devices.containsKey(gamepad.id)) return
        val state = DeviceState(GamepadId(nextPortableId++), gamepad.descriptor.vendorName)
        for (input in gamepad.initialInputs) {
            val mapped = mapping.map(input) ?: continue
            for (sample in mapped.buttons) {
                state.lastButtons[sample.button] = sample.pressed
            }
            for (sample in mapped.axes) {
                state.lastAxes[sample.axis] = sample.value
            }
        }
        // Install the observation before publishing the pad, so a failure never leaves a
        // half-connected device. An unexpected native failure degrades to the snapshot-only
        // connection — GamepadConnected plus the complete snapshot are still published — and is
        // recorded for [close] instead of being thrown through the fold.
        state.observation = try {
            session.observeInput(gamepad.id, ::onNativeInput)
        } catch (failure: Throwable) {
            recordFailure(failure)
            null
        }
        devices[gamepad.id] = state
        outbox.addLast(DeviceEvent.GamepadConnected(state.portableId))
        for (button in GamepadButton.entries) {
            val pressed = state.lastButtons[button] ?: continue
            outbox.addLast(
                DeviceEvent.GamepadButtonChanged(state.portableId, button, pressed.toButtonState()),
            )
        }
        for (axis in GamepadAxis.entries) {
            val value = state.lastAxes[axis] ?: continue
            outbox.addLast(DeviceEvent.GamepadAxisChanged(state.portableId, axis, value))
        }
    }

    private fun applyDisconnected(id: AppKitGamepadNativeId) {
        val state = devices.remove(id) ?: return
        // Publish the disconnect first and isolate the observation close: a native close failure
        // is recorded for [close] and never aborts the fold, so exactly one GamepadDisconnected
        // is delivered and the outbox is returned undiminished.
        outbox.addLast(DeviceEvent.GamepadDisconnected(state.portableId))
        try {
            state.observation?.close()
        } catch (failure: Throwable) {
            recordFailure(failure)
        }
    }

    private fun applyInput(event: AppKitNativeInputEvent) {
        val state = devices[event.id] ?: return
        val mapped = mapping.map(event.input) ?: return
        for (sample in mapped.buttons) {
            if (state.lastButtons[sample.button] != sample.pressed) {
                state.lastButtons[sample.button] = sample.pressed
                outbox.addLast(
                    DeviceEvent.GamepadButtonChanged(
                        state.portableId,
                        sample.button,
                        sample.pressed.toButtonState(),
                    ),
                )
            }
        }
        for (sample in mapped.axes) {
            if (state.lastAxes[sample.axis] != sample.value) {
                state.lastAxes[sample.axis] = sample.value
                outbox.addLast(
                    DeviceEvent.GamepadAxisChanged(state.portableId, sample.axis, sample.value),
                )
            }
        }
    }

    private fun Boolean.toButtonState(): ButtonState =
        if (this) ButtonState.PRESSED else ButtonState.RELEASED

    /** Records a fold-time native failure; the first is primary, later ones suppressed. */
    private fun recordFailure(failure: Throwable) {
        pendingFailure = accumulateFailure(pendingFailure, failure)
    }

    private fun accumulateFailure(previous: Throwable?, error: Throwable): Throwable =
        previous?.also { it.addSuppressed(error) } ?: error

    /** One connected controller's loop-thread state. */
    private class DeviceState(
        val portableId: GamepadId,
        val name: String?,
    ) {
        val lastButtons = mutableMapOf<GamepadButton, Boolean>()
        val lastAxes = mutableMapOf<GamepadAxis, Double>()
        var observation: AppKitNativeInputObservation? = null

        val info: GamepadInfo
            get() = GamepadInfo(portableId, name, lastButtons.size, lastAxes.size)
    }

    /** A detached native event waiting for the loop thread to fold it. */
    private sealed interface PendingNativeEvent {
        data class Connected(val gamepad: AppKitNativeGamepad) : PendingNativeEvent

        data class Disconnected(val id: AppKitGamepadNativeId) : PendingNativeEvent

        data class Input(val event: AppKitNativeInputEvent) : PendingNativeEvent
    }
}
