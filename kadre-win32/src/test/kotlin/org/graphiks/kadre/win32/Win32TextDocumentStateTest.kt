package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kffi.win32.managed.Win32TextChange
import org.graphiks.kffi.win32.managed.Win32TextRange
import org.graphiks.kffi.win32.managed.Win32TextSnapshot

class Win32TextDocumentStateTest {
    @Test
    fun replacementEmitsCommittedTextAndOneWriteback() {
        val state = Win32TextDocumentState(initial())
        val result = state.accept(replace("😀"))
        assertEquals("😀", result.committedText)
        assertEquals(
            Win32TextSnapshot("a😀b", Win32TextRange(3, 3), 11),
            result.writeback,
        )
        assertEquals(result.writeback, state.projected)
        assertFalse(state.hasComposition)
    }

    @Test
    fun compositionIsDeferredUntilTheNormalReplacement() {
        val state = Win32TextDocumentState(initial())
        val started = state.accept(composition("😀"))
        assertNull(started.writeback)
        assertNull(started.committedText)
        assertTrue(state.hasComposition)
        assertEquals(initial(), state.projected)

        val committed = state.accept(replace("😀"))
        assertEquals("😀", committed.committedText)
        assertEquals(
            Win32TextSnapshot("a😀b", Win32TextRange(3, 3), 11),
            committed.writeback,
        )
        assertFalse(state.hasComposition)
    }

    @Test
    fun compositionUpdatesKeepTheOriginalDocumentRange() {
        val state = Win32TextDocumentState(initial())
        state.accept(composition("😀"))
        val updated = state.accept(
            Win32TextChange.Composition(
                range = Win32TextRange(1, 1),
                text = "界",
                selection = Win32TextRange(1, 1),
                epoch = 10,
            ),
        )
        assertNull(updated.writeback)
        assertEquals(initial(), state.projected)

        val committed = state.accept(replace("界"))
        assertEquals("界", committed.committedText)
        assertEquals(
            Win32TextSnapshot("a界b", Win32TextRange(2, 2), 11),
            committed.writeback,
        )
    }

    @Test
    fun explicitCancellationAdoptsThenRestoresWithoutCommittedText() {
        val state = Win32TextDocumentState(initial())
        state.accept(composition("😀"))
        val cancellation = state.prepareCancellation()
        assertEquals(
            Win32TextSnapshot("a😀b", Win32TextRange(3, 3), 11),
            cancellation.adopt,
        )
        assertEquals(
            Win32TextSnapshot("ab", Win32TextRange(1, 1), 12),
            cancellation.restore,
        )
        assertEquals(cancellation.adopt, state.projected)

        val ended = state.accept(
            Win32TextChange.Composition(null, "", null, epoch = 11),
        )
        assertNull(ended.writeback)
        assertNull(ended.committedText)
        state.completeCancellation(checkNotNull(cancellation.restore))
        assertEquals(cancellation.restore, state.projected)
        assertFalse(state.hasComposition)
    }

    @Test
    fun selectionAndSubmitHaveDistinctWritebackSemantics() {
        val state = Win32TextDocumentState(initial())
        val selection = state.accept(
            Win32TextChange.Selection(Win32TextRange(0, 2), epoch = 10),
        )
        assertNull(selection.committedText)
        assertEquals(
            Win32TextSnapshot("ab", Win32TextRange(0, 2), 11),
            selection.writeback,
        )

        val submit = state.accept(Win32TextChange.Submit(epoch = 11))
        assertEquals("\n", submit.committedText)
        assertNull(submit.writeback)
    }

    @Test
    fun emptyReplacementIsWritebackWithoutText() {
        val state = Win32TextDocumentState(initial())
        val result = state.accept(
            Win32TextChange.Replace(Win32TextRange(1, 2), "", epoch = 10),
        )
        assertNull(result.committedText)
        assertEquals(
            Win32TextSnapshot("a", Win32TextRange(1, 1), 11),
            result.writeback,
        )
    }

    @Test
    fun staleEpochIsRejectedWithoutChangingTheProjection() {
        val state = Win32TextDocumentState(initial())
        assertFailsWith<IllegalArgumentException> {
            state.accept(Win32TextChange.Submit(epoch = 9))
        }
        assertEquals(initial(), state.projected)
    }

    private fun initial() = Win32TextSnapshot("ab", Win32TextRange(1, 1), 10)

    private fun replace(text: String) = Win32TextChange.Replace(
        range = Win32TextRange(1, 1),
        text = text,
        epoch = 10,
    )

    private fun composition(text: String) = Win32TextChange.Composition(
        range = Win32TextRange(1, 1),
        text = text,
        selection = Win32TextRange(text.length, text.length),
        epoch = 10,
    )
}
