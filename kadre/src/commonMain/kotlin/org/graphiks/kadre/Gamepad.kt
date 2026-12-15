package org.graphiks.kadre

import kotlin.jvm.JvmInline

/** Identity of a connected gamepad, stable until it is disconnected. */
@JvmInline
public value class GamepadId(public val raw: Long)

/** Physical gamepad buttons, in the position-based vocabulary of console controllers. */
public enum class GamepadButton {
    SOUTH, EAST, WEST, NORTH,
    LEFT_BUMPER, RIGHT_BUMPER,
    LEFT_TRIGGER, RIGHT_TRIGGER,
    LEFT_STICK, RIGHT_STICK,
    DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT,
    START, SELECT, HOME,
}

/** Gamepad axes. Sticks are centred on `0.0`; triggers rest at `0.0`. */
public enum class GamepadAxis {
    LEFT_STICK_X, LEFT_STICK_Y,
    RIGHT_STICK_X, RIGHT_STICK_Y,
    LEFT_TRIGGER, RIGHT_TRIGGER,
}

/** Static description of a connected gamepad. */
public data class GamepadInfo(
    public val id: GamepadId,
    public val name: String?,
    public val buttonCount: Int,
    public val axisCount: Int,
)

/**
 * Available gamepads.
 *
 * State is delivered through [DeviceEvent.GamepadButton] and [DeviceEvent.GamepadAxis] rather than
 * polled, because the three native sources disagree about polling semantics (evdev is a stream,
 * XInput is polled, GameController is notification-driven). Normalising them to a poll would either
 * lose events or force a busy loop.
 */
public interface GamepadSource {
    public fun gamepads(): List<GamepadInfo>

    /** Request rumble, where supported. Not all pads expose it, and none expose it portably. */
    public fun setRumble(
        id: GamepadId,
        left: Double,
        right: Double,
        durationMillis: Long,
    ): RequestResult<Unit>
}
