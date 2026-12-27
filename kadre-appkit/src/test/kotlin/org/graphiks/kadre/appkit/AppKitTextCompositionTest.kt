package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.WindowEvent

/**
 * Pure composition-state tests for the commit-only text input scope. Marked text never emits
 * [WindowEvent.Text]; only [AppKitWindowInput.onInsertText] commits, exactly once per call.
 */
class AppKitTextCompositionTest {

    @Test
    fun markedTextReportsCoherentRanges() {
        val composition = AppKitTextComposition()

        composition.setMarkedText("abc", TextRange(1L, 1L), TextRange(0L, 0L))

        assertTrue(composition.hasMarkedText())
        assertEquals(TextRange(0L, 3L), composition.markedRange())
        assertEquals(TextRange(1L, 1L), composition.selectedRange())
    }

    @Test
    fun insertReturnsTheCommittedTextAndClearsMarked() {
        val composition = AppKitTextComposition()
        composition.setMarkedText("abc", TextRange(3L, 0L), TextRange(0L, 0L))

        assertEquals("x", composition.insertText("x", TextRange(0L, 0L)))

        assertFalse(composition.hasMarkedText())
        assertEquals(TEXT_RANGE_NOT_FOUND, composition.markedRange())
        assertEquals(TextRange(0L, 0L), composition.selectedRange())
        // Each insert commits its own text exactly once; there is no content deduplication.
        assertEquals("y", composition.insertText("y", TextRange(0L, 0L)))
    }

