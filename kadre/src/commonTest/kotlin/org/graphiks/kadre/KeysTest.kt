package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class KeysTest {
    @Test
    fun layoutSpecificPositionsAreCovered() {
        // ISO 102nd key, dedicated AltGr, Brazilian, Japanese, Korean IME keys.
        val required = listOf(
            Scancode.INTL_BACKSLASH,
            Scancode.ISO_LEVEL3_SHIFT,
            Scancode.ABNT_C1,
            Scancode.ABNT_C2,
            Scancode.INTL_RO,
            Scancode.INTL_YEN,
            Scancode.HENKAN,
            Scancode.MUHENKAN,
            Scancode.LANG1,
        )

        for (code in required) {
            assertTrue(Scancode.entries.contains(code), "$code must stay in the vocabulary")
        }
    }

    @Test
    fun vocabularyIsNotShrunkByAccident() {
        // A tripwire, not a behavioural assertion: entries may be added (minor change), never removed.
        assertTrue(Scancode.entries.size >= 140, "Scancode shrank to ${Scancode.entries.size} entries")
    }

    @Test
    fun modifierBitsAreIndependent() {
        val both = Modifiers(Modifiers.SHIFT or Modifiers.CONTROL)

        assertTrue(both.shift)
        assertTrue(both.control)
        assertFalse(both.alt)
        assertFalse(both.meta)
        assertFalse(Modifiers.NONE.shift)
    }

    @Test
    fun windowEventKeyAcceptsLogicalKey() {
        val logical = Key.Character('a')
        val event = WindowEvent.Key(
            physical = PhysicalKey.Unidentified,
            logical = logical,
            state = ButtonState.PRESSED,
            repeat = false,
            modifiers = Modifiers.NONE,
        )

        assertSame(logical, event.logical)
    }
}
