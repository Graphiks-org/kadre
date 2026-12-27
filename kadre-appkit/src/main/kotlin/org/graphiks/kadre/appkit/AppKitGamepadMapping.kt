package org.graphiks.kadre.appkit

import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton

/**
 * The standard GameController element names the backend recognizes.
 *
 * Production resolves every entry from the kffi `GCInput*` constants with
 * `ObjCRuntime.toJavaString`, so the mapping table uses the actual native names rather than
 * invented string literals. Tests substitute the same documented values through the constructor.
 */
internal enum class AppKitNativeControlName {
    BUTTON_A,
    BUTTON_B,
    BUTTON_X,
    BUTTON_Y,
    LEFT_SHOULDER,
    RIGHT_SHOULDER,
    LEFT_TRIGGER,
    RIGHT_TRIGGER,
    LEFT_THUMBSTICK,
    RIGHT_THUMBSTICK,
    LEFT_THUMBSTICK_BUTTON,
    RIGHT_THUMBSTICK_BUTTON,
    DIRECTION_PAD,
    BUTTON_MENU,
    BUTTON_OPTIONS,
    BUTTON_HOME,
}

/** One mapped digital button sample. */
internal data class AppKitButtonSample(val button: GamepadButton, val pressed: Boolean)

/** One mapped analog axis sample, already clamped to the portable contract range. */
internal data class AppKitAxisSample(val axis: GamepadAxis, val value: Double)

/**
 * The portable controls one native input maps to. A trigger produces both a digital button and an
 * analog axis; a direction pad produces four digital buttons; a thumbstick produces two axes.
 */
internal data class AppKitInputMapping(
    val buttons: List<AppKitButtonSample> = emptyList(),
    val axes: List<AppKitAxisSample> = emptyList(),
)

/** The logical standard control a native element name can denote. */
private enum class LogicalControl {
    SOUTH,
    EAST,
    WEST,
    NORTH,
    LEFT_BUMPER,
    RIGHT_BUMPER,
    LEFT_TRIGGER,
    RIGHT_TRIGGER,
    LEFT_STICK_BUTTON,
    RIGHT_STICK_BUTTON,
    DPAD,
    LEFT_STICK_AXES,
    RIGHT_STICK_AXES,
    START,
    SELECT,
    HOME,
}

/**
 * The pure standard-control mapping, with no native calls and no state.
 *
 * An input maps only when every one of its native names is recognized and all of them denote the
 * same logical control, and when the input kind matches that control (buttons for digital controls
 * and triggers, direction pads for the dpad and thumbsticks). Unknown names, `Other` elements,
 * inputs whose names span several controls (ambiguous or changed aliases), kind mismatches and
 * non-finite values are all ignored by returning `null`, so they never change a pad's recognized
 * button or axis counts.
 *
 * Sign conventions follow the GameController direction pad, whose axes are already positive
 * up/right: stick Y passes through unnegated into the kadre positive-up contract, and the dpad
 * derives up=+Y, down=-Y, left=-X, right=+X with a [DPAD_PRESS_THRESHOLD] digital threshold.
 * Stick axes are clamped to `-1.0..1.0` and trigger axes to `0.0..1.0`.
 */
internal class AppKitGamepadMapping(names: Map<AppKitNativeControlName, String>) {
    private val controlsByName: Map<String, Set<LogicalControl>> = run {
        val mutable = mutableMapOf<String, MutableSet<LogicalControl>>()
        fun bind(name: AppKitNativeControlName, control: LogicalControl) {
            val resolved = names[name] ?: return
            mutable.getOrPut(resolved) { mutableSetOf() }.add(control)
        }
        bind(AppKitNativeControlName.BUTTON_A, LogicalControl.SOUTH)
        bind(AppKitNativeControlName.BUTTON_B, LogicalControl.EAST)
        bind(AppKitNativeControlName.BUTTON_X, LogicalControl.WEST)
        bind(AppKitNativeControlName.BUTTON_Y, LogicalControl.NORTH)
        bind(AppKitNativeControlName.LEFT_SHOULDER, LogicalControl.LEFT_BUMPER)
        bind(AppKitNativeControlName.RIGHT_SHOULDER, LogicalControl.RIGHT_BUMPER)
        bind(AppKitNativeControlName.LEFT_TRIGGER, LogicalControl.LEFT_TRIGGER)
        bind(AppKitNativeControlName.RIGHT_TRIGGER, LogicalControl.RIGHT_TRIGGER)
        bind(AppKitNativeControlName.LEFT_THUMBSTICK_BUTTON, LogicalControl.LEFT_STICK_BUTTON)
        bind(AppKitNativeControlName.RIGHT_THUMBSTICK_BUTTON, LogicalControl.RIGHT_STICK_BUTTON)
        bind(AppKitNativeControlName.DIRECTION_PAD, LogicalControl.DPAD)
        bind(AppKitNativeControlName.LEFT_THUMBSTICK, LogicalControl.LEFT_STICK_AXES)
        bind(AppKitNativeControlName.RIGHT_THUMBSTICK, LogicalControl.RIGHT_STICK_AXES)
        bind(AppKitNativeControlName.BUTTON_MENU, LogicalControl.START)
        bind(AppKitNativeControlName.BUTTON_OPTIONS, LogicalControl.SELECT)
        bind(AppKitNativeControlName.BUTTON_HOME, LogicalControl.HOME)
        mutable
    }

