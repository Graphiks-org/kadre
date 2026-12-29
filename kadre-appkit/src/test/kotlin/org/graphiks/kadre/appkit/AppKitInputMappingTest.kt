@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType

class AppKitInputMappingTest {
    @Test
    fun macOsKeyCodesMapToPhysicalPositionsAndKeepUnknownCodesNative() {
        assertEquals(PhysicalKey.Named(Scancode.A), physicalKey(0x00))
        assertEquals(PhysicalKey.Named(Scancode.Q), physicalKey(0x0C))
        assertEquals(PhysicalKey.Named(Scancode.ARROW_UP), physicalKey(0x7E))
        assertEquals(PhysicalKey.Named(Scancode.NUMPAD_ENTER), physicalKey(0x4C))
        assertEquals(PhysicalKey.Named(Scancode.INTL_BACKSLASH), physicalKey(0x0A))
        assertEquals(PhysicalKey.Named(Scancode.INTL_YEN), physicalKey(0x5D))
        // Keypad Equals has no distinct portable Scancode: keep its native identity, do not alias
        // it to the main-keyboard EQUAL position.
        assertEquals(PhysicalKey.Native(0x51), physicalKey(0x51))
    }

    @Test
    fun modifierFlagsDecodeHeldModifiersAndCapsLockButNotNumericPadAsNumLock() {
        val flags = NSEventModifierFlags.NSEventModifierFlagShift +
            NSEventModifierFlags.NSEventModifierFlagControl +
            NSEventModifierFlags.NSEventModifierFlagOption +
            NSEventModifierFlags.NSEventModifierFlagCommand +
            NSEventModifierFlags.NSEventModifierFlagCapsLock +
            NSEventModifierFlags.NSEventModifierFlagNumericPad

        assertEquals(
            Modifiers(
                Modifiers.SHIFT or Modifiers.CONTROL or Modifiers.ALT or
                    Modifiers.META or Modifiers.CAPS_LOCK,
            ),
            appKitModifiers(flags),
        )
        assertEquals(Modifiers.NONE, appKitModifiers(NSEventModifierFlags(0L)))
    }

    @Test
    fun mouseButtonsFollowAppKitButtonNumbers() {
        assertEquals(MouseButton.LEFT, appKitMouseButton(0L))
        assertEquals(MouseButton.RIGHT, appKitMouseButton(1L))
        assertEquals(MouseButton.MIDDLE, appKitMouseButton(2L))
        assertEquals(MouseButton.BACK, appKitMouseButton(3L))
        assertEquals(MouseButton.FORWARD, appKitMouseButton(4L))
        assertEquals(MouseButton.OTHER, appKitMouseButton(99L))
    }

    @Test
    fun pointerPositionFlipsYAndAppliesBoundsOriginAndBackingScale() {
        // Hand-computed: x=(30-5)*2=50; y=(7+200-20)*2=374.
        assertEquals(
            PhysicalPosition(50, 374),
            appKitPhysicalPosition(
                x = 30.0,
                y = 20.0,
                boundsOriginX = 5.0,
                boundsOriginY = 7.0,
                boundsHeight = 200.0,
                scale = 2.0,
            ),
        )
    }

    @Test
    fun scrollDirectionIsNormalizedForLegacyAndNaturalScrolling() {
        assertEquals(
            ScrollDelta.Pixels(2.5, -3.0),
            appKitScrollDelta(x = -2.5, y = 3.0, precise = true, inverted = false),
        )
        assertEquals(
            ScrollDelta.Pixels(-2.5, 3.0),
            appKitScrollDelta(x = -2.5, y = 3.0, precise = true, inverted = true),
        )
        assertEquals(
            ScrollDelta.Lines(-1.0, 2.0),
            appKitScrollDelta(x = 1.0, y = -2.0, precise = false, inverted = false),
        )
    }

