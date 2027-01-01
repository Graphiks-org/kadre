package org.graphiks.kadre.win32

import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton
import org.graphiks.kffi.win32.managed.Win32XInputGamepad

/** Recognized portable controls and their current values for one XInput observation. */
internal data class Win32GamepadControls(
    val buttons: Map<GamepadButton, Boolean>,
    val axes: Map<GamepadAxis, Double>,
)

/**
 * Maps the standard XInput gamepad subtype without inventing controls the device did not report.
 * XInput has no standard Guide button, so [GamepadButton.HOME] is never synthesized. Trigger
 * buttons use the platform threshold while their axes retain the full analog range. Stick values
 * inside the platform deadzones become zero; values outside keep endpoint normalization without
 * an additional rescaling policy.
 */
internal object Win32GamepadMapping {
    fun map(gamepad: Win32XInputGamepad): Win32GamepadControls? {
        val capabilities = gamepad.capabilities
        if (capabilities.type != XINPUT_DEVTYPE_GAMEPAD ||
            capabilities.subType != XINPUT_DEVSUBTYPE_GAMEPAD
        ) {
            return null
        }
        val state = gamepad.state
        val buttons = mutableMapOf<GamepadButton, Boolean>()
        for (binding in DIGITAL_BUTTON_BINDINGS) {
            if (capabilities.buttons and binding.mask == 0) continue
            buttons[binding.button] = state.buttons and binding.mask != 0
        }
        if (capabilities.leftTrigger != 0) {
            buttons[GamepadButton.LEFT_TRIGGER] = state.leftTrigger > XINPUT_TRIGGER_THRESHOLD
        }
        if (capabilities.rightTrigger != 0) {
            buttons[GamepadButton.RIGHT_TRIGGER] = state.rightTrigger > XINPUT_TRIGGER_THRESHOLD
        }

        val axes = mutableMapOf<GamepadAxis, Double>()
        if (capabilities.thumbLX != 0) {
            axes[GamepadAxis.LEFT_STICK_X] = win32Stick(state.thumbLX, XINPUT_LEFT_THUMB_DEADZONE)
        }
        if (capabilities.thumbLY != 0) {
            axes[GamepadAxis.LEFT_STICK_Y] = win32Stick(state.thumbLY, XINPUT_LEFT_THUMB_DEADZONE)
        }
        if (capabilities.thumbRX != 0) {
            axes[GamepadAxis.RIGHT_STICK_X] = win32Stick(state.thumbRX, XINPUT_RIGHT_THUMB_DEADZONE)
        }
        if (capabilities.thumbRY != 0) {
            axes[GamepadAxis.RIGHT_STICK_Y] = win32Stick(state.thumbRY, XINPUT_RIGHT_THUMB_DEADZONE)
        }
        if (capabilities.leftTrigger != 0) {
            axes[GamepadAxis.LEFT_TRIGGER] = win32Trigger(state.leftTrigger)
        }
        if (capabilities.rightTrigger != 0) {
            axes[GamepadAxis.RIGHT_TRIGGER] = win32Trigger(state.rightTrigger)
        }
        return Win32GamepadControls(buttons, axes)
    }
}

private data class Win32DigitalButtonBinding(
    val button: GamepadButton,
    val mask: Int,
)

private val DIGITAL_BUTTON_BINDINGS = listOf(
    Win32DigitalButtonBinding(GamepadButton.SOUTH, 0x1000),
    Win32DigitalButtonBinding(GamepadButton.EAST, 0x2000),
    Win32DigitalButtonBinding(GamepadButton.WEST, 0x4000),
    Win32DigitalButtonBinding(GamepadButton.NORTH, 0x8000),
    Win32DigitalButtonBinding(GamepadButton.LEFT_BUMPER, 0x0100),
    Win32DigitalButtonBinding(GamepadButton.RIGHT_BUMPER, 0x0200),
    Win32DigitalButtonBinding(GamepadButton.LEFT_STICK, 0x0040),
    Win32DigitalButtonBinding(GamepadButton.RIGHT_STICK, 0x0080),
    Win32DigitalButtonBinding(GamepadButton.DPAD_UP, 0x0001),
    Win32DigitalButtonBinding(GamepadButton.DPAD_DOWN, 0x0002),
    Win32DigitalButtonBinding(GamepadButton.DPAD_LEFT, 0x0004),
    Win32DigitalButtonBinding(GamepadButton.DPAD_RIGHT, 0x0008),
    Win32DigitalButtonBinding(GamepadButton.START, 0x0010),
    Win32DigitalButtonBinding(GamepadButton.SELECT, 0x0020),
)

private const val XINPUT_DEVTYPE_GAMEPAD: Int = 0x01
private const val XINPUT_DEVSUBTYPE_GAMEPAD: Int = 0x01
private const val XINPUT_LEFT_THUMB_DEADZONE: Int = 7_849
private const val XINPUT_RIGHT_THUMB_DEADZONE: Int = 8_689
private const val XINPUT_TRIGGER_THRESHOLD: Int = 30

private fun win32Stick(raw: Int, deadzone: Int): Double {
    if (raw > -deadzone && raw < deadzone) return 0.0
    return (if (raw >= 0) raw / 32_767.0 else raw / 32_768.0).coerceIn(-1.0, 1.0)
}

private fun win32Trigger(raw: Int): Double = (raw / 255.0).coerceIn(0.0, 1.0)