    @Test
    fun unmarkThenInsertStillCommits() {
        val composition = AppKitTextComposition()
        composition.setMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))

        composition.unmarkText()

        assertFalse(composition.hasMarkedText())
        assertEquals("z", composition.insertText("z", TextRange(0L, 0L)))
    }

    @Test
    fun cancelClearsMarkedStateWithoutCommitting() {
        val composition = AppKitTextComposition()
        composition.setMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))

        composition.cancel()

        assertFalse(composition.hasMarkedText())
        assertEquals(TEXT_RANGE_NOT_FOUND, composition.markedRange())
        assertEquals(TextRange(0L, 0L), composition.selectedRange())
        assertNull(composition.attributedSubstring(TextRange(0L, 3L)))
    }

    @Test
    fun selectedRangeIsClampedToTheMarkedText() {
        val composition = AppKitTextComposition()

        composition.setMarkedText("abc", TextRange(10L, 5L), TextRange(0L, 0L))
        assertEquals(TextRange(3L, 0L), composition.selectedRange())

        composition.setMarkedText("abc", TextRange(1L, 99L), TextRange(0L, 0L))
        assertEquals(TextRange(1L, 2L), composition.selectedRange())
    }

    @Test
    fun emojiMarkedTextUsesUtf16CodeUnits() {
        val composition = AppKitTextComposition()
        // "😀ab" is 4 UTF-16 code units: the emoji is a surrogate pair.
        composition.setMarkedText("😀ab", TextRange(4L, 0L), TextRange(0L, 0L))

        assertEquals(TextRange(0L, 4L), composition.markedRange())
        assertEquals(
            AttributedSubstring("😀", TextRange(0L, 2L)),
            composition.attributedSubstring(TextRange(0L, 2L)),
        )
        assertEquals(
            AttributedSubstring("ab", TextRange(2L, 2L)),
            composition.attributedSubstring(TextRange(2L, 2L)),
        )
    }

    @Test
    fun attributedSubstringIntersectsTheProposedRange() {
        val composition = AppKitTextComposition()
        composition.setMarkedText("abcdef", TextRange(0L, 0L), TextRange(0L, 0L))

        assertEquals(
            AttributedSubstring("cde", TextRange(2L, 3L)),
            composition.attributedSubstring(TextRange(2L, 3L)),
        )
        // A proposed range running past the marked text is clamped to the intersection.
        assertEquals(
            AttributedSubstring("ef", TextRange(4L, 2L)),
            composition.attributedSubstring(TextRange(4L, 10L)),
        )
    }

    @Test
    fun attributedSubstringIsNullWhenIdleOrDisjoint() {
        val composition = AppKitTextComposition()
        assertNull(composition.attributedSubstring(TextRange(0L, 1L)))

        composition.setMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))

        assertNull(composition.attributedSubstring(TextRange(5L, 2L)))
        assertNull(composition.attributedSubstring(TextRange(3L, 0L)))
    }

    @Test
    fun firstRectActualRangeTracksTheMarkedIntersection() {
        val composition = AppKitTextComposition()
        assertNull(composition.firstRectActualRange(TextRange(0L, 1L)))

        composition.setMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))

        assertEquals(TextRange(1L, 2L), composition.firstRectActualRange(TextRange(1L, 5L)))
        assertNull(composition.firstRectActualRange(TextRange(7L, 2L)))
    }

    @Test
    fun invalidInputNeverCommits() {
        val composition = AppKitTextComposition()
        composition.setMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))

        // A null string is ignored entirely: no commit and no state change.
        assertNull(composition.insertText(null, TextRange(0L, 0L)))
        assertTrue(composition.hasMarkedText())

        // An empty string ends the composition but commits no content.
        assertNull(composition.insertText("", TextRange(0L, 0L)))
        assertFalse(composition.hasMarkedText())
    }

    @Test
    fun markedTextProducesZeroTextEvents() {
        val input = AppKitWindowInput()

        input.onSetMarkedText("abc", TextRange(1L, 0L), TextRange(0L, 0L))

        assertTrue(input.drain().isEmpty())
        assertTrue(input.hasMarkedText())
    }

    @Test
    fun insertCommitsExactlyOneTextEventAndClearsMarked() {
        val input = AppKitWindowInput()
        input.onSetMarkedText("abc", TextRange(3L, 0L), TextRange(0L, 0L))

        input.onInsertText("a", TextRange(0L, 0L))

        assertEquals(listOf(WindowEvent.Text("a")), input.drain())
        assertFalse(input.hasMarkedText())
        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun unmarkThenInsertStillCommitsAnEvent() {
        val input = AppKitWindowInput()
        input.onSetMarkedText("abc", TextRange(0L, 0L), TextRange(0L, 0L))
        input.onUnmarkText()

        input.onInsertText("b", TextRange(0L, 0L))

        assertEquals(listOf(WindowEvent.Text("b")), input.drain())
    }

    @Test
    fun focusLossCancelsCompositionWithoutReplay() {
        val input = AppKitWindowInput()
        input.onFocus(true)
        input.onSetMarkedText("x", TextRange(1L, 0L), TextRange(0L, 0L))
        input.drain()

        input.onFocus(false)

        val afterLoss = input.drain()
        assertTrue(afterLoss.contains(WindowEvent.Focused(false)))
        assertTrue(afterLoss.none { it is WindowEvent.Text })
        assertFalse(input.hasMarkedText())

        // Focus regain never replays the cancelled composition.
        input.onFocus(true)
        val afterRegain = input.drain()
        assertEquals(listOf(WindowEvent.Focused(true)), afterRegain)
    }

    @Test
    fun closeCancelsCompositionAndIgnoresLateCallbacks() {
        val input = AppKitWindowInput()
        input.onSetMarkedText("x", TextRange(1L, 0L), TextRange(0L, 0L))

        input.close()
        input.onInsertText("y", TextRange(0L, 0L))
        input.onSetMarkedText("z", TextRange(1L, 0L), TextRange(0L, 0L))
        input.onUnmarkText()

        assertTrue(input.drain().isEmpty())
        assertFalse(input.hasMarkedText())
    }

    @Test
    fun twoInputsIsolateCompositionState() {
        val first = AppKitWindowInput()
        val second = AppKitWindowInput()

        first.onSetMarkedText("a", TextRange(1L, 0L), TextRange(0L, 0L))

        assertTrue(first.hasMarkedText())
        assertFalse(second.hasMarkedText())

        second.onInsertText("b", TextRange(0L, 0L))
        assertEquals(listOf(WindowEvent.Text("b")), second.drain())
        assertTrue(first.drain().isEmpty())
        assertTrue(first.hasMarkedText())
    }

    @Test
    fun replacementRangesNeverDuplicateOrPartiallyCommit() {
        val input = AppKitWindowInput()

        // A replacement range on insert commits the full string exactly once.
        input.onInsertText("a", TextRange(0L, 10L))
        assertEquals(listOf(WindowEvent.Text("a")), input.drain())

        // A replacement range on marked text commits nothing.
        input.onSetMarkedText("m", TextRange(1L, 0L), TextRange(2L, 3L))
        assertTrue(input.drain().isEmpty())

        input.onInsertText("n", TextRange(2L, 3L))
        assertEquals(listOf(WindowEvent.Text("n")), input.drain())
    }

    @Test
    fun lateInsertAfterFocusLossEmitsNothing() {
        val input = AppKitWindowInput()
        input.onFocus(true)
        input.onSetMarkedText("x", TextRange(1L, 0L), TextRange(0L, 0L))
        input.onFocus(false)
        input.drain()

        // A late native insertText: callback after focus loss must not emit a stale commit.
        input.onInsertText("late", TextRange(0L, 0L))

        assertTrue(input.drain().none { it is WindowEvent.Text })
        assertFalse(input.hasMarkedText())
    }

    @Test
    fun lateMarkedCallbacksAfterFocusLossAlterNothing() {
        val input = AppKitWindowInput()
        input.onFocus(true)
        input.onFocus(false)
        input.drain()

        input.onSetMarkedText("y", TextRange(1L, 0L), TextRange(0L, 0L))
        assertFalse(input.hasMarkedText())

        input.onUnmarkText()
        input.onDoCommand("insertNewline:")
        assertTrue(input.drain().none { it is WindowEvent.Text })
        assertFalse(input.hasMarkedText())
    }

    @Test
    fun focusRegainAfterLateCallbacksDoesNotReplay() {
        val input = AppKitWindowInput()
        input.onFocus(true)
        input.onSetMarkedText("x", TextRange(1L, 0L), TextRange(0L, 0L))
        input.onFocus(false)
        input.onInsertText("late", TextRange(0L, 0L))
        input.onFocus(true)

        assertEquals(
            listOf(
                WindowEvent.Focused(true),
                WindowEvent.Focused(false),
                WindowEvent.Focused(true),
            ),
            input.drain(),
        )
    }
}
