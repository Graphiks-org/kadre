package org.graphiks.kadre.evdev

import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode

/**
 * Linux evdev `KEY_*` numbering for [Scancode], kept out of `:kadre` on purpose.
 *
 * The portable enum names positions; the numbers are a Linux platform concern, so they live in
 * this module instead of the common ABI. Backends that receive evdev codes translate through
 * here — `wl_keyboard` delivers them raw, the `+8` X11 offset only exists on the way to
 * xkbcommon — and a consumer reading `/dev/input` directly can too.
 *
 * The `when` below is exhaustive over [Scancode], across modules: adding an entry to the enum
 * breaks this module's compilation until a code, or a documented `null`, is chosen. That is what
 * keeps the table from drifting from the vocabulary.
 */

/**
 * The Linux evdev `KEY_*` code for this key, or `null` when evdev does not name it.
 *
 * `null` is a statement about evdev, not about the key: [Scancode.ISO_LEVEL3_SHIFT] and
 * [Scancode.LANG1] to [Scancode.LANG5] belong to vocabularies evdev does not define, and a
 * fabricated number would remap a real key. Values are read from the kernel header
 * `input-event-codes.h`.
 */
public fun Scancode.evdevCode(): Int? = when (this) {
    Scancode.A -> 30
    Scancode.B -> 48
    Scancode.C -> 46
    Scancode.D -> 32
    Scancode.E -> 18
    Scancode.F -> 33
    Scancode.G -> 34
    Scancode.H -> 35
    Scancode.I -> 23
    Scancode.J -> 36
    Scancode.K -> 37
    Scancode.L -> 38
    Scancode.M -> 50
    Scancode.N -> 49
    Scancode.O -> 24
    Scancode.P -> 25
    Scancode.Q -> 16
    Scancode.R -> 19
    Scancode.S -> 31
    Scancode.T -> 20
    Scancode.U -> 22
    Scancode.V -> 47
    Scancode.W -> 17
    Scancode.X -> 45
    Scancode.Y -> 21
    Scancode.Z -> 44
    Scancode.DIGIT_0 -> 11
    Scancode.DIGIT_1 -> 2
    Scancode.DIGIT_2 -> 3
    Scancode.DIGIT_3 -> 4
    Scancode.DIGIT_4 -> 5
    Scancode.DIGIT_5 -> 6
    Scancode.DIGIT_6 -> 7
    Scancode.DIGIT_7 -> 8
    Scancode.DIGIT_8 -> 9
    Scancode.DIGIT_9 -> 10
    Scancode.F1 -> 59
    Scancode.F2 -> 60
    Scancode.F3 -> 61
    Scancode.F4 -> 62
    Scancode.F5 -> 63
    Scancode.F6 -> 64
    Scancode.F7 -> 65
    Scancode.F8 -> 66
    Scancode.F9 -> 67
    Scancode.F10 -> 68
    Scancode.F11 -> 87
    Scancode.F12 -> 88
    Scancode.ESCAPE -> 1
    Scancode.TAB -> 15
    Scancode.CAPS_LOCK -> 58
    Scancode.SPACE -> 57
    Scancode.ENTER -> 28
    Scancode.BACKSPACE -> 14
    Scancode.DELETE -> 111
    Scancode.INSERT -> 110
    Scancode.HOME -> 102
    Scancode.END -> 107
    Scancode.PAGE_UP -> 104
    Scancode.PAGE_DOWN -> 109
    Scancode.ARROW_UP -> 103
    Scancode.ARROW_DOWN -> 108
    Scancode.ARROW_LEFT -> 105
    Scancode.ARROW_RIGHT -> 106
    Scancode.SHIFT_LEFT -> 42
    Scancode.SHIFT_RIGHT -> 54
    Scancode.CONTROL_LEFT -> 29
    Scancode.CONTROL_RIGHT -> 97
    Scancode.ALT_LEFT -> 56
    Scancode.ALT_RIGHT -> 100
    Scancode.META_LEFT -> 125
    Scancode.META_RIGHT -> 126
    Scancode.BACKQUOTE -> 41
    Scancode.MINUS -> 12
    Scancode.EQUAL -> 13
    Scancode.BRACKET_LEFT -> 26
    Scancode.BRACKET_RIGHT -> 27
    Scancode.BACKSLASH -> 43
    Scancode.SEMICOLON -> 39
    Scancode.QUOTE -> 40
    Scancode.COMMA -> 51
    Scancode.PERIOD -> 52
    Scancode.SLASH -> 53
    Scancode.NUMPAD_0 -> 82
    Scancode.NUMPAD_1 -> 79
    Scancode.NUMPAD_2 -> 80
    Scancode.NUMPAD_3 -> 81
    Scancode.NUMPAD_4 -> 75
    Scancode.NUMPAD_5 -> 76
    Scancode.NUMPAD_6 -> 77
    Scancode.NUMPAD_7 -> 71
    Scancode.NUMPAD_8 -> 72
    Scancode.NUMPAD_9 -> 73
    Scancode.NUMPAD_ADD -> 78
    Scancode.NUMPAD_SUBTRACT -> 74
    Scancode.NUMPAD_MULTIPLY -> 55
    Scancode.NUMPAD_DIVIDE -> 98
    Scancode.NUMPAD_DECIMAL -> 83
    Scancode.NUMPAD_ENTER -> 96
    Scancode.NUM_LOCK -> 69
    Scancode.SCROLL_LOCK -> 70
    Scancode.PRINT_SCREEN -> 99
    Scancode.PAUSE -> 119
    Scancode.CONTEXT_MENU -> 127
    Scancode.INTL_BACKSLASH -> 86
    Scancode.ISO_LEVEL3_SHIFT -> null
    // evdev does not name the Brazilian ABNT keys: upstream input-event-codes.h defines no
    // KEY_ABNT_* (value 200 is KEY_PLAYCD, 199 is unassigned), so no code may be fabricated.
    Scancode.ABNT_C1 -> null
    Scancode.ABNT_C2 -> null
    Scancode.INTL_RO -> 89
    Scancode.INTL_YEN -> 124
    Scancode.KATAKANA_HIRAGANA -> 93
    Scancode.HENKAN -> 92
    Scancode.MUHENKAN -> 94
    Scancode.LANG1 -> null
    Scancode.LANG2 -> null
    Scancode.LANG3 -> null
    Scancode.LANG4 -> null
    Scancode.LANG5 -> null
    Scancode.MEDIA_PLAY_PAUSE -> 164
    Scancode.MEDIA_NEXT -> 163
    Scancode.MEDIA_PREVIOUS -> 165
    Scancode.MEDIA_STOP -> 166
    Scancode.VOLUME_UP -> 115
    Scancode.VOLUME_DOWN -> 114
    Scancode.VOLUME_MUTE -> 113
    Scancode.POWER -> 116
    Scancode.SLEEP -> 142
    Scancode.WAKE -> 143
    Scancode.EJECT -> 161
    Scancode.BRIGHTNESS_UP -> 225
    Scancode.BRIGHTNESS_DOWN -> 224
    Scancode.KEYBOARD_BACKLIGHT_UP -> 230
    Scancode.KEYBOARD_BACKLIGHT_DOWN -> 229
    Scancode.BROWSER_BACK -> 158
    Scancode.BROWSER_FORWARD -> 159
    Scancode.BROWSER_REFRESH -> 173
    Scancode.BROWSER_STOP -> 128
    Scancode.BROWSER_HOME -> 172
    Scancode.LAUNCH_MAIL -> 155
    Scancode.LAUNCH_CALCULATOR -> 140
    Scancode.LAUNCH_MUSIC -> 226
    Scancode.LAUNCH_APP1 -> 156
    Scancode.LAUNCH_APP2 -> 364
}

private val BY_EVDEV: Map<Int, Scancode> by lazy {
    Scancode.entries.mapNotNull { entry -> entry.evdevCode()?.let { code -> code to entry } }.toMap()
}

/** The entry whose evdev code is [code], or `null` when evdev does not name that key. */
public fun Scancode.Companion.fromEvdev(code: Int): Scancode? = BY_EVDEV[code]

/**
 * Translates a Linux evdev `KEY_*` code.
 *
 * A code outside the vocabulary becomes [PhysicalKey.Native] rather than
 * [PhysicalKey.Unidentified]: the platform did identify the key, this library simply does not
 * name it, and [PhysicalKey.Native] keeps the number a consumer may still act on.
 */
public fun PhysicalKey.Companion.fromEvdev(code: Int): PhysicalKey {
    val named = Scancode.fromEvdev(code)
    return if (named != null) PhysicalKey.Named(named) else PhysicalKey.Native(code.toLong())
}