    @Test
    fun commandQRequiresKeyDownCommandAndLogicalQ() {
        val command = NSEventModifierFlags.NSEventModifierFlagCommand
        assertTrue(isCommandQ(NSEventType.NSEventTypeKeyDown, command, Key.Character('q')))
        assertTrue(isCommandQ(NSEventType.NSEventTypeKeyDown, command, Key.Character('Q')))
        assertFalse(isCommandQ(NSEventType.NSEventTypeKeyDown, command, Key.Character('a')))
        assertFalse(isCommandQ(NSEventType.NSEventTypeKeyDown, command, null))
        assertFalse(isCommandQ(NSEventType.NSEventTypeKeyDown, command, Key.Unidentified))
        assertFalse(isCommandQ(NSEventType.NSEventTypeKeyUp, command, Key.Character('q')))
        assertFalse(isCommandQ(NSEventType.NSEventTypeKeyDown, NSEventModifierFlags(0L), Key.Character('q')))
    }

    @Test
    fun pressedKeysDistinguishInitialPressRepeatAndRelease() {
        val state = AppKitInputState()

        assertEquals(key(Scancode.A, ButtonState.PRESSED, repeat = false), state.key(0x00, true, false, Modifiers.NONE))
        assertEquals(key(Scancode.A, ButtonState.PRESSED, repeat = true), state.key(0x00, true, false, Modifiers.NONE))
        assertEquals(key(Scancode.A, ButtonState.RELEASED, repeat = false), state.key(0x00, false, false, Modifiers.NONE))
        assertEquals(key(Scancode.A, ButtonState.PRESSED, repeat = false), state.key(0x00, true, false, Modifiers.NONE))
    }

    @Test
    fun nativeRepeatIsStillARepeatAfterFocusLossClearedThePressedSet() {
        val state = AppKitInputState()
        state.key(0x00, true, false, Modifiers.NONE)
        state.clear()

        assertEquals(
            key(Scancode.A, ButtonState.PRESSED, repeat = true),
            state.key(0x00, true, true, Modifiers.NONE),
        )
    }

    @Test
    fun flagsChangedUsesEachPhysicalKeyTransitionWhileTheSharedFlagStaysSet() {
        val state = AppKitInputState()
        val shift = appKitModifiers(NSEventModifierFlags.NSEventModifierFlagShift)

        assertEquals(
            key(Scancode.SHIFT_LEFT, ButtonState.PRESSED, modifiers = shift),
            state.flagsChanged(0x38, down = true, modifiers = shift),
        )
        assertEquals(
            key(Scancode.SHIFT_RIGHT, ButtonState.PRESSED, modifiers = shift),
            state.flagsChanged(0x3C, down = true, modifiers = shift),
        )
        // The shared Shift flag is still set because right Shift is held. It cannot describe the
        // left key's transition; the sampled physical keycode can.
        assertEquals(
            key(Scancode.SHIFT_LEFT, ButtonState.RELEASED, modifiers = shift),
            state.flagsChanged(0x38, down = false, modifiers = shift),
        )
        assertEquals(
            key(Scancode.SHIFT_RIGHT, ButtonState.RELEASED, modifiers = Modifiers.NONE),
            state.flagsChanged(0x3C, down = false, modifiers = Modifiers.NONE),
        )
    }

    @Test
    fun capsLockUsesThePhysicalTransitionRatherThanThePersistentLockFlag() {
        val state = AppKitInputState()
        val locked = appKitModifiers(NSEventModifierFlags.NSEventModifierFlagCapsLock)

        assertEquals(
            key(Scancode.CAPS_LOCK, ButtonState.PRESSED, modifiers = locked),
            state.flagsChanged(0x39, down = true, modifiers = locked),
        )
        assertEquals(
            key(Scancode.CAPS_LOCK, ButtonState.RELEASED, modifiers = locked),
            state.flagsChanged(0x39, down = false, modifiers = locked),
        )
    }

