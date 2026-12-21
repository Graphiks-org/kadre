package org.graphiks.kadre

import kotlin.jvm.JvmInline

/**
 * Physical position of a key, independent of the keyboard layout.
 *
 * This is the only key identity a game should use: [A] is the key in the QWERTY `A` position
 * whatever the layout, so a WASD mapping keeps working on AZERTY and Dvorak. Every entry Linux
 * names carries its evdev `KEY_*` code: [evdevCode] returns it and [fromEvdev] walks back. The
 * handful of entries evdev does not name return `null` rather than inventing a number, because they
 * exist for the platforms that do report them. That vocabulary is what the backends already
 * speak.
 *
 * ## Naming
 *
 * Entry names describe **US positions**, the same convention as evdev `KEY_A`, macOS `kVK_ANSI_A`
 * and every other scancode vocabulary. On AZERTY, [A] designates the key that types `q`. That is not
 * an inconsistency, it is the definition: a position has no character.
 *
 * Consumer launch keys are semantic interpretations, not literal kernel identifier names:
 * [LAUNCH_MUSIC] maps `KEY_MEDIA`, [LAUNCH_APP1] maps `KEY_BOOKMARKS`, and [LAUNCH_APP2] maps
 * `KEY_FAVORITES`. The numeric evdev code is the compatibility contract; the portable enum name
 * describes what a consumer expects the key to launch.
 *
 * ## What this enum cannot express
 *
 * - **Fn** is never delivered. It is consumed by the keyboard firmware or the embedded controller,
 *   so no application can bind it. macOS additionally reports it as a modifier flag, never as a key.
 * - **AltGr** is not a key on most keyboards: it is the right Alt producing level-3 shift. It
 *   arrives as [ALT_R] with [Modifiers.alt], and only a keyboard with a dedicated key reports
 *   [ISO_LEVEL3_SHIFT].
 * - **Layout-dependent hardware** (QMK layers, remapping drivers, on-screen keyboards) changes which
 *   scancode a physical button emits. The library sees the emitted code, never the button.
 * - **Anything not named here** arrives as [PhysicalKey.Native] with the platform code. Keys added
 *   to this enum are a minor version change; consumers should always write `else ->` when switching
 *   exhaustively over it, so that growth does not break them.
 */
public enum class Scancode {
    // Letters.
    A, B, C, D, E, F, G, H, I, J, K, L, M,
    N, O, P, Q, R, S, T, U, V, W, X, Y, Z,

    // Top-row digits.
    DIGIT_0, DIGIT_1, DIGIT_2, DIGIT_3, DIGIT_4,
    DIGIT_5, DIGIT_6, DIGIT_7, DIGIT_8, DIGIT_9,

    // Function row.
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12,

    // Editing and control.
    ESCAPE, TAB, CAPS_LOCK, SPACE, ENTER, BACKSPACE, DELETE, INSERT,
    HOME, END, PAGE_UP, PAGE_DOWN,

    // Arrows.
    ARROW_UP, ARROW_DOWN, ARROW_LEFT, ARROW_RIGHT,

    // Modifiers.
    SHIFT_LEFT, SHIFT_RIGHT, CONTROL_LEFT, CONTROL_RIGHT,
    ALT_LEFT, ALT_RIGHT, META_LEFT, META_RIGHT,

    // Punctuation, US positions.
    BACKQUOTE, MINUS, EQUAL,
    BRACKET_LEFT, BRACKET_RIGHT, BACKSLASH,
    SEMICOLON, QUOTE, COMMA, PERIOD, SLASH,

    // Numpad.
    NUMPAD_0, NUMPAD_1, NUMPAD_2, NUMPAD_3, NUMPAD_4,
    NUMPAD_5, NUMPAD_6, NUMPAD_7, NUMPAD_8, NUMPAD_9,
    NUMPAD_ADD, NUMPAD_SUBTRACT, NUMPAD_MULTIPLY, NUMPAD_DIVIDE, NUMPAD_DECIMAL, NUMPAD_ENTER,

    // Locks and system.
    NUM_LOCK, SCROLL_LOCK, PRINT_SCREEN, PAUSE, CONTEXT_MENU,

    // Physical keys that only exist on some layouts. See the "What this enum cannot express" note.
    /** ISO 102nd key, between left Shift and `Z`: `<>` on AZERTY/QWERTZ, extra `\` on UK. */
    INTL_BACKSLASH,

    /** Dedicated AltGr key, on keyboards that have one instead of using the right Alt. */
    ISO_LEVEL3_SHIFT,

    /** Brazilian ABNT keyboards. */
    ABNT_C1, ABNT_C2,

    /** Japanese keyboards. */
    INTL_RO, INTL_YEN, KATAKANA_HIRAGANA, HENKAN, MUHENKAN, CONVERT, NON_CONVERT,

