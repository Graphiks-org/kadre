package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32KeyPacket
import org.graphiks.kffi.win32.managed.Win32KeyTranslation
import org.graphiks.kffi.win32.managed.Win32KeyboardSnapshot

class Win32KeyboardMappingTest {
    @Test
    fun everyDeclaredMappingRoundTripsWithoutDuplicateNativeIdentities() {
        for (scancode in Scancode.entries) {
            val code = scancode.win32KeyCode() ?: continue
            val packet = if (code.scanCode != null) {
                packet(virtualKey = 0, scanCode = code.scanCode, extended = code.extended)
            } else {
                packet(virtualKey = code.virtualKey!!, scanCode = 0)
            }
            assertEquals(PhysicalKey.Named(scancode), win32PhysicalKey(packet), scancode.name)
        }
    }

    @Test
    fun lettersUsePhysicalScanCodesInsteadOfLayoutVirtualKeys() {
        assertEquals(
            PhysicalKey.Named(Scancode.A),
            win32PhysicalKey(packet(virtualKey = 0x51, scanCode = 0x1E)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.Q),
            win32PhysicalKey(packet(virtualKey = 0x41, scanCode = 0x10)),
        )
    }

    @Test
    fun extendedScanCodesDistinguishEditingKeysFromNumpadKeys() {
        assertEquals(
            PhysicalKey.Named(Scancode.INSERT),
            win32PhysicalKey(packet(0x2D, 0x52, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.NUMPAD_0),
            win32PhysicalKey(packet(0x60, 0x52)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.DELETE),
            win32PhysicalKey(packet(0x2E, 0x53, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.NUMPAD_DECIMAL),
            win32PhysicalKey(packet(0x6E, 0x53)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.ENTER),
            win32PhysicalKey(packet(0x0D, 0x1C)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.NUMPAD_ENTER),
            win32PhysicalKey(packet(0x0D, 0x1C, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.ARROW_UP),
            win32PhysicalKey(packet(0x26, 0x48, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.NUMPAD_8),
            win32PhysicalKey(packet(0x68, 0x48)),
        )
    }

    @Test
    fun modifierKeysDistinguishLeftAndRight() {
        assertEquals(
            PhysicalKey.Named(Scancode.CONTROL_LEFT),
            win32PhysicalKey(packet(0x11, 0x1D)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.CONTROL_RIGHT),
            win32PhysicalKey(packet(0x11, 0x1D, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.ALT_LEFT),
            win32PhysicalKey(packet(0x12, 0x38)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.ALT_RIGHT),
            win32PhysicalKey(packet(0x12, 0x38, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.META_LEFT),
            win32PhysicalKey(packet(0x5B, 0x5B, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.META_RIGHT),
            win32PhysicalKey(packet(0x5C, 0x5C, extended = true)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.SHIFT_LEFT),
            win32PhysicalKey(packet(0x10, 0x2A)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.SHIFT_RIGHT),
            win32PhysicalKey(packet(0x10, 0x36)),
        )
    }

    @Test
    fun virtualOnlySystemKeysTakePrecedenceOverConflictingScanCodes() {
        assertEquals(
            PhysicalKey.Named(Scancode.PAUSE),
            win32PhysicalKey(packet(0x13, 0x45)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.NUM_LOCK),
            win32PhysicalKey(packet(0x90, 0x45)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.PRINT_SCREEN),
            win32PhysicalKey(packet(0x2C, 0)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.MEDIA_PLAY_PAUSE),
            win32PhysicalKey(packet(0xB3, 0)),
        )
        assertEquals(
            PhysicalKey.Named(Scancode.BROWSER_BACK),
            win32PhysicalKey(packet(0xA6, 0)),
        )
    }

    @Test
    fun unknownAndUncertainKeysAreNotInvented() {
        assertEquals(
            PhysicalKey.Native(0xFF),
            win32PhysicalKey(packet(0xFF, 0x7F)),
        )
        assertNull(Scancode.ABNT_C1.win32KeyCode())
        assertNull(Scancode.INTL_RO.win32KeyCode())
        assertNull(Scancode.BRIGHTNESS_UP.win32KeyCode())
    }

    @Test
    fun modifiersIncludeHeldKeysAndToggleStates() {
        val snapshot = snapshot(
            virtualKey = 0x41,
            scanCode = 0x1E,
            shift = true,
            control = true,
            alt = true,
            meta = true,
            capsLock = true,
            numLock = true,
        )
        assertEquals(
            Modifiers(
                Modifiers.SHIFT or Modifiers.CONTROL or Modifiers.ALT or
                    Modifiers.META or Modifiers.CAPS_LOCK or Modifiers.NUM_LOCK,
            ),
            win32Modifiers(snapshot),
        )
    }

    @Test
    fun repeatTracksPhysicalIdentityAndTheNativeRepeatFlag() {
        val input = Win32KeyboardInput()
        assertEquals(false, input.key(snapshot(0x41, 0x1E)).repeat)
        assertEquals(true, input.key(snapshot(0x41, 0x1E)).repeat)
        assertEquals(true, input.key(snapshot(0x41, 0x1E, repeat = true)).repeat)
        assertEquals(false, input.key(snapshot(0x41, 0x1E, pressed = false)).repeat)
        assertEquals(false, input.key(snapshot(0x41, 0x1E)).repeat)
    }

    @Test
    fun releaseAllUsesPressOrderAndNativeRepeatSurvivesTheClear() {
        val input = Win32KeyboardInput()
        input.key(snapshot(0x41, 0x1E, translation = "a"))
        input.key(snapshot(0x42, 0x30, translation = "b"))
        input.key(snapshot(0x11, 0x1D, control = true))

        assertEquals(
            listOf(
                key(Scancode.A, ButtonState.RELEASED, logical = Key.Character('a')),
                key(Scancode.B, ButtonState.RELEASED, logical = Key.Character('b')),
                key(Scancode.CONTROL_LEFT, ButtonState.RELEASED),
            ),
            input.releaseAll(),
        )
        assertTrue(input.releaseAll().isEmpty())
        assertEquals(
            true,
            input.key(snapshot(0x41, 0x1E, repeat = true)).repeat,
        )
    }

    @Test
    fun focusLossReleasesKeysBeforeFocusEventAndCoalescesDuplicates() {
        val input = Win32KeyboardInput()
        assertEquals(listOf(WindowEvent.Focused(true)), input.onFocus(true))
        input.key(snapshot(0x41, 0x1E, translation = "a"))
        input.key(snapshot(0x42, 0x30, translation = "b"))

        assertEquals(
            listOf(
                key(Scancode.A, ButtonState.RELEASED, logical = Key.Character('a')),
                key(Scancode.B, ButtonState.RELEASED, logical = Key.Character('b')),
                WindowEvent.Focused(false),
            ),
            input.onFocus(false),
        )
        assertTrue(input.onFocus(false).isEmpty())
        assertEquals(listOf(WindowEvent.Focused(true)), input.onFocus(true))
    }

    @Test
    fun layoutTranslationChangesLogicalKeyButNotPhysicalIdentity() {
        val event = Win32KeyboardInput().key(
            snapshot(0x51, 0x1E, translation = "q"),
        )

        assertEquals(PhysicalKey.Named(Scancode.A), event.physical)
        assertEquals(Key.Character('q'), event.logical)
    }

    @Test
    fun namedKeysAndDeadKeysUseThePortableLogicalVocabulary() {
        assertEquals(
            Key.Named(NamedKey.ENTER),
            Win32KeyboardInput().key(snapshot(0x0D, 0x1C, translation = "\r")).logical,
        )
        assertEquals(
            Key.Named(NamedKey.ARROW_UP),
            Win32KeyboardInput().key(snapshot(0x26, 0x48, extended = true)).logical,
        )
        assertEquals(
            Key.Dead(null),
            Win32KeyboardInput().key(snapshot(0xDD, 0x1B, deadKey = true)).logical,
        )
        assertEquals(
            Key.Dead('´'),
            Win32KeyboardInput().key(
                snapshot(0xDD, 0x1B, translation = "´", deadKey = true),
            ).logical,
        )
    }

    @Test
    fun modifierAndUnrepresentableTranslationsHaveDistinctNullAndUnidentified() {
        assertNull(Win32KeyboardInput().key(snapshot(0x10, 0x2A, translation = "x")).logical)
        assertNull(Win32KeyboardInput().key(snapshot(0x14, 0x3A)).logical)
        assertEquals(
            Key.Unidentified,
            Win32KeyboardInput().key(snapshot(0xFF, 0x7F)).logical,
        )
        assertEquals(
            Key.Unidentified,
            Win32KeyboardInput().key(snapshot(0x41, 0x1E, translation = "😀")).logical,
        )
        assertEquals(
            Key.Unidentified,
            Win32KeyboardInput().key(snapshot(0x41, 0x1E, translation = "\u0001")).logical,
        )
        assertEquals(
            Key.Unidentified,
            Win32KeyboardInput().key(snapshot(0x20, 0x39)).logical,
        )
    }

    @Test
    fun releaseReusesThePressTimeLogicalKey() {
        val input = Win32KeyboardInput()
        val press = input.key(snapshot(0x41, 0x1E, translation = "a"))
        val release = input.key(snapshot(0x41, 0x1E, pressed = false))

        assertEquals(Key.Character('a'), press.logical)
        assertEquals(Key.Character('a'), release.logical)
    }

    @Test
    fun autoRepeatStoresTheLatestLogicalValueForRelease() {
        val input = Win32KeyboardInput()
        input.key(snapshot(0x41, 0x1E, translation = "a"))
        val repeat = input.key(snapshot(0x41, 0x1E, repeat = true, translation = "A"))
        val release = input.key(snapshot(0x41, 0x1E, pressed = false))

        assertEquals(Key.Character('A'), repeat.logical)
        assertEquals(Key.Character('A'), release.logical)
        assertTrue(repeat.repeat)
    }

    @Test
    fun releaseWithoutAStoredPressHasNoLogicalKey() {
        val release = Win32KeyboardInput().key(snapshot(0x41, 0x1E, pressed = false))

        assertNull(release.logical)
    }

    private fun packet(
        virtualKey: Int,
        scanCode: Int,
        extended: Boolean = false,
        pressed: Boolean = true,
        repeat: Boolean = false,
    ): Win32KeyPacket = Win32KeyPacket(
        virtualKey = virtualKey,
        scanCode = scanCode,
        extended = extended,
        pressed = pressed,
        repeat = repeat,
        repeatCount = 1,
        altContext = false,
    )

    private fun snapshot(
        virtualKey: Int,
        scanCode: Int,
        extended: Boolean = false,
        pressed: Boolean = true,
        repeat: Boolean = false,
        shift: Boolean = false,
        control: Boolean = false,
        alt: Boolean = false,
        meta: Boolean = false,
        capsLock: Boolean = false,
        numLock: Boolean = false,
        translation: String? = null,
        deadKey: Boolean = false,
    ): Win32KeyboardSnapshot = Win32KeyboardSnapshot(
        packet = packet(virtualKey, scanCode, extended, pressed, repeat),
        layoutId = 1L,
        translation = Win32KeyTranslation(translation, deadKey),
        shift = shift,
        control = control,
        alt = alt,
        meta = meta,
        capsLock = capsLock,
        numLock = numLock,
    )

    private fun key(
        scancode: Scancode,
        state: ButtonState,
        repeat: Boolean = false,
        modifiers: Modifiers = Modifiers.NONE,
        logical: Key? = null,
    ): WindowEvent.Key = WindowEvent.Key(
        physical = PhysicalKey.Named(scancode),
        logical = logical,
        state = state,
        repeat = repeat,
        modifiers = modifiers,
    )
}
