package org.graphiks.kadre.appkit

import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode

internal typealias AppKitLogicalKey = (Short, Modifiers) -> Key?

/** Converts portable modifier bits to Carbon's `((EventRecord.modifiers) >> 8) & 0xFF` format. */
internal fun Modifiers.appKitCarbonModifierBits(): UInt {
    var bits = 0u
    if (meta) bits = bits or 0x01u
    if (shift) bits = bits or 0x02u
    if (capsLock) bits = bits or 0x04u
    if (alt) bits = bits or 0x08u
    if (control) bits = bits or 0x10u
    return bits
}

/**
 * Converts one successful or failed layout translation to the portable logical-key vocabulary.
 * Dead-key arming is handled by [AppKitLogicalKeyMapper], which also probes the standalone accent.
 */
internal fun appKitLogicalKey(
    keyCode: Short,
    result: AppKitLogicalTranslationResult,
): Key {
    if (result.status != 0) return Key.Unidentified
    val text = result.text
    if (text?.length == 1) {
        val character = text[0]
        if (character.isPrintableLogicalKey()) return Key.Character(character)
    }
    if (text.isNullOrEmpty() || text.length == 1) {
        namedKey(keyCode)?.let { return Key.Named(it) }
    }
    return Key.Unidentified
}

private fun Char.isPrintableLogicalKey(): Boolean =
    this >= ' ' && this !in '\u007F'..'\u009F' &&
        this !in '\uD800'..'\uDFFF' && this !in '\uF700'..'\uF8FF'

/** Layout-independent names only. Space deliberately stays a translated character. */
private fun namedKey(keyCode: Short): NamedKey? {
    val scancode = (physicalKey(keyCode) as? PhysicalKey.Named)?.code ?: return null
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
