package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The physical vocabulary claims to mirror Linux `KEY_*`. Nothing enforced that before these tests:
 * the enum carried no number, so every backend had to rebuild the table by hand and any typo
 * silently remapped a key.
 */
class ScancodeEvdevTest {

    @Test
    fun theVocabularyKeepsItsSizeAndItsEvdevCoverage() {
        assertEquals(145, Scancode.entries.size)
        assertEquals(135, Scancode.entries.count { entry -> entry.evdevCode() != null })
    }

    @Test
    fun noTwoKeysShareAnEvdevCode() {
        // An ambiguous value would make the reverse lookup non-deterministic.
        val pairs = Scancode.entries.mapNotNull { entry -> entry.evdevCode()?.let { code -> code to entry } }
        assertEquals(pairs.size, pairs.toMap().size)
    }

    @Test
    fun everyCodeWalksBackToItsKey() {
        for (entry in Scancode.entries) {
            val code = entry.evdevCode() ?: continue
            assertEquals(entry, Scancode.fromEvdev(code), "evdev $code should resolve back to $entry")
        }
    }

    @Test
    fun theCodesAreLinuxAndNotOrdinals() {
        // Spot values read from input-event-codes.h. An ordinal-based table would pass the round-trip
        // test above while remapping every game's WASD, so these pin the actual numbers.
        assertEquals(1, Scancode.ESCAPE.evdevCode())
        assertEquals(2, Scancode.DIGIT_1.evdevCode())
        assertEquals(30, Scancode.A.evdevCode())
        assertEquals(42, Scancode.SHIFT_LEFT.evdevCode())
        assertEquals(86, Scancode.INTL_BACKSLASH.evdevCode())
        assertEquals(96, Scancode.NUMPAD_ENTER.evdevCode())
        assertEquals(103, Scancode.ARROW_UP.evdevCode())
        assertEquals(125, Scancode.META_LEFT.evdevCode())
    }

    @Test
    fun noKeyReportsTheReservedCode() {
        // 0 is KEY_RESERVED, not a key. A generator that mis-reads a hexadecimal define produces
        // exactly this value, which is how this test was born.
        assertEquals(emptyList(), Scancode.entries.filter { entry -> entry.evdevCode() == 0 })
    }

    @Test
    fun theExtendedRangeIsReadAsHexadecimal() {
        // input-event-codes.h writes values beyond 0xff in hex; 0x16c is KEY_FAVORITES.
        assertEquals(364, Scancode.LAUNCH_APP2.evdevCode())
        assertEquals(Scancode.LAUNCH_APP2, Scancode.fromEvdev(364))
    }

    @Test
    fun consumerLaunchNamesKeepTheirDocumentedEvdevInterpretations() {
        // Read from input-event-codes.h; these are semantic portable names, not literal define names.
        assertEquals(226, Scancode.LAUNCH_MUSIC.evdevCode()) // KEY_MEDIA
        assertEquals(156, Scancode.LAUNCH_APP1.evdevCode()) // KEY_BOOKMARKS
        assertEquals(364, Scancode.LAUNCH_APP2.evdevCode()) // KEY_FAVORITES
        assertEquals(Scancode.LAUNCH_MUSIC, Scancode.fromEvdev(226))
        assertEquals(Scancode.LAUNCH_APP1, Scancode.fromEvdev(156))
        assertEquals(Scancode.LAUNCH_APP2, Scancode.fromEvdev(364))
    }

    @Test
    fun evdevDoesNotNameEverythingThisEnumCovers() {
        // Windows virtual keys and vendor keys with no evdev equivalent. They are named here, so
        // claiming a Linux code for them would be a fabrication.
        val unnamed = Scancode.entries.filter { entry -> entry.evdevCode() == null }
        assertEquals(
            setOf(
                Scancode.ISO_LEVEL3_SHIFT,
                Scancode.ABNT_C1,
                Scancode.ABNT_C2,
                Scancode.CONVERT,
                Scancode.NON_CONVERT,
                Scancode.LANG1,
                Scancode.LANG2,
                Scancode.LANG3,
                Scancode.LANG4,
                Scancode.LANG5,
            ),
            unnamed.toSet(),
        )
    }

    @Test
    fun aKeyLayoutCannotNameStillKeepsItsNumber() {
        assertEquals(PhysicalKey.Named(Scancode.A), PhysicalKey.fromEvdev(30))

        // evdev names the key, this library does not: Native, never Unidentified, because the
        // platform did identify it and a consumer may still bind the number.
        val unknown = PhysicalKey.fromEvdev(767)
        assertEquals(PhysicalKey.Native(767L), unknown)
        assertTrue(unknown is PhysicalKey.Native)
        assertNull(Scancode.fromEvdev(767))
    }
}