    /** Korean and vendor IME keys. Windows virtual keys with no evdev equivalent. */
    LANG1, LANG2, LANG3, LANG4, LANG5,

    // Multimedia, where the platform reports it.
    MEDIA_PLAY_PAUSE, MEDIA_NEXT, MEDIA_PREVIOUS, MEDIA_STOP,
    VOLUME_UP, VOLUME_DOWN, VOLUME_MUTE,

    // Consumer and system keys. Frequently absent from the key stream: several platforms deliver
    // these through a separate event path, or swallow them entirely.
    POWER, SLEEP, WAKE, EJECT,
    BRIGHTNESS_UP, BRIGHTNESS_DOWN,
    KEYBOARD_BACKLIGHT_UP, KEYBOARD_BACKLIGHT_DOWN,
    BROWSER_BACK, BROWSER_FORWARD, BROWSER_REFRESH, BROWSER_STOP, BROWSER_HOME,
    LAUNCH_MAIL, LAUNCH_CALCULATOR, LAUNCH_MUSIC, LAUNCH_APP1, LAUNCH_APP2;

    /**
     * The Linux evdev `KEY_*` code for this key, or `null` when evdev does not name it.
     *
     * The `when` is exhaustive over this enum, so the compiler refuses a new entry that arrives
     * without a decision here. That is what keeps the vocabulary and its reverse lookup from
     * drifting apart.
     */
    public fun evdevCode(): Int? = when (this) {
            A -> 30
            B -> 48
            C -> 46
            D -> 32
            E -> 18
            F -> 33
            G -> 34
            H -> 35
            I -> 23
            J -> 36
            K -> 37
            L -> 38
            M -> 50
            N -> 49
            O -> 24
            P -> 25
            Q -> 16
            R -> 19
            S -> 31
            T -> 20
            U -> 22
            V -> 47
            W -> 17
            X -> 45
            Y -> 21
            Z -> 44
            DIGIT_0 -> 11
            DIGIT_1 -> 2
            DIGIT_2 -> 3
            DIGIT_3 -> 4
            DIGIT_4 -> 5
            DIGIT_5 -> 6
            DIGIT_6 -> 7
            DIGIT_7 -> 8
            DIGIT_8 -> 9
            DIGIT_9 -> 10
            F1 -> 59
            F2 -> 60
            F3 -> 61
            F4 -> 62
            F5 -> 63
            F6 -> 64
            F7 -> 65
            F8 -> 66
            F9 -> 67
            F10 -> 68
            F11 -> 87
            F12 -> 88
            ESCAPE -> 1
            TAB -> 15
            CAPS_LOCK -> 58
            SPACE -> 57
            ENTER -> 28
            BACKSPACE -> 14
            DELETE -> 111
            INSERT -> 110
            HOME -> 102
            END -> 107
            PAGE_UP -> 104
            PAGE_DOWN -> 109
            ARROW_UP -> 103
            ARROW_DOWN -> 108
            ARROW_LEFT -> 105
            ARROW_RIGHT -> 106
            SHIFT_LEFT -> 42
            SHIFT_RIGHT -> 54
            CONTROL_LEFT -> 29
            CONTROL_RIGHT -> 97
            ALT_LEFT -> 56
            ALT_RIGHT -> 100
            META_LEFT -> 125
            META_RIGHT -> 126
            BACKQUOTE -> 41
            MINUS -> 12
            EQUAL -> 13
            BRACKET_LEFT -> 26
            BRACKET_RIGHT -> 27
            BACKSLASH -> 43
            SEMICOLON -> 39
            QUOTE -> 40
            COMMA -> 51
            PERIOD -> 52
            SLASH -> 53
            NUMPAD_0 -> 82
            NUMPAD_1 -> 79
            NUMPAD_2 -> 80
            NUMPAD_3 -> 81
            NUMPAD_4 -> 75
            NUMPAD_5 -> 76
            NUMPAD_6 -> 77
            NUMPAD_7 -> 71
            NUMPAD_8 -> 72
            NUMPAD_9 -> 73
            NUMPAD_ADD -> 78
            NUMPAD_SUBTRACT -> 74
            NUMPAD_MULTIPLY -> 55
            NUMPAD_DIVIDE -> 98
            NUMPAD_DECIMAL -> 83
            NUMPAD_ENTER -> 96
            NUM_LOCK -> 69
            SCROLL_LOCK -> 70
            PRINT_SCREEN -> 99
            PAUSE -> 119
            CONTEXT_MENU -> 127
            INTL_BACKSLASH -> 86
            ISO_LEVEL3_SHIFT -> null
            ABNT_C1 -> null
            ABNT_C2 -> null
            INTL_RO -> 89
            INTL_YEN -> 124
            KATAKANA_HIRAGANA -> 93
            HENKAN -> 92
            MUHENKAN -> 94
            CONVERT -> null
            NON_CONVERT -> null
            LANG1 -> null
            LANG2 -> null
            LANG3 -> null
            LANG4 -> null
            LANG5 -> null
            MEDIA_PLAY_PAUSE -> 164
            MEDIA_NEXT -> 163
            MEDIA_PREVIOUS -> 165
            MEDIA_STOP -> 166
            VOLUME_UP -> 115
            VOLUME_DOWN -> 114
            VOLUME_MUTE -> 113
            POWER -> 116
            SLEEP -> 142
            WAKE -> 143
            EJECT -> 161
            BRIGHTNESS_UP -> 225
            BRIGHTNESS_DOWN -> 224
            KEYBOARD_BACKLIGHT_UP -> 230
            KEYBOARD_BACKLIGHT_DOWN -> 229
            BROWSER_BACK -> 158
            BROWSER_FORWARD -> 159
            BROWSER_REFRESH -> 173
            BROWSER_STOP -> 128
            BROWSER_HOME -> 172
            LAUNCH_MAIL -> 155
            LAUNCH_CALCULATOR -> 140
            LAUNCH_MUSIC -> 226
            LAUNCH_APP1 -> 156
            LAUNCH_APP2 -> 364
    }

