package org.graphiks.kadre.win32

import org.graphiks.kffi.win32.generated.GetKeyState

/** Modifier state sampled on the owner thread when a committed text value is delivered. */
internal data class Win32TextModifiers(
    val control: Boolean,
    val alt: Boolean,
    val meta: Boolean,
    val altGr: Boolean,
)

/**
 * Rejects system shortcuts without suppressing printable right-Alt AltGr input or ordinary Return commits.
 * Document writeback is deliberately independent from this delivery decision.
 */
internal fun win32TextCommitAllowed(text: String, modifiers: Win32TextModifiers): Boolean {
    if (text.isEmpty() || modifiers.meta) return false
    if (modifiers.altGr) return text.none { it.isISOControl() }
    if (modifiers.control || modifiers.alt) return false
    return text == "\n" || text == "\r" || text.none { it.isISOControl() }
}

/** Suppresses only the public commit, preserving the accepted document writeback. */
internal fun Win32TextAdoption.filterCommittedText(predicate: (String) -> Boolean): Win32TextAdoption =
    copy(committedText = committedText?.takeIf(predicate))

/** Reads, but never changes, the owner thread's keyboard state. */
internal fun readWin32TextModifiers(): Win32TextModifiers = Win32TextModifiers(
    control = win32KeyDown(0x11),
    alt = win32KeyDown(0x12),
    meta = win32KeyDown(0x5B) || win32KeyDown(0x5C),
    altGr = win32KeyDown(0xA5),
)

private fun win32KeyDown(virtualKey: Int): Boolean =
    GetKeyState(virtualKey).toInt() and 0x8000 != 0
