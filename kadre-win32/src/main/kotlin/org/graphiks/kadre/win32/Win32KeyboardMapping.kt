package org.graphiks.kadre.win32

import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode
import org.graphiks.kffi.win32.managed.Win32KeyboardSnapshot
import org.graphiks.kffi.win32.managed.Win32KeyPacket

/** A set-1 scan code, or a virtual key for system keys without a stable scan-code identity. */
internal data class Win32KeyCode(
    val scanCode: Int? = null,
    val extended: Boolean = false,
    val virtualKey: Int? = null,
)

/**
 * The Win32 identity of a portable physical position, or `null` when Windows has no unambiguous
 * equivalent. Letters, digits and punctuation use scan codes because their virtual keys depend on
 * the active layout. System, media and browser keys use virtual keys when no stable scan code is
 * available. Uncertain ABNT, Japanese and vendor-specific identities remain explicitly unmapped.
 *
 * This direction is exhaustive over [Scancode]. Both reverse tables are derived from it and reject
 * duplicate native identities instead of silently selecting one portable key.
 */
internal fun Scancode.win32KeyCode(): Win32KeyCode? = when (this) {
    Scancode.A -> win32Scan(0x1E)
    Scancode.B -> win32Scan(0x30)
    Scancode.C -> win32Scan(0x2E)
    Scancode.D -> win32Scan(0x20)
    Scancode.E -> win32Scan(0x12)
    Scancode.F -> win32Scan(0x21)
    Scancode.G -> win32Scan(0x22)
    Scancode.H -> win32Scan(0x23)
    Scancode.I -> win32Scan(0x17)
    Scancode.J -> win32Scan(0x24)
    Scancode.K -> win32Scan(0x25)
    Scancode.L -> win32Scan(0x26)
    Scancode.M -> win32Scan(0x32)
    Scancode.N -> win32Scan(0x31)
    Scancode.O -> win32Scan(0x18)
    Scancode.P -> win32Scan(0x19)
    Scancode.Q -> win32Scan(0x10)
    Scancode.R -> win32Scan(0x13)
    Scancode.S -> win32Scan(0x1F)
    Scancode.T -> win32Scan(0x14)
    Scancode.U -> win32Scan(0x16)
    Scancode.V -> win32Scan(0x2F)
    Scancode.W -> win32Scan(0x11)
    Scancode.X -> win32Scan(0x2D)
    Scancode.Y -> win32Scan(0x15)
    Scancode.Z -> win32Scan(0x2C)

    Scancode.DIGIT_0 -> win32Scan(0x0B)
    Scancode.DIGIT_1 -> win32Scan(0x02)
    Scancode.DIGIT_2 -> win32Scan(0x03)
    Scancode.DIGIT_3 -> win32Scan(0x04)
    Scancode.DIGIT_4 -> win32Scan(0x05)
    Scancode.DIGIT_5 -> win32Scan(0x06)
    Scancode.DIGIT_6 -> win32Scan(0x07)
    Scancode.DIGIT_7 -> win32Scan(0x08)
    Scancode.DIGIT_8 -> win32Scan(0x09)
    Scancode.DIGIT_9 -> win32Scan(0x0A)

    Scancode.F1 -> win32Scan(0x3B)
    Scancode.F2 -> win32Scan(0x3C)
    Scancode.F3 -> win32Scan(0x3D)
    Scancode.F4 -> win32Scan(0x3E)
    Scancode.F5 -> win32Scan(0x3F)
    Scancode.F6 -> win32Scan(0x40)
    Scancode.F7 -> win32Scan(0x41)
    Scancode.F8 -> win32Scan(0x42)
    Scancode.F9 -> win32Scan(0x43)
    Scancode.F10 -> win32Scan(0x44)
    Scancode.F11 -> win32Scan(0x57)
    Scancode.F12 -> win32Scan(0x58)

    Scancode.ESCAPE -> win32Scan(0x01)
    Scancode.TAB -> win32Scan(0x0F)
    Scancode.CAPS_LOCK -> win32Scan(0x3A)
    Scancode.SPACE -> win32Scan(0x39)
    Scancode.ENTER -> win32Scan(0x1C)
    Scancode.BACKSPACE -> win32Scan(0x0E)
    Scancode.DELETE -> win32Scan(0x53, extended = true)
    Scancode.INSERT -> win32Scan(0x52, extended = true)
    Scancode.HOME -> win32Scan(0x47, extended = true)
    Scancode.END -> win32Scan(0x4F, extended = true)
    Scancode.PAGE_UP -> win32Scan(0x49, extended = true)
    Scancode.PAGE_DOWN -> win32Scan(0x51, extended = true)

    Scancode.ARROW_UP -> win32Scan(0x48, extended = true)
    Scancode.ARROW_DOWN -> win32Scan(0x50, extended = true)
    Scancode.ARROW_LEFT -> win32Scan(0x4B, extended = true)
    Scancode.ARROW_RIGHT -> win32Scan(0x4D, extended = true)

    Scancode.SHIFT_LEFT -> win32Scan(0x2A)
    Scancode.SHIFT_RIGHT -> win32Scan(0x36)
    Scancode.CONTROL_LEFT -> win32Scan(0x1D)
    Scancode.CONTROL_RIGHT -> win32Scan(0x1D, extended = true)
    Scancode.ALT_LEFT -> win32Scan(0x38)
    Scancode.ALT_RIGHT -> win32Scan(0x38, extended = true)
    Scancode.META_LEFT -> win32Scan(0x5B, extended = true)
    Scancode.META_RIGHT -> win32Scan(0x5C, extended = true)

    Scancode.BACKQUOTE -> win32Scan(0x29)
    Scancode.MINUS -> win32Scan(0x0C)
    Scancode.EQUAL -> win32Scan(0x0D)
    Scancode.BRACKET_LEFT -> win32Scan(0x1A)
    Scancode.BRACKET_RIGHT -> win32Scan(0x1B)
    Scancode.BACKSLASH -> win32Scan(0x2B)
    Scancode.SEMICOLON -> win32Scan(0x27)
    Scancode.QUOTE -> win32Scan(0x28)
    Scancode.COMMA -> win32Scan(0x33)
    Scancode.PERIOD -> win32Scan(0x34)
    Scancode.SLASH -> win32Scan(0x35)

    Scancode.NUMPAD_0 -> win32Scan(0x52)
    Scancode.NUMPAD_1 -> win32Scan(0x4F)
    Scancode.NUMPAD_2 -> win32Scan(0x50)
    Scancode.NUMPAD_3 -> win32Scan(0x51)
    Scancode.NUMPAD_4 -> win32Scan(0x4B)
    Scancode.NUMPAD_5 -> win32Scan(0x4C)
    Scancode.NUMPAD_6 -> win32Scan(0x4D)
    Scancode.NUMPAD_7 -> win32Scan(0x47)
    Scancode.NUMPAD_8 -> win32Scan(0x48)
    Scancode.NUMPAD_9 -> win32Scan(0x49)
    Scancode.NUMPAD_ADD -> win32Scan(0x4E)
    Scancode.NUMPAD_SUBTRACT -> win32Scan(0x4A)
    Scancode.NUMPAD_MULTIPLY -> win32Scan(0x37)
    Scancode.NUMPAD_DIVIDE -> win32Scan(0x35, extended = true)
    Scancode.NUMPAD_DECIMAL -> win32Scan(0x53)
    Scancode.NUMPAD_ENTER -> win32Scan(0x1C, extended = true)

    Scancode.NUM_LOCK -> win32Scan(0x45)
    Scancode.SCROLL_LOCK -> win32Scan(0x46)
    Scancode.PRINT_SCREEN -> win32Virtual(0x2C)
    Scancode.PAUSE -> win32Virtual(0x13)
    Scancode.CONTEXT_MENU -> win32Scan(0x5D, extended = true)

    Scancode.INTL_BACKSLASH -> win32Scan(0x56)
    Scancode.ISO_LEVEL3_SHIFT -> null
    Scancode.ABNT_C1 -> null
    Scancode.ABNT_C2 -> null
    Scancode.INTL_RO -> null
    Scancode.INTL_YEN -> null
    Scancode.KATAKANA_HIRAGANA -> null
    Scancode.HENKAN -> win32Virtual(0x1C)
    Scancode.MUHENKAN -> win32Virtual(0x1D)
    Scancode.LANG1 -> null
    Scancode.LANG2 -> null
    Scancode.LANG3 -> null
    Scancode.LANG4 -> null
    Scancode.LANG5 -> null

    Scancode.MEDIA_PLAY_PAUSE -> win32Virtual(0xB3)
    Scancode.MEDIA_NEXT -> win32Virtual(0xB0)
    Scancode.MEDIA_PREVIOUS -> win32Virtual(0xB1)
    Scancode.MEDIA_STOP -> win32Virtual(0xB2)
    Scancode.VOLUME_UP -> win32Virtual(0xAF)
    Scancode.VOLUME_DOWN -> win32Virtual(0xAE)
    Scancode.VOLUME_MUTE -> win32Virtual(0xAD)
    Scancode.POWER -> null
    Scancode.SLEEP -> win32Virtual(0x5F)
    Scancode.WAKE -> null
    Scancode.EJECT -> null
    Scancode.BRIGHTNESS_UP -> null
    Scancode.BRIGHTNESS_DOWN -> null
    Scancode.KEYBOARD_BACKLIGHT_UP -> null
    Scancode.KEYBOARD_BACKLIGHT_DOWN -> null
    Scancode.BROWSER_BACK -> win32Virtual(0xA6)
    Scancode.BROWSER_FORWARD -> win32Virtual(0xA7)
    Scancode.BROWSER_REFRESH -> win32Virtual(0xA8)
    Scancode.BROWSER_STOP -> win32Virtual(0xA9)
    Scancode.BROWSER_HOME -> win32Virtual(0xAC)
    Scancode.LAUNCH_MAIL -> win32Virtual(0xB4)
    Scancode.LAUNCH_CALCULATOR -> null
    Scancode.LAUNCH_MUSIC -> win32Virtual(0xB5)
    Scancode.LAUNCH_APP1 -> win32Virtual(0xB6)
    Scancode.LAUNCH_APP2 -> win32Virtual(0xB7)
}