    public companion object {
        /** The entry whose evdev code is [code], or `null` when evdev does not name that key. */
        public fun fromEvdev(code: Int): Scancode? = BY_EVDEV[code]

        private val BY_EVDEV: Map<Int, Scancode> by lazy {
            entries.mapNotNull { entry -> entry.evdevCode()?.let { code -> code to entry } }.toMap()
        }
    }
}

/** A physical key, or the platform code for a key this library does not name. */
public sealed interface PhysicalKey {
    public data class Named(public val code: Scancode) : PhysicalKey

    /** Platform-specific code, for keys outside [Scancode]. Never portable. */
    public data class Native(public val code: Long) : PhysicalKey

    /** The backend could not identify the key at all. */
    public data object Unidentified : PhysicalKey

    public companion object {
        /**
         * Translates a Linux evdev `KEY_*` code.
         *
         * A code outside the vocabulary becomes [Native] rather than [Unidentified]: the platform
         * did identify the key, this library simply does not name it, and [Native] keeps the number
         * a consumer may still act on.
         */
        public fun fromEvdev(code: Int): PhysicalKey {
            val named = Scancode.fromEvdev(code)
            return if (named != null) Named(named) else Native(code.toLong())
        }
    }
}

/**
 * Logical key names, for shortcuts and for the rare case where the layout matters.
 *
 * Text production is not modelled here: use [WindowEvent.Text], which the platform composes
 * correctly with dead keys, IME and compose sequences.
 */
public enum class NamedKey {
    ENTER, TAB, ESCAPE, SPACE, BACKSPACE, DELETE, INSERT,
    HOME, END, PAGE_UP, PAGE_DOWN,
    ARROW_UP, ARROW_DOWN, ARROW_LEFT, ARROW_RIGHT,
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12,
}

/** A logical key. Layout-dependent by construction. */
public sealed interface Key {
    /** A printable character, as the current layout produces it. */
    public data class Character(public val value: Char) : Key

    public data class Named(public val name: NamedKey) : Key

    /** A dead key, awaiting a following character. */
    public data class Dead(public val accent: Char?) : Key

    public data object Unidentified : Key
}

/** What a button or a key did. */
public enum class ButtonState {
    PRESSED,
    RELEASED,
}

/** Mouse button identity, independent of the physical button count. */
public enum class MouseButton {
    LEFT, RIGHT, MIDDLE, BACK, FORWARD, OTHER,
}

/** Scroll amount. [Lines] for classic wheels, [Pixels] for trackpads and precision scrolling. */
public sealed interface ScrollDelta {
    public data class Lines(public val x: Double, public val y: Double) : ScrollDelta

    public data class Pixels(public val x: Double, public val y: Double) : ScrollDelta
}

/** Set of modifier keys currently held. */
@JvmInline
public value class Modifiers(public val bits: Int) {
    public val shift: Boolean get() = (bits and SHIFT) != 0
    public val control: Boolean get() = (bits and CONTROL) != 0
    public val alt: Boolean get() = (bits and ALT) != 0
    public val meta: Boolean get() = (bits and META) != 0
    public val capsLock: Boolean get() = (bits and CAPS_LOCK) != 0
    public val numLock: Boolean get() = (bits and NUM_LOCK) != 0

    public companion object {
        public const val SHIFT: Int = 1
        public const val CONTROL: Int = 2
        public const val ALT: Int = 4
        public const val META: Int = 8
        public const val CAPS_LOCK: Int = 16
        public const val NUM_LOCK: Int = 32

        public val NONE: Modifiers = Modifiers(0)
    }
}
