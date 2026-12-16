package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.ScrollDelta

/**
 * The protocol-to-contract conversions are pinned here rather than observed through a compositor:
 * each wrong mapping they could hide is a silent one, from a wheel delivering two notches per click
 * to a held key reporting itself as a repeat.
 *
 * The spot values are chosen to defeat the plausible shortcut. The first three evdev button codes
 * happen to line up with the declaration order of [MouseButton], so a test using only `BTN_LEFT`,
 * `BTN_RIGHT` and `BTN_MIDDLE` would pass an ordinal-based mapping; `BTN_BACK` and `BTN_FORWARD`
 * are not in that order and do not.
 */
class WaylandInputMappingTest {

    @Test
    fun modifiersDecodeTheXkbRealModifierMasks() {
        assertEquals(Modifiers.SHIFT, waylandModifiers(1, 0).bits)
        assertEquals(Modifiers.CONTROL, waylandModifiers(4, 0).bits)
        // Mod1, not bit 2: confusing the two reports Alt as Control.
        assertEquals(Modifiers.ALT, waylandModifiers(8, 0).bits)
        // Mod4, not Mod1: this is the Super/Command key.
        assertEquals(Modifiers.META, waylandModifiers(64, 0).bits)
        assertEquals(Modifiers.NONE.bits, waylandModifiers(0, 0).bits)
    }

    @Test
    fun lockedModifiersAreCombinedWithDepressedOnes() {
        // Caps Lock arrives locked, never depressed; reading only `depressed` loses it entirely.
        assertEquals(Modifiers.CAPS_LOCK, waylandModifiers(0, 2).bits)
        assertEquals(Modifiers.NUM_LOCK, waylandModifiers(0, 16).bits)
        assertEquals(
            Modifiers.SHIFT or Modifiers.ALT or Modifiers.CAPS_LOCK,
            waylandModifiers(1 or 8, 2).bits,
        )
    }

    @Test
    fun modifiedMaskIsNotReportedAsAPlainKey() {
        val shift = waylandModifiers(1, 0)
        assertTrue(shift.shift)
        assertFalse(shift.control)
        assertFalse(shift.alt)
        assertFalse(shift.meta)
    }

    @Test
    fun buttonsFollowTheEvdevCodesNotTheirDeclarationOrder() {
        assertEquals(MouseButton.LEFT, mouseButton(0x110))
        assertEquals(MouseButton.RIGHT, mouseButton(0x111))
        assertEquals(MouseButton.MIDDLE, mouseButton(0x112))
        assertEquals(MouseButton.BACK, mouseButton(0x113))
        assertEquals(MouseButton.FORWARD, mouseButton(0x114))
        assertEquals(MouseButton.FORWARD, mouseButton(0x115))
        assertEquals(MouseButton.BACK, mouseButton(0x116))
        assertEquals(MouseButton.OTHER, mouseButton(0x0))
        assertEquals(MouseButton.OTHER, mouseButton(0x150))
    }

    @Test
    fun aWheelFrameIsReportedInLinesAndNotTwice() {
        val scroll = ScrollAccumulator()
        // A wheel notch arrives as an axis delta and a value120 in the same frame.
        scroll.axis(0, 3.0)
        scroll.value120(0, 120)
        assertEquals(ScrollDelta.Lines(0.0, 1.0), scroll.take())
    }

    @Test
    fun aTrackpadFrameIsReportedInPixels() {
        val scroll = ScrollAccumulator()
        scroll.axis(0, 12.5)
        scroll.axis(0, 7.5)
        assertEquals(ScrollDelta.Pixels(0.0, 20.0), scroll.take())
    }

    @Test
    fun horizontalScrollingKeepsItsOwnAxisAndSign() {
        val scroll = ScrollAccumulator()
        scroll.axis(1, -5.0)
        assertEquals(ScrollDelta.Pixels(-5.0, 0.0), scroll.take())

        scroll.value120(1, -240)
        assertEquals(ScrollDelta.Lines(-2.0, 0.0), scroll.take())
    }

    @Test
    fun takingAScrollResetsIt() {
        val scroll = ScrollAccumulator()
        scroll.value120(0, 120)
        assertEquals(ScrollDelta.Lines(0.0, 1.0), scroll.take())
        assertNull(scroll.take())

        scroll.axis(0, 1.0)
        scroll.clear()
        assertNull(scroll.take())
    }

    @Test
    fun anEmptyFrameProducesNoScrollEvent() {
        assertNull(ScrollAccumulator().take())
    }

    @Test
    fun aSecondPressWithoutReleaseIsARepeat() {
        val keys = PressedKeys()
        assertFalse(keys.down(30), "the first press is typed, not repeated")
        assertTrue(keys.down(30), "a press while the key is down is the compositor repeating it")
        keys.up(30)
        assertFalse(keys.down(30), "after a release the key is typed again")
    }

    @Test
    fun aKeyHeldAcrossAFocusChangeIsNotAFreshPress() {
        val keys = PressedKeys()
        keys.seed(intArrayOf(30))
        assertTrue(keys.down(30), "the compositor reported the key as held on entry")
    }

    @Test
    fun seedingReplacesWhatWasHeldBefore() {
        val keys = PressedKeys()
        keys.seed(intArrayOf(30))
        keys.seed(intArrayOf(31))
        assertFalse(keys.down(30), "a key released while the window was unfocused is typed again")
        assertTrue(keys.down(31), "the key the compositor still lists as held stays a repeat")
        keys.clear()
        assertFalse(keys.down(31), "clearing forgets the held keys entirely")
    }

    @Test
    fun releasingAKeyNeverPressedIsHarmless() {
        val keys = PressedKeys()
        keys.up(42)
        assertFalse(keys.down(42))
    }
}
