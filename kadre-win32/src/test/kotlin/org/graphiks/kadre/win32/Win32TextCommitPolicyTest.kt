package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kffi.win32.managed.Win32TextRange
import org.graphiks.kffi.win32.managed.Win32TextSnapshot

class Win32TextCommitPolicyTest {
    @Test
    fun ordinaryTextAndReturnRemainAllowed() {
        assertTrue(win32TextCommitAllowed("x", NO_MODIFIERS))
        assertTrue(win32TextCommitAllowed("😀", NO_MODIFIERS))
        assertTrue(win32TextCommitAllowed("\n", NO_MODIFIERS))
        assertTrue(win32TextCommitAllowed("\r", NO_MODIFIERS))
        assertFalse(win32TextCommitAllowed("", NO_MODIFIERS))
        assertFalse(win32TextCommitAllowed("\u0001", NO_MODIFIERS))
        assertFalse(win32TextCommitAllowed("\u001B", NO_MODIFIERS))
    }

    @Test
    fun controlAltAndMetaShortcutsAreRejected() {
        val shortcuts = listOf(
            NO_MODIFIERS.copy(control = true),
            NO_MODIFIERS.copy(alt = true),
            NO_MODIFIERS.copy(control = true, alt = true),
            NO_MODIFIERS.copy(meta = true),
        )

        for (modifiers in shortcuts) {
            assertFalse(win32TextCommitAllowed("x", modifiers))
            assertFalse(win32TextCommitAllowed("\n", modifiers))
        }
    }

    @Test
    fun rightAltAltGrKeepsPrintableTextButNotControlCommits() {
        val altGr = NO_MODIFIERS.copy(control = true, alt = true, altGr = true)

        assertTrue(win32TextCommitAllowed("@", altGr))
        assertTrue(win32TextCommitAllowed("😀", altGr))
        assertFalse(win32TextCommitAllowed("\n", altGr))
        assertFalse(win32TextCommitAllowed("\u0001", altGr))
        assertFalse(win32TextCommitAllowed("@", altGr.copy(meta = true)))
    }

    @Test
    fun deliveryFilterPreservesTheDocumentWriteback() {
        val writeback = Win32TextSnapshot("ax", Win32TextRange(1, 1), 1L)
        val adoption = Win32TextAdoption(writeback = writeback, committedText = "x")

        val filtered = adoption.filterCommittedText { false }

        assertNull(filtered.committedText)
        assertEquals(writeback, filtered.writeback)
        assertEquals("x", adoption.filterCommittedText { true }.committedText)
    }
}

private val NO_MODIFIERS = Win32TextModifiers(
    control = false,
    alt = false,
    meta = false,
    altGr = false,
)