    @Test
    fun modifierReleasedAfterFocusLossNeverBecomesAnInvertedPress() {
        val state = AppKitInputState()
        val shift = appKitModifiers(NSEventModifierFlags.NSEventModifierFlagShift)
        state.flagsChanged(0x38, down = true, modifiers = shift)

        assertEquals(
            listOf(key(Scancode.SHIFT_LEFT, ButtonState.RELEASED)),
            state.releaseAll(),
        )
        assertNull(state.flagsChanged(0x38, down = false, modifiers = Modifiers.NONE))
        assertEquals(
            key(Scancode.SHIFT_LEFT, ButtonState.PRESSED, modifiers = shift),
            state.flagsChanged(0x38, down = true, modifiers = shift),
        )
        assertEquals(
            key(Scancode.SHIFT_LEFT, ButtonState.RELEASED),
            state.flagsChanged(0x38, down = false, modifiers = Modifiers.NONE),
        )
    }

    @Test
    fun fnFlagsChangedIsNotDelivered() {
        val state = AppKitInputState()

        assertNull(state.flagsChanged(0x3F, down = true, modifiers = Modifiers.NONE))
    }

    @Test
    fun releaseReusesThePressTimeLogicalKey() {
        var current: Key? = Key.Character('a')
        val state = AppKitInputState { _, _ -> current }
        val press = state.key(0x00, true, false, Modifiers.NONE)
        current = Key.Character('q')

        val release = state.key(0x00, false, false, Modifiers.NONE)

        assertEquals(Key.Character('a'), press.logical)
        assertEquals(Key.Character('a'), release.logical)
    }

    @Test
    fun releaseAllKeepsTheStoredLogicalKey() {
        val state = AppKitInputState { _, _ -> Key.Character('a') }
        state.key(0x00, true, false, Modifiers.NONE)

        val released = state.releaseAll()

        assertEquals(1, released.size)
        assertEquals(Key.Character('a'), released.single().logical)
        assertEquals(Modifiers.NONE, released.single().modifiers)
    }

    @Test
    fun flagsChangedNeverConsultsTheLogicalMapper() {
        var calls = 0
        val state = AppKitInputState { _, _ ->
            calls++
            Key.Character('a')
        }
        val shift = appKitModifiers(NSEventModifierFlags.NSEventModifierFlagShift)

        state.flagsChanged(0x38, down = true, modifiers = shift)
        state.flagsChanged(0x38, down = false, modifiers = Modifiers.NONE)
        assertNull(state.flagsChanged(0x3F, down = true, modifiers = Modifiers.NONE))

        assertEquals(0, calls)
    }

    @Test
    fun logicalMappingDoesNotChangeRepeatTracking() {
        val state = AppKitInputState { _, _ -> Key.Character('a') }

        val first = state.key(0x00, true, false, Modifiers.NONE)
        val repeat = state.key(0x00, true, false, Modifiers.NONE)
        val release = state.key(0x00, false, false, Modifiers.NONE)

        assertFalse(first.repeat)
        assertTrue(repeat.repeat)
        assertFalse(release.repeat)
        assertEquals(Key.Character('a'), first.logical)
        assertEquals(Key.Character('a'), repeat.logical)
        assertEquals(Key.Character('a'), release.logical)
    }

    @Test
    fun autoRepeatUsesCurrentModifiersAndReleaseKeepsTheLatestPressValue() {
        val state = AppKitInputState { _, modifiers ->
            Key.Character(if (modifiers.shift) 'A' else 'a')
        }
        val shift = Modifiers(Modifiers.SHIFT)

        val first = state.key(0x00, true, false, Modifiers.NONE)
        val repeat = state.key(0x00, true, false, shift)
        val release = state.key(0x00, false, false, Modifiers.NONE)

        assertEquals(Key.Character('a'), first.logical)
        assertEquals(Key.Character('A'), repeat.logical)
        assertEquals(Key.Character('A'), release.logical)
        assertTrue(repeat.repeat)
    }

    private fun key(
        scancode: Scancode,
        state: ButtonState,
        repeat: Boolean = false,
        modifiers: Modifiers = Modifiers.NONE,
    ): WindowEvent.Key = WindowEvent.Key(
        physical = PhysicalKey.Named(scancode),
        logical = null,
        state = state,
        repeat = repeat,
        modifiers = modifiers,
    )
}
