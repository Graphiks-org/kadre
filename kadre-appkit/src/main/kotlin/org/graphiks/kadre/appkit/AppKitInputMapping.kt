@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.math.roundToInt
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType

/**
 * The macOS virtual keycode for a portable physical position, or `null` when AppKit has no such key
 * or delivers it through another event path. Values come from Carbon HIToolbox `Events.h`.
 *
 * This direction is exhaustive over [Scancode], so adding a portable key breaks compilation until a
 * macOS code or an explicit absence is chosen. The reverse table used by [physicalKey] is derived
 * from it and cannot drift independently.
 */
internal fun Scancode.appKitKeyCode(): Short? = when (this) {
    Scancode.A -> 0x00
    Scancode.B -> 0x0B
    Scancode.C -> 0x08
    Scancode.D -> 0x02
    Scancode.E -> 0x0E
    Scancode.F -> 0x03
    Scancode.G -> 0x05
    Scancode.H -> 0x04
    Scancode.I -> 0x22
    Scancode.J -> 0x26
    Scancode.K -> 0x28
    Scancode.L -> 0x25
    Scancode.M -> 0x2E
    Scancode.N -> 0x2D
    Scancode.O -> 0x1F
    Scancode.P -> 0x23
    Scancode.Q -> 0x0C
    Scancode.R -> 0x0F
    Scancode.S -> 0x01
    Scancode.T -> 0x11
    Scancode.U -> 0x20
    Scancode.V -> 0x09
    Scancode.W -> 0x0D
    Scancode.X -> 0x07
    Scancode.Y -> 0x10
    Scancode.Z -> 0x06

    Scancode.DIGIT_0 -> 0x1D
    Scancode.DIGIT_1 -> 0x12
    Scancode.DIGIT_2 -> 0x13
    Scancode.DIGIT_3 -> 0x14
    Scancode.DIGIT_4 -> 0x15
    Scancode.DIGIT_5 -> 0x17
    Scancode.DIGIT_6 -> 0x16
    Scancode.DIGIT_7 -> 0x1A
    Scancode.DIGIT_8 -> 0x1C
    Scancode.DIGIT_9 -> 0x19

    Scancode.F1 -> 0x7A
    Scancode.F2 -> 0x78
    Scancode.F3 -> 0x63
    Scancode.F4 -> 0x76
    Scancode.F5 -> 0x60
    Scancode.F6 -> 0x61
    Scancode.F7 -> 0x62
    Scancode.F8 -> 0x64
    Scancode.F9 -> 0x65
    Scancode.F10 -> 0x6D
    Scancode.F11 -> 0x67
    Scancode.F12 -> 0x6F

    Scancode.ESCAPE -> 0x35
    Scancode.TAB -> 0x30
    Scancode.CAPS_LOCK -> 0x39
    Scancode.SPACE -> 0x31
    Scancode.ENTER -> 0x24
    Scancode.BACKSPACE -> 0x33
    Scancode.DELETE -> 0x75
    Scancode.INSERT -> 0x72 // kVK_Help is the Insert key on Apple full-size keyboards.
    Scancode.HOME -> 0x73
    Scancode.END -> 0x77
    Scancode.PAGE_UP -> 0x74
    Scancode.PAGE_DOWN -> 0x79

    Scancode.ARROW_UP -> 0x7E
    Scancode.ARROW_DOWN -> 0x7D
    Scancode.ARROW_LEFT -> 0x7B
    Scancode.ARROW_RIGHT -> 0x7C

    Scancode.SHIFT_LEFT -> 0x38
    Scancode.SHIFT_RIGHT -> 0x3C
    Scancode.CONTROL_LEFT -> 0x3B
    Scancode.CONTROL_RIGHT -> 0x3E
    Scancode.ALT_LEFT -> 0x3A
    Scancode.ALT_RIGHT -> 0x3D
    Scancode.META_LEFT -> 0x37
    Scancode.META_RIGHT -> 0x36

    Scancode.BACKQUOTE -> 0x32
    Scancode.MINUS -> 0x1B
    Scancode.EQUAL -> 0x18
    Scancode.BRACKET_LEFT -> 0x21
    Scancode.BRACKET_RIGHT -> 0x1E
    Scancode.BACKSLASH -> 0x2A
    Scancode.SEMICOLON -> 0x29
    Scancode.QUOTE -> 0x27
    Scancode.COMMA -> 0x2B
    Scancode.PERIOD -> 0x2F
    Scancode.SLASH -> 0x2C

    Scancode.NUMPAD_0 -> 0x52
    Scancode.NUMPAD_1 -> 0x53
    Scancode.NUMPAD_2 -> 0x54
    Scancode.NUMPAD_3 -> 0x55
    Scancode.NUMPAD_4 -> 0x56
    Scancode.NUMPAD_5 -> 0x57
    Scancode.NUMPAD_6 -> 0x58
    Scancode.NUMPAD_7 -> 0x59
    Scancode.NUMPAD_8 -> 0x5B
    Scancode.NUMPAD_9 -> 0x5C
    Scancode.NUMPAD_ADD -> 0x45
    Scancode.NUMPAD_SUBTRACT -> 0x4E
    Scancode.NUMPAD_MULTIPLY -> 0x43
    Scancode.NUMPAD_DIVIDE -> 0x4B
    Scancode.NUMPAD_DECIMAL -> 0x41
    Scancode.NUMPAD_ENTER -> 0x4C

    Scancode.NUM_LOCK -> 0x47 // kVK_ANSI_KeypadClear is the Mac num-lock key.
    Scancode.SCROLL_LOCK -> null
    Scancode.PRINT_SCREEN -> null
    Scancode.PAUSE -> null
    Scancode.CONTEXT_MENU -> 0x6E

    Scancode.INTL_BACKSLASH -> 0x0A
    Scancode.ISO_LEVEL3_SHIFT -> null
    Scancode.ABNT_C1 -> null
    Scancode.ABNT_C2 -> null
    Scancode.INTL_RO -> 0x5E
    Scancode.INTL_YEN -> 0x5D
    Scancode.KATAKANA_HIRAGANA -> 0x68
    Scancode.HENKAN -> null
    Scancode.MUHENKAN -> null
    Scancode.LANG1 -> null
    Scancode.LANG2 -> null
    Scancode.LANG3 -> null
    Scancode.LANG4 -> null
    Scancode.LANG5 -> null

    // Media and power keys use system-defined events rather than these virtual keycodes.
    Scancode.MEDIA_PLAY_PAUSE -> null
    Scancode.MEDIA_NEXT -> null
    Scancode.MEDIA_PREVIOUS -> null
    Scancode.MEDIA_STOP -> null
    Scancode.VOLUME_UP -> 0x48
    Scancode.VOLUME_DOWN -> 0x49
    Scancode.VOLUME_MUTE -> 0x4A
    Scancode.POWER -> null
    Scancode.SLEEP -> null
    Scancode.WAKE -> null
    Scancode.EJECT -> null
    Scancode.BRIGHTNESS_UP -> null
    Scancode.BRIGHTNESS_DOWN -> null
    Scancode.KEYBOARD_BACKLIGHT_UP -> null
    Scancode.KEYBOARD_BACKLIGHT_DOWN -> null
    Scancode.BROWSER_BACK -> null
    Scancode.BROWSER_FORWARD -> null
    Scancode.BROWSER_REFRESH -> null
    Scancode.BROWSER_STOP -> null
    Scancode.BROWSER_HOME -> null
    Scancode.LAUNCH_MAIL -> null
    Scancode.LAUNCH_CALCULATOR -> null
    Scancode.LAUNCH_MUSIC -> null
    Scancode.LAUNCH_APP1 -> null
    Scancode.LAUNCH_APP2 -> null
}

