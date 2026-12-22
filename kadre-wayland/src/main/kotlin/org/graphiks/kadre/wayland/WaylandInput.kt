package org.graphiks.kadre.wayland

import kotlin.math.roundToInt
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.evdev.fromEvdev
import org.graphiks.kffi.wayland.managed.WaylandInputListener
import org.graphiks.kffi.wayland.managed.WaylandKeyboardEvent
import org.graphiks.kffi.wayland.managed.WaylandPointerEvent
import org.graphiks.kffi.wayland.managed.WaylandSeat

/**
 * Turns the payloads of one `wl_seat` into [WindowEvent]s addressed to a window.
 *
 * Three properties of the protocol shape this class, and each of them is a way to be subtly wrong:
 *
 * - Only `enter` names a surface. `motion`, `button` and `axis` name none, so the pointer target is
 *   whatever the last `enter` said. Holding it as state is not a shortcut, it is the protocol.
 * - `wl_pointer.frame` delimits a group that must be applied atomically. A wheel notch arrives as
 *   `axis` (continuous) plus `value120` (discrete) inside one frame, so emitting on every message
 *   would deliver each notch twice, once in lines and once in pixels.
 * - `wl_keyboard.modifiers` follows the `key` that changed it, in the same batch. Reading modifiers
 *   eagerly therefore reports the state from before the press for the very key that pressed it, so
 *   keys are buffered and flushed with the modifier state the batch ends on.
 *
 * Logical keys and text are absent on purpose: both need `xkbcommon` to interpret the keymap, which
 * this backend does not link. [WindowEvent.Key.logical] is `null` and no [WindowEvent.Text] is
 * produced, rather than passing the physical key off as a character.
 */
