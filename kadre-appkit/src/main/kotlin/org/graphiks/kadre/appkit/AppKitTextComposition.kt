@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import org.graphiks.kffi.objc.NSRange

/**
 * A range in UTF-16 code units, the unit `NSRange` and Kotlin [String] indices share. Keeping the
 * composition state in this pure value type lets the state machine be tested without any native
 * struct allocation; the native adapter converts at its boundary.
 */
internal data class TextRange(val location: Long, val length: Long)

/** The idle marked-range answer, mirroring AppKit's `{NSNotFound, 0}`. */
internal val TEXT_RANGE_NOT_FOUND: TextRange = TextRange(Long.MAX_VALUE, 0L)

/** The attributed substring a query returned and the document range it actually covers. */
internal data class AttributedSubstring(val text: String, val actualRange: TextRange)

/**
 * The per-window marked-text state of the commit-only text input scope.
 *
 * There is no document model: the current composition is the whole coherent world, so marked text
 * occupies document range `[0, markedLength)` and selection ranges are clamped into it. Marked
 * updates never commit; only [insertText] returns content to emit, exactly once per call, and
 * replacement ranges never fabricate partial commits or deletions. Focus loss and close use
 * [cancel], which drops the composition without emitting anything and without anything to replay.
 */
internal class AppKitTextComposition {
    private var markedText: String? = null
    private var selected: TextRange = TextRange(0L, 0L)

    fun hasMarkedText(): Boolean = markedText != null

    fun markedRange(): TextRange {
        val marked = markedText ?: return TEXT_RANGE_NOT_FOUND
        return TextRange(0L, marked.length.toLong())
    }

    fun selectedRange(): TextRange = if (markedText != null) selected else TextRange(0L, 0L)

    /**
     * Updates the marked text only. A `null` or empty string clears the composition, mirroring
     * AppKit's documented `setMarkedText:` behavior; [replacementRange] is accepted but never
     * commits or deletes anything because there is no document to edit.
     */
    fun setMarkedText(text: String?, selectedRange: TextRange, replacementRange: TextRange) {
        if (text.isNullOrEmpty()) {
            clear()
            return
        }
        markedText = text
        val markedLength = text.length.toLong()
        val location = selectedRange.location.coerceIn(0L, markedLength)
        val length = selectedRange.length.coerceIn(0L, markedLength - location)
        selected = TextRange(location, length)
    }

    /**
     * Commits [text] and ends the composition. Returns the text to emit as one `WindowEvent.Text`,
     * or `null` when there is nothing to commit: a `null` string is ignored entirely, and an empty
     * string ends the composition without content. [replacementRange] never changes what is
     * committed, so it cannot cause a partial or duplicate commit.
     */
    fun insertText(text: String?, replacementRange: TextRange): String? {
        if (text == null) return null
        clear()
        return text.ifEmpty { null }
    }

    /** Clears the marked state; the next insert still commits normally. */
    fun unmarkText() {
        clear()
    }

    /** Drops the composition on focus loss or close: no commit, and nothing left to replay. */
    fun cancel() {
        clear()
    }

    /**
     * Returns the marked substring intersecting [proposedRange], or `null` when idle or disjoint.
     * Ranges are UTF-16 code-unit ranges, so emoji surrogate pairs intersect by code unit exactly
     * as AppKit reports them.
     */
    fun attributedSubstring(proposedRange: TextRange): AttributedSubstring? {
        val marked = markedText ?: return null
        val intersection = intersection(proposedRange, marked.length.toLong()) ?: return null
        return AttributedSubstring(
            marked.substring(intersection.location.toInt(), (intersection.location + intersection.length).toInt()),
            intersection,
        )
    }

    /**
     * Returns the range [firstRectForCharacterRange] should report as actually covered, or `null`
     * when idle or disjoint so the adapter can answer its documented zero/not-found result.
     */
    fun firstRectActualRange(proposedRange: TextRange): TextRange? {
        val marked = markedText ?: return null
        return intersection(proposedRange, marked.length.toLong())
    }

    private fun clear() {
        markedText = null
        selected = TextRange(0L, 0L)
    }

    private companion object {
        /**
         * Intersects [proposed] with the document range `[0, markedLength)`. The proposed end is
         * computed with an overflow guard so an `NSNotFound`-scale location or length reads as
         * disjoint instead of wrapping negative.
         */
        fun intersection(proposed: TextRange, markedLength: Long): TextRange? {
            if (proposed.length <= 0L || markedLength <= 0L) return null
            val proposedEnd = if (proposed.location >= Long.MAX_VALUE - proposed.length) {
                Long.MAX_VALUE
            } else {
                proposed.location + proposed.length
            }
            val start = proposed.location.coerceAtLeast(0L)
            val end = proposedEnd.coerceAtMost(markedLength)
            if (start >= end) return null
            return TextRange(start, end - start)
        }
    }
}

/** Converts a native [NSRange] to the pure [TextRange] the composition state uses. */
internal fun NSRange.toTextRange(): TextRange = TextRange(location, length)

/** Converts a pure [TextRange] back to a native [NSRange] for the managed callback return. */
internal fun TextRange.toNSRange(): NSRange = NSRange(location, length)