    /** Maps one detached input, or returns `null` when the input must be ignored. */
    fun map(input: AppKitNativeInput): AppKitInputMapping? {
        if (input is AppKitNativeInput.Other) return null
        if (input.nativeNames.isEmpty()) return null
        val controls = mutableSetOf<LogicalControl>()
        for (name in input.nativeNames) {
            val bound = controlsByName[name] ?: return null
            if (bound.size != 1) return null
            controls += bound.first()
        }
        if (controls.size != 1) return null
        return when (controls.first()) {
            LogicalControl.SOUTH -> digitalButton(input, GamepadButton.SOUTH)
            LogicalControl.EAST -> digitalButton(input, GamepadButton.EAST)
            LogicalControl.WEST -> digitalButton(input, GamepadButton.WEST)
            LogicalControl.NORTH -> digitalButton(input, GamepadButton.NORTH)
            LogicalControl.LEFT_BUMPER -> digitalButton(input, GamepadButton.LEFT_BUMPER)
            LogicalControl.RIGHT_BUMPER -> digitalButton(input, GamepadButton.RIGHT_BUMPER)
            LogicalControl.LEFT_STICK_BUTTON -> digitalButton(input, GamepadButton.LEFT_STICK)
            LogicalControl.RIGHT_STICK_BUTTON -> digitalButton(input, GamepadButton.RIGHT_STICK)
            LogicalControl.START -> digitalButton(input, GamepadButton.START)
            LogicalControl.SELECT -> digitalButton(input, GamepadButton.SELECT)
            LogicalControl.HOME -> digitalButton(input, GamepadButton.HOME)
            LogicalControl.LEFT_TRIGGER ->
                trigger(input, GamepadButton.LEFT_TRIGGER, GamepadAxis.LEFT_TRIGGER)
            LogicalControl.RIGHT_TRIGGER ->
                trigger(input, GamepadButton.RIGHT_TRIGGER, GamepadAxis.RIGHT_TRIGGER)
            LogicalControl.DPAD -> directionPadButtons(input)
            LogicalControl.LEFT_STICK_AXES ->
                stickAxes(input, GamepadAxis.LEFT_STICK_X, GamepadAxis.LEFT_STICK_Y)
            LogicalControl.RIGHT_STICK_AXES ->
                stickAxes(input, GamepadAxis.RIGHT_STICK_X, GamepadAxis.RIGHT_STICK_Y)
        }
    }

    private fun digitalButton(input: AppKitNativeInput, button: GamepadButton): AppKitInputMapping? {
        val buttonInput = input as? AppKitNativeInput.Button ?: return null
        // Non-finite values are ignored on every path, digital buttons included, so the code
        // matches the documented contract.
        if (!buttonInput.value.isFinite()) return null
        return AppKitInputMapping(buttons = listOf(AppKitButtonSample(button, buttonInput.pressed)))
    }

    private fun trigger(
        input: AppKitNativeInput,
        button: GamepadButton,
        axis: GamepadAxis,
    ): AppKitInputMapping? {
        val buttonInput = input as? AppKitNativeInput.Button ?: return null
        if (!buttonInput.value.isFinite()) return null
        return AppKitInputMapping(
            buttons = listOf(AppKitButtonSample(button, buttonInput.pressed)),
            axes = listOf(
                AppKitAxisSample(axis, buttonInput.value.toDouble().coerceIn(0.0, 1.0)),
            ),
        )
    }

    private fun directionPadButtons(input: AppKitNativeInput): AppKitInputMapping? {
        val pad = input as? AppKitNativeInput.DirectionPad ?: return null
        if (!pad.x.isFinite() || !pad.y.isFinite()) return null
        return AppKitInputMapping(
            buttons = listOf(
                AppKitButtonSample(GamepadButton.DPAD_UP, pad.y >= DPAD_PRESS_THRESHOLD),
                AppKitButtonSample(GamepadButton.DPAD_DOWN, pad.y <= -DPAD_PRESS_THRESHOLD),
                AppKitButtonSample(GamepadButton.DPAD_LEFT, pad.x <= -DPAD_PRESS_THRESHOLD),
                AppKitButtonSample(GamepadButton.DPAD_RIGHT, pad.x >= DPAD_PRESS_THRESHOLD),
            ),
        )
    }

    private fun stickAxes(
        input: AppKitNativeInput,
        xAxis: GamepadAxis,
        yAxis: GamepadAxis,
    ): AppKitInputMapping? {
        val pad = input as? AppKitNativeInput.DirectionPad ?: return null
        if (!pad.x.isFinite() || !pad.y.isFinite()) return null
        return AppKitInputMapping(
            axes = listOf(
                AppKitAxisSample(xAxis, pad.x.toDouble().coerceIn(-1.0, 1.0)),
                AppKitAxisSample(yAxis, pad.y.toDouble().coerceIn(-1.0, 1.0)),
            ),
        )
    }

    private companion object {
        /** Digital dpad press threshold on a `-1.0..1.0` direction-pad axis. */
        const val DPAD_PRESS_THRESHOLD: Float = 0.5f
    }
}