internal class WaylandInput(
    private val seat: WaylandSeat,
    private val capabilities: SeatCapabilities,
    private val windowAt: (address: Long) -> WaylandWindow?,
    private val emit: (WaylandWindow, WindowEvent) -> Unit,
) : AutoCloseable {

    private val listeners: MutableList<WaylandInputListener> = mutableListOf()

    private val pressed: PressedKeys = PressedKeys()

    private val pendingKeys: MutableList<PendingKey> = mutableListOf()

    private val scroll: ScrollAccumulator = ScrollAccumulator()

    private var modifiers: Modifiers = Modifiers.NONE

    private var keyboardSurface: Long = 0L

    private var pointerWindow: WaylandWindow? = null

    private var pointerPosition: PhysicalPosition = PhysicalPosition(0, 0)

    private var closed: Boolean = false

    /**
     * Subscribe to the seat. Safe before the capabilities are known: kffi defers `get_pointer` and
     * `get_keyboard` until the compositor has announced them, because requesting one early is a
     * protocol error.
     */
    fun install() {
        check(!closed) { "this input source has been closed" }
        listeners += seat.addSeatListener(onCapabilities = capabilities::accept)
        listeners += seat.addKeyboardListener(::onKeyboard)
        listeners += seat.addPointerListener(::onPointer)
    }

    /**
     * Deliver what the current dispatch batch produced.
     *
     * Called once the socket has been drained, never from inside an upcall: the events must reach the
     * application from the loop, not from libwayland's stack.
     */
    fun flush() {
        flushKeys()
        flushScroll()
    }

    override fun close() {
        if (closed) return
        closed = true
        listeners.forEach { listener -> listener.revoke() }
        listeners.clear()
        pendingKeys.clear()
        pressed.clear()
        scroll.clear()
        pointerWindow = null
    }

    private fun onKeyboard(event: WaylandKeyboardEvent) {
        when (event.kind) {
            // The keymap is read here and discarded: without xkbcommon it cannot be turned into key
            // symbols, and the fd belongs to libwayland. Named anyway so the omission is visible.
            WaylandKeyboardEvent.Kind.Keymap -> Unit

            WaylandKeyboardEvent.Kind.Enter -> {
                flushKeys()
                keyboardSurface = event.surfaceAddress
                // Seeded from the compositor: after a focus change the keys already held must not
                // read as fresh presses, and their repeats must still be detected.
                pressed.seed(event.pressedKeys)
                windowAt(event.surfaceAddress)?.let { window ->
                    emit(window, WindowEvent.Focused(true))
                }
            }

            WaylandKeyboardEvent.Kind.Leave -> {
                flushKeys()
                windowAt(keyboardSurface)?.let { window ->
                    emit(window, WindowEvent.Focused(false))
                }
                keyboardSurface = 0L
                pressed.clear()
            }

            WaylandKeyboardEvent.Kind.Key -> {
                val down = event.state == KEY_STATE_PRESSED
                // A press for a key already down is the compositor repeating it. The contract says
                // repeat is flagged, not generated: the backend does not own a repeat timer.
                val repeat = if (down) pressed.down(event.key) else false
                if (!down) pressed.up(event.key)
                pendingKeys += PendingKey(event.key, down, repeat)
            }

            WaylandKeyboardEvent.Kind.Modifiers -> modifiers = waylandModifiers(
                depressed = event.modsDepressed,
                locked = event.modsLocked,
            )

            // The compositor's repeat rate. Not used: this backend flags repeats, it does not make
            // them, so the application stays in charge of its own repeat policy.
            WaylandKeyboardEvent.Kind.RepeatInfo -> Unit
        }
    }

    private fun onPointer(event: WaylandPointerEvent) {
        when (event.kind) {
            WaylandPointerEvent.Kind.Enter -> {
                val window = windowAt(event.surfaceAddress)
                pointerWindow = window
                pointerPosition = toPhysical(event.x, event.y)
                if (window != null) {
                    emit(window, WindowEvent.PointerEntered(true))
                    emit(window, WindowEvent.PointerMoved(pointerPosition))
                }
            }

            WaylandPointerEvent.Kind.Leave -> {
                flushScroll()
                pointerWindow?.let { window -> emit(window, WindowEvent.PointerEntered(false)) }
                pointerWindow = null
            }

            WaylandPointerEvent.Kind.Motion -> {
                pointerPosition = toPhysical(event.x, event.y)
                pointerWindow?.let { window -> emit(window, WindowEvent.PointerMoved(pointerPosition)) }
            }

            WaylandPointerEvent.Kind.Button -> {
                val button = mouseButton(event.button)
                val state = if (event.state == KEY_STATE_PRESSED) ButtonState.PRESSED else ButtonState.RELEASED
                pointerWindow?.let { window ->
                    emit(window, WindowEvent.PointerButton(button, state, pointerPosition))
                }
            }

            WaylandPointerEvent.Kind.Axis -> scroll.axis(event.axis, event.value)

            WaylandPointerEvent.Kind.AxisValue120 -> scroll.value120(event.axis, event.discrete)

            // Superseded by AxisValue120, which carries the same notch in a unit that does not
            // depend on the compositor's chosen step. Counting both would double every wheel click.
            WaylandPointerEvent.Kind.AxisDiscrete -> Unit

            // Marks the end of a kinetic scroll, not of the frame: the accumulated delta is still
            // owed to the application.
            WaylandPointerEvent.Kind.AxisStop -> Unit

            WaylandPointerEvent.Kind.AxisSource -> Unit

            WaylandPointerEvent.Kind.Frame -> flushScroll()
        }
    }

    private fun flushKeys() {
        if (pendingKeys.isEmpty()) return
        val window = windowAt(keyboardSurface)
        if (window == null) {
            pendingKeys.clear()
            return
        }
        val current = modifiers
        for (key in pendingKeys) {
            emit(
                window,
                WindowEvent.Key(
                    physical = PhysicalKey.fromEvdev(key.code),
                    // No xkbcommon: the physical key is known, the character it types is not.
                    logical = null,
                    state = if (key.down) ButtonState.PRESSED else ButtonState.RELEASED,
                    repeat = key.repeat,
                    modifiers = current,
                ),
            )
        }
        pendingKeys.clear()
    }

    private fun flushScroll() {
        val delta = scroll.take() ?: return
        pointerWindow?.let { window ->
            emit(window, WindowEvent.Scroll(delta, pointerPosition))
        }
    }

    private fun toPhysical(x: Double, y: Double): PhysicalPosition =
        PhysicalPosition(x.roundToInt(), y.roundToInt())

    private class PendingKey(
        val code: Int,
        val down: Boolean,
        val repeat: Boolean,
    )

    private companion object {
        /** `wl_keyboard.key_state` and `wl_pointer.button_state` share the encoding. */
        const val KEY_STATE_PRESSED: Int = 1
    }
}

/**
 * What the compositor last announced about its seat.
 *
 * Written from the dispatch thread, read by [WaylandToolkit.supports] from any thread: a seat starts
 * with no capability at all and gains them when a device appears, so the answer is a moving target
 * and not a platform constant. A headless session really does announce `0` before any input device
 * exists, which is why claiming input from the mere presence of a seat would be a lie.
 */
internal class SeatCapabilities {

    @Volatile
    private var bits: Int = 0

    fun accept(announced: Int) {
        bits = announced
    }

    fun has(mask: Int): Boolean = bits and mask != 0
}

/**
 * Which keys are currently down, and therefore which presses are repeats.
 *
 * The compositor repeats keys on its own schedule, so the backend cannot know a press was generated
 * rather than typed by looking at the event alone. It can know whether the key was already down,
 * which is the difference the contract asks for: [WindowEvent.Key.repeat] flags a repeat, it does not
 * ask the backend to produce one.
 *
 * Seeding matters as much as tracking: `wl_keyboard.enter` lists the keys held at focus time, and a
 * key held across a focus change must not read as a fresh press.
 */
internal class PressedKeys {

    private val codes: MutableSet<Int> = HashSet()

