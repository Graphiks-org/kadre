package org.graphiks.kadre.win32

import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32PayloadBudget
import org.graphiks.kffi.win32.managed.Win32TextChange
import org.graphiks.kffi.win32.managed.Win32TextConfiguration
import org.graphiks.kffi.win32.managed.Win32TextCapitalization
import org.graphiks.kffi.win32.managed.Win32TextAction
import org.graphiks.kffi.win32.managed.Win32TextLimits
import org.graphiks.kffi.win32.managed.Win32TextPurpose
import org.graphiks.kffi.win32.managed.Win32TextRange
import org.graphiks.kffi.win32.managed.Win32TextServices
import org.graphiks.kffi.win32.managed.Win32TextSnapshot
import org.graphiks.kffi.win32.managed.Win32TextStore

internal const val WIN32_WM_CHAR: Int = 0x0102
internal const val WIN32_WM_UNICHAR: Int = 0x0109
internal const val WIN32_WM_IME_CHAR: Int = 0x0286

/** One owner-thread TSF receiver and its deferred application writeback queue. */
internal class Win32TextInput private constructor(
    private val store: Win32TextStore,
    private val keyFilter: (Int, Long, Long) -> Boolean,
    private val deliver: (WindowEvent) -> Unit,
    private val reportFailure: (Throwable) -> Unit,
    private val readModifiers: () -> Win32TextModifiers,
) : AutoCloseable {
    private val state = Win32TextDocumentState(
        Win32TextSnapshot("", Win32TextRange(0, 0), 0L),
    )
    private val writebacks = ArrayDeque<Win32TextSnapshot>()
    private var draining = false
    private var suppressCommit = false
    private var closed = false

    fun activate() {
        if (closed) return
        drainWriteback()
        store.activate()
        drainWriteback()
    }

    /** Offers a key to TSF before TranslateMessage and adopts any resulting writeback afterwards. */
    fun filterKey(message: Int, wParam: Long, lParam: Long): Boolean {
        if (closed) return false
        drainWriteback()
        val consumed = keyFilter(message, wParam, lParam)
        drainWriteback()
        return consumed
    }

    /** Routes one character message exactly once and adopts its writeback after the native call. */
    fun handleCharacter(message: Int, wParam: Long, lParam: Long): Long? {
        if (closed) return null
        drainWriteback()
        val result = store.handleCharacter(message, wParam, lParam)
        drainWriteback()
        return result
    }

    /** Cancels before focus loss, then restores the previous native document focus. */
    fun setFocused(focused: Boolean) {
        if (closed) return
        if (focused) {
            drainWriteback()
            store.setFocused(true)
            drainWriteback()
        } else {
            cancelComposition()
            drainWriteback()
            store.setFocused(false)
            drainWriteback()
        }
    }

    /**
     * Terminates a composition without emitting its preedit. Adopting the provisional snapshot
     * first makes the native termination a composition-end notification rather than a commit;
     * restoring the base snapshot afterwards makes the same store reusable.
     */
    fun cancelComposition() {
        if (closed) return
        drainWriteback()
        val cancellation = state.prepareCancellation()
        if (cancellation.adopt != null) store.apply(cancellation.adopt)
        suppressCommit = true
        try {
            store.cancelComposition()
        } finally {
            suppressCommit = false
        }
        if (cancellation.restore != null) {
            store.apply(cancellation.restore)
            state.completeCancellation(cancellation.restore)
        }
        drainWriteback()
    }

    /** Closes the receiver before its HWND is destroyed, preserving the primary cleanup failure. */
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        try {
            cancelComposition()
        } catch (error: Throwable) {
            failure = error
        }
        closed = true
        writebacks.clear()
        try {
            store.revoke()
        } catch (error: Throwable) {
            failure = accumulate(failure, error)
        }
        try {
            store.close()
        } catch (error: Throwable) {
            failure = accumulate(failure, error)
        }
        failure?.let { throw it }
    }

    /** Applies accepted snapshots only after the native callback that produced them has returned. */
    fun drainWriteback() {
        if (closed || draining) return
        draining = true
        try {
            while (writebacks.isNotEmpty()) {
                val next = writebacks.removeFirst()
                store.apply(next)
            }
        } finally {
            draining = false
        }
    }

    private fun onChange(change: Win32TextChange): Boolean {
        if (closed) return false
        return try {
            val adoption = state.accept(change).filterCommittedText { text ->
                win32TextCommitAllowed(text, readModifiers())
            }
            if (adoption.writeback != null) writebacks.addLast(adoption.writeback)
            val committed = adoption.committedText
            if (committed != null && !suppressCommit) deliver(WindowEvent.Text(committed))
            true
        } catch (failure: Throwable) {
            reportFailure(failure)
            false
        }
    }

    private fun accumulate(previous: Throwable?, error: Throwable): Throwable =
        previous?.also { it.addSuppressed(error) } ?: error

    internal companion object {
        private val CONFIGURATION = Win32TextConfiguration(
            purpose = Win32TextPurpose.Text,
            action = Win32TextAction.Default,
            capitalization = Win32TextCapitalization.None,
            autocorrect = false,
            multiline = false,
        )
        private val LIMITS = Win32TextLimits(
            maxCodeUnits = 65_536,
            maxPendingCharacters = 256,
            maxCollectionElements = 64,
            payloadBudget = Win32PayloadBudget { AutoCloseable {} },
        )

        /** Creates and activates a store, closing it if activation fails. */
        fun open(
            services: Win32TextServices,
            hwnd: Long,
            deliver: (WindowEvent) -> Unit,
            reportFailure: (Throwable) -> Unit,
            readModifiers: () -> Win32TextModifiers = ::readWin32TextModifiers,
        ): Win32TextInput {
            var input: Win32TextInput? = null
            val store = services.createStore(
                hwnd = hwnd,
                initial = Win32TextSnapshot("", Win32TextRange(0, 0), 0L),
                config = CONFIGURATION,
                limits = LIMITS,
                onChange = { change -> input?.onChange(change) == true },
                onFailure = reportFailure,
            )
            val created = Win32TextInput(
                store = store,
                keyFilter = { message, wParam, lParam ->
                    services.filterKey(hwnd, message, wParam, lParam)
                },
                deliver = deliver,
                reportFailure = reportFailure,
                readModifiers = readModifiers,
            )
            input = created
            try {
                created.activate()
                return created
            } catch (failure: Throwable) {
                try {
                    created.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }
    }
}