private data class Win32ScanIdentity(val scanCode: Int, val extended: Boolean)

private val SCANCODES_BY_WIN32_SCAN_CODE: Map<Win32ScanIdentity, Scancode> by lazy {
    buildMap {
        for (scancode in Scancode.entries) {
            val code = scancode.win32KeyCode() ?: continue
            val scanCode = code.scanCode ?: continue
            val identity = Win32ScanIdentity(scanCode, code.extended)
            check(!containsKey(identity)) { "duplicate Win32 scan-code mapping: $identity" }
            put(identity, scancode)
        }
    }
}

private val SCANCODES_BY_WIN32_VIRTUAL_KEY: Map<Int, Scancode> by lazy {
    buildMap {
        for (scancode in Scancode.entries) {
            val code = scancode.win32KeyCode() ?: continue
            if (code.scanCode != null) continue
            val virtualKey = code.virtualKey ?: continue
            check(!containsKey(virtualKey)) { "duplicate Win32 virtual-key mapping: $virtualKey" }
            put(virtualKey, scancode)
        }
    }
}

/** Translates one packet without inventing a portable name for an unknown key. */
internal fun win32PhysicalKey(packet: Win32KeyPacket): PhysicalKey {
    // Pause can share NumLock's scan code in its special sequence, so virtual-only system keys
    // take precedence over the physical table.
    val virtual = SCANCODES_BY_WIN32_VIRTUAL_KEY[packet.virtualKey]
    if (virtual != null) return PhysicalKey.Named(virtual)
    val named = SCANCODES_BY_WIN32_SCAN_CODE[
        Win32ScanIdentity(packet.scanCode, packet.extended)
    ]
    return if (named != null) {
        PhysicalKey.Named(named)
    } else {
        PhysicalKey.Native(packet.virtualKey.toLong())
    }
}