    /** Records a press; returns `true` when the key was already down, so this press is a repeat. */
    fun down(code: Int): Boolean = !codes.add(code)

    fun up(code: Int) {
        codes.remove(code)
    }

    fun seed(held: IntArray) {
        codes.clear()
        held.forEach { code -> codes.add(code) }
    }

    fun clear() {
        codes.clear()
    }
}

/**
 * Accumulates one pointer frame into a single [ScrollDelta].
 *
 * The choice between lines and pixels is made per frame, not per message: a wheel sends `value120`
 * and a trackpad does not, so a frame that carries discrete units is a wheel and one that carries
 * only continuous values is a precision device. Reporting a wheel in lines is what lets a consumer
 * scroll by item instead of by a compositor-chosen number of pixels.
 *
 * Positive values mean down and right, which is what `wl_pointer.axis` reports for a wheel pushed
 * away from the user.
 */
internal class ScrollAccumulator {

    private var pixelsX: Double = 0.0
    private var pixelsY: Double = 0.0
    private var unitsX: Int = 0
    private var unitsY: Int = 0
    private var hasUnits: Boolean = false

    fun axis(index: Int, value: Double) {
        when (index) {
            AXIS_VERTICAL -> pixelsY += value
            AXIS_HORIZONTAL -> pixelsX += value
            else -> Unit
        }
    }

    fun value120(index: Int, units: Int) {
        hasUnits = true
        when (index) {
            AXIS_VERTICAL -> unitsY += units
            AXIS_HORIZONTAL -> unitsX += units
            else -> Unit
        }
    }

    /** The frame's delta, or `null` when it carried no scroll. Resets the accumulator. */
    fun take(): ScrollDelta? {
        val delta = when {
            hasUnits -> ScrollDelta.Lines(unitsX / UNITS_PER_LINE.toDouble(), unitsY / UNITS_PER_LINE.toDouble())
            pixelsX != 0.0 || pixelsY != 0.0 -> ScrollDelta.Pixels(pixelsX, pixelsY)
            else -> null
        }
        clear()
        return delta
    }

    fun clear() {
        pixelsX = 0.0
        pixelsY = 0.0
        unitsX = 0
        unitsY = 0
        hasUnits = false
    }

    private companion object {
        const val AXIS_VERTICAL: Int = 0
        const val AXIS_HORIZONTAL: Int = 1

        /** `wl_pointer.axis_value120` defines one notch as 120. */
        const val UNITS_PER_LINE: Int = 120
    }
}

/**
 * The xkb modifier masks, decoded.
 *
 * `depressed` and `locked` are the "real modifiers" of the keymap: bit 0 is Shift, bit 1 is Lock,
 * bit 2 is Control, then Mod1..Mod5. Mapping Mod1 to Alt and Mod4 to Meta is the convention every
 * desktop compositor installs for a PC keyboard; a keymap that binds something else to Mod1 would be
 * misreported, and the alternative — decoding the keymap without xkbcommon — is not available here.
 *
 * `latched` is ignored on purpose: it only becomes non-zero for sticky keys, a feature the
 * compositor handles before the client sees the event.
 */
internal fun waylandModifiers(depressed: Int, locked: Int): Modifiers {
    val active = depressed or locked
    var bits = 0
    if (active and MASK_SHIFT != 0) bits = bits or Modifiers.SHIFT
    if (active and MASK_LOCK != 0) bits = bits or Modifiers.CAPS_LOCK
    if (active and MASK_CONTROL != 0) bits = bits or Modifiers.CONTROL
    if (active and MASK_MOD1 != 0) bits = bits or Modifiers.ALT
    if (active and MASK_MOD2 != 0) bits = bits or Modifiers.NUM_LOCK
    if (active and MASK_MOD4 != 0) bits = bits or Modifiers.META
    return Modifiers(bits)
}

/** `linux/input-event-codes.h` button codes, as `wl_pointer.button` reports them. */
internal fun mouseButton(code: Int): MouseButton = when (code) {
    BTN_LEFT -> MouseButton.LEFT
    BTN_RIGHT -> MouseButton.RIGHT
    BTN_MIDDLE -> MouseButton.MIDDLE
    BTN_SIDE, BTN_BACK -> MouseButton.BACK
    BTN_EXTRA, BTN_FORWARD -> MouseButton.FORWARD
    else -> MouseButton.OTHER
}

private const val MASK_SHIFT: Int = 1
private const val MASK_LOCK: Int = 2
private const val MASK_CONTROL: Int = 4
private const val MASK_MOD1: Int = 8
private const val MASK_MOD2: Int = 16
private const val MASK_MOD4: Int = 64

private const val BTN_LEFT: Int = 0x110
private const val BTN_RIGHT: Int = 0x111
private const val BTN_MIDDLE: Int = 0x112
private const val BTN_SIDE: Int = 0x113
private const val BTN_EXTRA: Int = 0x114
private const val BTN_FORWARD: Int = 0x115
private const val BTN_BACK: Int = 0x116