private val SCANCODES_BY_APP_KIT_CODE: Map<Int, Scancode> by lazy {
    Scancode.entries.mapNotNull { scancode ->
        scancode.appKitKeyCode()?.let { code -> code.toInt() to scancode }
    }.toMap()
}

/** Translates a macOS virtual keycode without inventing a portable name for an unknown key. */
internal fun physicalKey(code: Short): PhysicalKey {
    val named = SCANCODES_BY_APP_KIT_CODE[code.toInt()]
    return if (named != null) PhysicalKey.Named(named) else PhysicalKey.Native(code.toLong())
}

/** Decodes the device-independent modifier flags; NumericPad is not the NumLock key state. */
internal fun appKitModifiers(flags: NSEventModifierFlags): Modifiers {
    var bits = 0
    if (flags.contains(NSEventModifierFlags.NSEventModifierFlagShift)) bits = bits or Modifiers.SHIFT
    if (flags.contains(NSEventModifierFlags.NSEventModifierFlagControl)) bits = bits or Modifiers.CONTROL
    if (flags.contains(NSEventModifierFlags.NSEventModifierFlagOption)) bits = bits or Modifiers.ALT
    if (flags.contains(NSEventModifierFlags.NSEventModifierFlagCommand)) bits = bits or Modifiers.META
    if (flags.contains(NSEventModifierFlags.NSEventModifierFlagCapsLock)) bits = bits or Modifiers.CAPS_LOCK
    return Modifiers(bits)
}