/** Copies the reconciled modifier and toggle states observed with the packet. */
internal fun win32Modifiers(snapshot: Win32KeyboardSnapshot): Modifiers {
    var bits = 0
    if (snapshot.shift) bits = bits or Modifiers.SHIFT
    if (snapshot.control) bits = bits or Modifiers.CONTROL
    if (snapshot.alt) bits = bits or Modifiers.ALT
    if (snapshot.meta) bits = bits or Modifiers.META
    if (snapshot.capsLock) bits = bits or Modifiers.CAPS_LOCK
    if (snapshot.numLock) bits = bits or Modifiers.NUM_LOCK
    return Modifiers(bits)
}

/**
 * Converts the layout translation copied by KFFI into the portable logical-key vocabulary.
 * Modifier and toggle transitions expose `null`.
 * A pressed key whose translation cannot be represented returns [Key.Unidentified]. Dead-key
 * composition remains owned by the text input session, and this mapping retains no composition
 * state. A release is handled by [Win32KeyboardInput], which reuses its stored press value.
 */
internal fun win32LogicalKey(
    snapshot: Win32KeyboardSnapshot,
    physical: PhysicalKey,
): Key? {
    if (!snapshot.packet.pressed || isWin32ModifierKey(snapshot, physical)) return null
    val translation = snapshot.translation
    if (translation.deadKey) {
        return Key.Dead(translation.characters?.singleOrNull())
    }
    val text = translation.characters
    if (text?.length == 1) {
        val character = text[0]
        if (character.isPrintableLogicalKey()) return Key.Character(character)
    }
    if (text.isNullOrEmpty() || text.length == 1) {
        win32NamedKey(physical)?.let { return Key.Named(it) }
    }
    return Key.Unidentified
}

