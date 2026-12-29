package org.graphiks.kadre.win32

import org.graphiks.kffi.win32.managed.Win32TextChange
import org.graphiks.kffi.win32.managed.Win32TextRange
import org.graphiks.kffi.win32.managed.Win32TextSnapshot

/** The application writeback and optional committed text produced by one native observation. */
internal data class Win32TextAdoption(
    val writeback: Win32TextSnapshot? = null,
    val committedText: String? = null,
)

/** The two writebacks needed to cancel a composition without publishing its preedit. */
internal data class Win32TextCancellation(
    val adopt: Win32TextSnapshot? = null,
    val restore: Win32TextSnapshot? = null,
)

/**
 * Portable document bookkeeping for one Win32 text store.
 *
 * Native composition observations update a provisional projection but do not advance the accepted
 * epoch. A normal composition ending therefore reaches the native document as a Replace against
 * the last accepted snapshot. Explicit cancellation first adopts that projection, terminates the
 * native composition, and then restores the original snapshot with a fresh epoch. This keeps a
 * cancelled preedit out of the committed-text stream while leaving the native store reusable.
 */
internal class Win32TextDocumentState(initial: Win32TextSnapshot) {
    var projected: Win32TextSnapshot = initial
        private set

    private var composition: Composition? = null

    val hasComposition: Boolean get() = composition != null

    /** Folds one detached native observation into the projected document. */
    fun accept(change: Win32TextChange): Win32TextAdoption = when (change) {
        is Win32TextChange.Replace -> acceptReplace(change)
        is Win32TextChange.Selection -> acceptSelection(change)
        is Win32TextChange.Composition -> acceptComposition(change)
        is Win32TextChange.Submit -> {
            requireEpoch(change.epoch)
            Win32TextAdoption(committedText = "\n")
        }
    }

    /**
     * Prepares an explicit cancellation. The caller applies [Win32TextCancellation.adopt] before
     * terminating the native composition and [Win32TextCancellation.restore] afterwards.
     */
    fun prepareCancellation(): Win32TextCancellation {
        val current = composition ?: return Win32TextCancellation()
        require(projected == current.base) {
            "a composition cannot be cancelled across an unapplied document writeback"
        }
        val adopted = current.snapshot().copy(epoch = nextEpoch())
        val restore = current.base.copy(epoch = nextEpoch(adopted.epoch))
        projected = adopted
        composition = current.copy(
            base = adopted,
            range = Win32TextRange(
                current.range.start,
                current.range.start + current.text.length,
            ),
        )
        return Win32TextCancellation(adopt = adopted, restore = restore)
    }

    /** Completes the restoration after the native cancellation callback has returned. */
    fun completeCancellation(restore: Win32TextSnapshot) {
        projected = restore
        composition = null
    }

    private fun acceptReplace(change: Win32TextChange.Replace): Win32TextAdoption {
        val base = baseFor(change.epoch)
        require(change.range.endExclusive <= base.text.length) {
            "the Win32 replacement range is outside the accepted document"
        }
        val nextText = base.text.replaceRange(change.range.start, change.range.endExclusive, change.text)
        val selectionEnd = change.range.start + change.text.length
        val next = Win32TextSnapshot(
            text = nextText,
            selection = Win32TextRange(selectionEnd, selectionEnd),
            epoch = nextEpoch(),
        )
        projected = next
        composition = null
        return Win32TextAdoption(
            writeback = next,
            committedText = change.text.ifEmpty { null },
        )
    }

    private fun acceptSelection(change: Win32TextChange.Selection): Win32TextAdoption {
        requireEpoch(change.epoch)
        require(change.range.endExclusive <= projected.text.length) {
            "the Win32 selection range is outside the accepted document"
        }
        val next = projected.copy(
            selection = change.range,
            epoch = nextEpoch(),
        )
        projected = next
        return Win32TextAdoption(writeback = next)
    }

    private fun acceptComposition(change: Win32TextChange.Composition): Win32TextAdoption {
        val range = change.range
        if (range == null) {
            require(change.selection == null && change.text.isEmpty()) {
                "an ending Win32 composition must not carry replacement text"
            }
            requireEpoch(change.epoch)
            composition = null
            return Win32TextAdoption()
        }
        val selection = requireNotNull(change.selection) {
            "a Win32 composition range requires a relative selection"
        }
        require(selection.endExclusive <= change.text.length) {
            "the Win32 composition selection is outside the preedit"
        }
        val base = baseFor(change.epoch)
        require(range.endExclusive <= base.text.length) {
            "the Win32 composition range is outside the accepted document"
        }
        composition = Composition(
            base = base,
            range = range,
            text = change.text,
            selection = selection,
        )
        return Win32TextAdoption()
    }

    private fun baseFor(epoch: Long): Win32TextSnapshot {
        val current = composition
        val base = if (current != null && current.base.epoch == epoch) current.base else projected
        require(base.epoch == epoch && projected == base) {
            "the Win32 text observation has a stale document epoch"
        }
        return base
    }

    private fun requireEpoch(epoch: Long) {
        require(epoch == projected.epoch) {
            "the Win32 text observation has a stale document epoch"
        }
    }

    private fun nextEpoch(after: Long = projected.epoch): Long {
        require(after < Long.MAX_VALUE) { "the Win32 text epoch overflowed" }
        return after + 1
    }

    private data class Composition(
        val base: Win32TextSnapshot,
        val range: Win32TextRange,
        val text: String,
        val selection: Win32TextRange,
    ) {
        fun snapshot(): Win32TextSnapshot {
            val text = base.text.replaceRange(range.start, range.endExclusive, text)
            val selectionStart = range.start + selection.start
            val selectionEnd = range.start + selection.endExclusive
            return Win32TextSnapshot(
                text = text,
                selection = Win32TextRange(selectionStart, selectionEnd),
                epoch = base.epoch,
            )
        }
    }
}
