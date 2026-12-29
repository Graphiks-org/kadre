package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode

class AppKitLogicalKeyMappingTest {
    @Test
    fun onePhysicalPositionKeepsItsIdentityWhenTheLayoutChangesTheCharacter() {
        assertEquals(PhysicalKey.Named(Scancode.A), physicalKey(0x00))

        assertEquals(Key.Character('a'), appKitLogicalKey(0x00, translation("a")))
        assertEquals(Key.Character('q'), appKitLogicalKey(0x00, translation("q")))
        assertEquals(PhysicalKey.Named(Scancode.A), physicalKey(0x00))
    }

    @Test
    fun portableModifiersMapToCarbonBitsAndNumLockHasNoCarbonBit() {
        val modifiers = Modifiers(
            Modifiers.SHIFT or Modifiers.CONTROL or Modifiers.ALT or
                Modifiers.META or Modifiers.CAPS_LOCK,
        )

        assertEquals(0x1Fu, modifiers.appKitCarbonModifierBits())
        assertEquals(0x1Fu, Modifiers(modifiers.bits or Modifiers.NUM_LOCK).appKitCarbonModifierBits())
        assertEquals(0u, Modifiers.NONE.appKitCarbonModifierBits())
    }

    @Test
    fun spaceIsACharacterSoOptionSpaceCanProduceANonBreakingSpace() {
        assertEquals(Key.Character(' '), appKitLogicalKey(0x31, translation(" ")))
        assertEquals(Key.Character('\u00A0'), appKitLogicalKey(0x31, translation("\u00A0")))
    }

    @Test
    fun nonPrintingTranslationUsesThePhysicalNamedKey() {
        assertEquals(Key.Named(NamedKey.ARROW_UP), appKitLogicalKey(0x7E, translation("\uF700")))
        assertEquals(Key.Named(NamedKey.ENTER), appKitLogicalKey(0x24, translation("\r")))
        assertEquals(Key.Named(NamedKey.ENTER), appKitLogicalKey(0x4C, translation("")))
        assertEquals(Key.Named(NamedKey.F1), appKitLogicalKey(0x7A, translation("\uF704")))
    }

    @Test
    fun failedOrUnrepresentableTranslationIsUnidentified() {
        assertEquals(Key.Unidentified, appKitLogicalKey(0x00, translation(null, status = -50)))
        assertEquals(Key.Unidentified, appKitLogicalKey(0x00, translation("😀")))
        assertEquals(Key.Unidentified, appKitLogicalKey(0x00, translation("\u0001")))
        assertEquals(Key.Unidentified, appKitLogicalKey(0x51, translation("\uF700")))
    }
}

internal fun translation(
    text: String?,
    status: Int = 0,
    deadKeyActive: Boolean = false,
): AppKitLogicalTranslationResult = AppKitLogicalTranslationResult(
    status = status,
    text = text,
    deadKeyActive = deadKeyActive,
)