private fun Char.isPrintableLogicalKey(): Boolean =
    this >= ' ' && this !in '\u007F'..'\u009F' &&
        this !in '\uD800'..'\uDFFF' && this !in '\uF700'..'\uF8FF'

/** Layout-independent names only. Space deliberately stays a translated character. */
private fun win32NamedKey(physical: PhysicalKey): NamedKey? {
    val scancode = (physical as? PhysicalKey.Named)?.code ?: return null
    return when (scancode) {
        Scancode.ENTER, Scancode.NUMPAD_ENTER -> NamedKey.ENTER
        Scancode.TAB -> NamedKey.TAB
        Scancode.ESCAPE -> NamedKey.ESCAPE
        Scancode.BACKSPACE -> NamedKey.BACKSPACE
        Scancode.DELETE -> NamedKey.DELETE
        Scancode.INSERT -> NamedKey.INSERT
        Scancode.HOME -> NamedKey.HOME
        Scancode.END -> NamedKey.END
        Scancode.PAGE_UP -> NamedKey.PAGE_UP
        Scancode.PAGE_DOWN -> NamedKey.PAGE_DOWN
        Scancode.ARROW_UP -> NamedKey.ARROW_UP
        Scancode.ARROW_DOWN -> NamedKey.ARROW_DOWN
        Scancode.ARROW_LEFT -> NamedKey.ARROW_LEFT
        Scancode.ARROW_RIGHT -> NamedKey.ARROW_RIGHT
        Scancode.F1 -> NamedKey.F1
        Scancode.F2 -> NamedKey.F2
        Scancode.F3 -> NamedKey.F3
        Scancode.F4 -> NamedKey.F4
        Scancode.F5 -> NamedKey.F5
        Scancode.F6 -> NamedKey.F6
        Scancode.F7 -> NamedKey.F7
        Scancode.F8 -> NamedKey.F8
        Scancode.F9 -> NamedKey.F9
        Scancode.F10 -> NamedKey.F10
        Scancode.F11 -> NamedKey.F11
        Scancode.F12 -> NamedKey.F12
        else -> null
    }
}

private fun isWin32ModifierKey(
    snapshot: Win32KeyboardSnapshot,
    physical: PhysicalKey,
): Boolean {
    if (when (snapshot.packet.virtualKey) {
        0x10, 0x11, 0x12, 0x14, 0x5B, 0x5C, 0x90, 0x91,
        0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5,
        -> true
        else -> false
    }) {
        return true
    }
    return when ((physical as? PhysicalKey.Named)?.code) {
        Scancode.SHIFT_LEFT, Scancode.SHIFT_RIGHT,
        Scancode.CONTROL_LEFT, Scancode.CONTROL_RIGHT,
        Scancode.ALT_LEFT, Scancode.ALT_RIGHT,
        Scancode.META_LEFT, Scancode.META_RIGHT,
        Scancode.CAPS_LOCK, Scancode.NUM_LOCK, Scancode.SCROLL_LOCK,
        Scancode.ISO_LEVEL3_SHIFT,
        -> true
        else -> false
    }
}

private fun win32Scan(scanCode: Int, extended: Boolean = false): Win32KeyCode =
    Win32KeyCode(scanCode = scanCode, extended = extended)

private fun win32Virtual(virtualKey: Int): Win32KeyCode = Win32KeyCode(virtualKey = virtualKey)