/** AppKit numbers buttons from zero, independently of their portable declaration order. */
internal fun appKitMouseButton(number: Long): MouseButton = when (number) {
    0L -> MouseButton.LEFT
    1L -> MouseButton.RIGHT
    2L -> MouseButton.MIDDLE
    3L -> MouseButton.BACK
    4L -> MouseButton.FORWARD
    else -> MouseButton.OTHER
}

/** Converts a point in an unflipped AppKit view to physical pixels relative to its top-left. */
internal fun appKitPhysicalPosition(
    x: Double,
    y: Double,
    boundsOriginX: Double,
    boundsOriginY: Double,
    boundsHeight: Double,
    scale: Double,
): PhysicalPosition = PhysicalPosition(
    ((x - boundsOriginX) * scale).roundToInt(),
    ((boundsOriginY + boundsHeight - y) * scale).roundToInt(),
)

/**
 * Normalizes AppKit's device-dependent direction to the contract used by Wayland: positive values
 * mean down and right. `isDirectionInvertedFromDevice` reports the user's natural-scrolling choice.
 */
internal fun appKitScrollDelta(
    x: Double,
    y: Double,
    precise: Boolean,
    inverted: Boolean,
): ScrollDelta {
    val sign = if (inverted) 1.0 else -1.0
    return if (precise) {
        ScrollDelta.Pixels(x * sign, y * sign)
    } else {
        ScrollDelta.Lines(x * sign, y * sign)
    }
}

/** Command+Q is reserved as a close request so AppKit never terminates the host JVM. */
internal fun isCommandQ(
    type: NSEventType,
    modifiers: NSEventModifierFlags,
    keyCode: Short,
): Boolean = type == NSEventType.NSEventTypeKeyDown &&
    keyCode == COMMAND_Q_KEY_CODE &&
    modifiers.contains(NSEventModifierFlags.NSEventModifierFlagCommand)

/**
 * Keyboard state for one window. Regular keyDown/keyUp events carry an explicit direction. A keyDown
 * stores its logical value and the matching keyUp or focus-loss release reuses it. A flagsChanged event
 * does not carry a direction, and its shared Shift/Control/Option/Command flags cannot distinguish left
 * from right release, so the caller samples the physical keycode with `CGEventSourceKeyState`.
 */
internal class AppKitInputState(
    private val logicalKey: AppKitLogicalKey = { _, _ -> null },
) {
    private val pressed: MutableMap<Short, Key?> = mutableMapOf()

    fun key(
        keyCode: Short,
        down: Boolean,
        nativeRepeat: Boolean,
        modifiers: Modifiers,
    ): WindowEvent.Key {
        if (down) {
            val repeat = pressed.containsKey(keyCode) || nativeRepeat
            val logical = logicalKey(keyCode, modifiers)
            pressed[keyCode] = logical
            return keyEvent(keyCode, logical, ButtonState.PRESSED, repeat, modifiers)
        }
        val logical = pressed.remove(keyCode)
        return keyEvent(keyCode, logical, ButtonState.RELEASED, false, modifiers)
    }

    /**
     * Applies a physical modifier transition. Duplicate samples are ignored; after [releaseAll], a
     * physical release is therefore not misreported as a new press.
     *
     * Returns `null` for Fn, which the portable contract deliberately never delivers. Modifier keys
     * never consult the layout because [NamedKey] has no modifier entries.
     */
    fun flagsChanged(keyCode: Short, down: Boolean, modifiers: Modifiers): WindowEvent.Key? {
        if (keyCode == FN_KEY_CODE) return null
        if (down == pressed.containsKey(keyCode)) return null
        if (down) pressed[keyCode] = null else pressed.remove(keyCode)
        return keyEvent(
            keyCode,
            null,
            if (down) ButtonState.PRESSED else ButtonState.RELEASED,
            false,
            modifiers,
        )
    }

    /** Releases every key the consumer knows about and forgets them across a focus loss. */
    fun releaseAll(): List<WindowEvent.Key> {
        if (pressed.isEmpty()) return emptyList()
        val released = pressed.map { (keyCode, logical) ->
            keyEvent(keyCode, logical, ButtonState.RELEASED, repeat = false, modifiers = Modifiers.NONE)
        }
        pressed.clear()
        return released
    }

    fun clear() {
        pressed.clear()
    }

    private fun keyEvent(
        keyCode: Short,
        logical: Key?,
        state: ButtonState,
        repeat: Boolean,
        modifiers: Modifiers,
    ): WindowEvent.Key = WindowEvent.Key(
        physical = physicalKey(keyCode),
        logical = logical,
        state = state,
        repeat = repeat,
        modifiers = modifiers,
    )
}

private const val COMMAND_Q_KEY_CODE: Short = 0x0C
private const val FN_KEY_CODE: Short = 0x3F
