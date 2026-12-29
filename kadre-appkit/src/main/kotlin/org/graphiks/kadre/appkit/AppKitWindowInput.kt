@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.CGEventSourceKeyState
import org.graphiks.kffi.objc.CGEventSourceStateID
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow

/**
 * The Kotlin-side input queue for one window. Native callbacks copy everything they need before
 * returning; no borrowed NSEvent or view pointer escapes this class.
 *
 * The same object owns the window's commit-only text composition state: marked text is tracked per
 * window and never emitted, and [onInsertText] is the only immediate funnel from a native string
 * into [WindowEvent.Text], exactly once per call. The single exception is the tightly scoped
 * deferred newline fallback in [interpretOnce]: one `Text("\n")` per outermost interpretation
 * chain when Return is interpreted as only `insertNewline:` and no `insertText:` commit occurred
 * anywhere in that chain.
 */
internal class AppKitWindowInput(
    private var onCommandQ: (() -> Unit)? = null,
    private val logicalKey: AppKitLogicalKey = { _, _ -> null },
) {
    private val state = AppKitInputState(logicalKey)
    private val composition = AppKitTextComposition()
    private val pending = ArrayDeque<WindowEvent>()
    private var closeRequested = false
    private var focused: Boolean? = null
    private var closed = false

    /**
     * Runs `interpretKeyEvents` for one eligible keyDown, wired by the native input view. Invoked
     * exactly once per non-Command keyDown, after the Key is enqueued; the synchronous
     * text-input callbacks it triggers commit through [onInsertText]. Cleared on [close].
     */
    var interpreter: (NSEvent) -> Unit = {}

    /** State recorded across one synchronous interpretation call; see [interpretationFrame]. */
    private class InterpretationFrame {
        var insertCommitted = false
        var newlineRequested = false
    }

    /** The interpretation frame currently running on this thread, if any. */
    private var interpretationFrame: InterpretationFrame? = null

    fun onEvent(event: NSEvent, view: NSView, scale: Double) {
        if (closed) return
        when (val type = event.type()) {
            NSEventType.NSEventTypeKeyDown -> {
                val flags = event.modifierFlags()
                val keyCode = event.keyCode()
                val keyEvent = state.key(keyCode, true, event.isARepeat(), appKitModifiers(flags))
                enqueue(keyEvent)
                val shortcutLogical = if (flags.contains(NSEventModifierFlags.NSEventModifierFlagCommand)) {
                    logicalKey(keyCode, Modifiers(Modifiers.META))
                } else {
                    null
                }
                if (isCommandQ(type, flags, shortcutLogical)) {
                    // Cmd-Q replaces the local close with the host callback when one is wired, so
                    // exactly one CloseRequested per open window results by construction rather
                    // than by timing. The null fallback keeps the standalone/test local close.
                    (onCommandQ ?: ::requestClose).invoke()
                } else if (!flags.contains(NSEventModifierFlags.NSEventModifierFlagCommand) && acceptsText()) {
                    // Commit-only text: the Key is preserved first, then the event is
                    // interpreted exactly once. A normal key may therefore produce Key followed by
                    // Text; that is not duplication. Command shortcuts skip interpretation, and an
                    // explicitly unfocused window never interprets late keyDowns.
                    interpretOnce(event)
                }
            }

            NSEventType.NSEventTypeKeyUp -> {
                enqueue(
                    state.key(
                        event.keyCode(),
                        false,
                        false,
                        appKitModifiers(event.modifierFlags()),
                    ),
                )
            }

            NSEventType.NSEventTypeFlagsChanged -> {
                val keyCode = event.keyCode()
                val down = CGEventSourceKeyState(
                    CGEventSourceStateID.kCGEventSourceStateHIDSystemState,
                    keyCode,
                )
                state.flagsChanged(keyCode, down, appKitModifiers(event.modifierFlags()))?.let(::enqueue)
            }

            NSEventType.NSEventTypeLeftMouseDown,
            NSEventType.NSEventTypeRightMouseDown,
            NSEventType.NSEventTypeOtherMouseDown,
            -> onButton(event, view, scale, ButtonState.PRESSED)

            NSEventType.NSEventTypeLeftMouseUp,
            NSEventType.NSEventTypeRightMouseUp,
            NSEventType.NSEventTypeOtherMouseUp,
            -> onButton(event, view, scale, ButtonState.RELEASED)

            NSEventType.NSEventTypeMouseMoved,
            NSEventType.NSEventTypeLeftMouseDragged,
            NSEventType.NSEventTypeRightMouseDragged,
            NSEventType.NSEventTypeOtherMouseDragged,
            -> enqueueMove(updatePosition(event, view, scale))

            NSEventType.NSEventTypeMouseEntered -> enqueue(WindowEvent.PointerEntered(true))

            NSEventType.NSEventTypeMouseExited -> enqueue(WindowEvent.PointerEntered(false))

            NSEventType.NSEventTypeScrollWheel -> {
                val position = updatePosition(event, view, scale)
                enqueue(
                    WindowEvent.Scroll(
                        appKitScrollDelta(
                            x = event.scrollingDeltaX(),
                            y = event.scrollingDeltaY(),
                            precise = event.hasPreciseScrollingDeltas(),
                            inverted = event.isDirectionInvertedFromDevice(),
                        ),
                        position,
                    ),
                )
            }

            else -> Unit
        }
    }

    /**
     * Runs one frame in a possibly nested interpretation chain around [interpreter]. AppKit may
     * interpret Return as only `doCommandBySelector("insertNewline:")` with no `insertText:` commit,
     * so the chain defers the newline. Only the outermost frame emits it, after NORMAL completion
     * of the whole chain: at most one `Text("\n")`, only when no `insertText:` commit occurred
     * anywhere in the chain and text is still accepted. Inner frames never emit the fallback. Both
     * callback orders therefore yield exactly one newline, while identical commits in separate
     * chains are never deduplicated.
     *
     * Every frame exit restores the enclosing frame in `finally` and propagates an immediate insert
     * commit to its parent even when the interpreter throws, because that `Text` was already
     * emitted. Newline intent propagates only after normal completion. Exceptional completion never
     * emits a deferred newline and does not retract an immediate commit; the restored frame stack
     * is clean for the next event.
     */
    private fun interpretOnce(event: NSEvent) {
        val frame = InterpretationFrame()
        val previous = interpretationFrame
        interpretationFrame = frame
        var completedNormally = false
        try {
            interpreter(event)
            completedNormally = true
        } finally {
            interpretationFrame = previous
            if (previous != null) {
                previous.insertCommitted = previous.insertCommitted || frame.insertCommitted
                if (completedNormally) {
                    previous.newlineRequested = previous.newlineRequested || frame.newlineRequested
                }
            }
        }
        if (completedNormally && previous == null &&
            frame.newlineRequested && !frame.insertCommitted && acceptsText()
        ) {
            enqueue(WindowEvent.Text("\n"))
        }
    }

    fun onFocus(value: Boolean) {
        if (closed || focused == value) return
        if (!value) {
            state.releaseAll().forEach(::enqueue)
            // Cancel the local composition before the window wiring performs the native
            // discardMarkedText right after this call, so any callback that cancel triggers finds
            // already-cleared state and emits no stale commit. Regain never replays it.
            composition.cancel()
        }
        focused = value
        enqueue(WindowEvent.Focused(value))
    }

    /** Coalesces requests until the queue is drained, just like the previous close-request flag. */
    fun requestClose() {
        if (closed || closeRequested) return
        closeRequested = true
        pending.addLast(WindowEvent.CloseRequested)
    }

    fun drain(): List<WindowEvent> {
        if (pending.isEmpty()) return emptyList()
        val drained = pending.toList()
        pending.clear()
        if (drained.any { it == WindowEvent.CloseRequested }) closeRequested = false
        return drained
    }

    fun close() {
        closed = true
        // Break the strong host back-reference during teardown: a consumer retaining a closed
        // window must not retain the host through window -> input -> callback -> host. Both the
        // normal AppKitWindow.close() path and the creation-failure catch call this close().
        onCommandQ = null
        interpreter = {}
        pending.clear()
        closeRequested = false
        state.clear()
        composition.cancel()
        focused = null
    }

    /**
     * The only immediate [WindowEvent.Text] funnel for native strings, called by the native
     * adapter's `insertText:replacementRange:` handler after it copied the borrowed string. Commits
     * exactly once per call and clears the marked state; a null or empty string commits nothing.
     * The only other Text source is the deferred newline fallback in [interpretOnce], which never
     * carries a native string.
     */
    fun onInsertText(text: String?, replacementRange: TextRange) {
        if (!acceptsText()) return
        val committed = composition.insertText(text, replacementRange) ?: return
        interpretationFrame?.insertCommitted = true
        enqueue(WindowEvent.Text(committed))
    }

    /** Marked-text update from `setMarkedText:selectedRange:replacementRange:`; never emits Text. */
    fun onSetMarkedText(text: String?, selectedRange: TextRange, replacementRange: TextRange) {
        if (!acceptsText()) return
        composition.setMarkedText(text, selectedRange, replacementRange)
    }

    /** Clears the marked state from the native `unmarkText`; the next insert still commits. */
    fun onUnmarkText() {
        if (!acceptsText()) return
        composition.unmarkText()
    }

    /**
     * Receives `doCommandBySelector:`. Outside an interpretation chain this commits nothing. Inside
     * one, `insertNewline:` records a deferred newline request that the outermost [interpretOnce]
     * frame resolves to at most one `Text("\n")` when no `insertText:` commit occurred anywhere in
     * the chain, so a Return that produces both callbacks is never duplicated.
     */
    fun onDoCommand(selector: String) {
        if (!acceptsText()) return
        if (selector == "insertNewline:") interpretationFrame?.newlineRequested = true
    }

    /**
     * Text is accepted only while the window is open and not explicitly unfocused. A window that
     * never reported focus yet (`focused == null`) still accepts direct focused IME/paste callbacks;
     * after `onFocus(false)` every late text callback and keyDown interpretation is rejected so a
     * cancelled composition can never emit or alter text, and focus regain has nothing to replay.
     */
    private fun acceptsText(): Boolean = !closed && focused != false

    /** Current marked-state answer for the native `hasMarkedText` callback. */
    fun hasMarkedText(): Boolean = composition.hasMarkedText()

    /** Current selection answer for the native `selectedRange` callback. */
    fun selectedTextRange(): TextRange = composition.selectedRange()

    /** Current marked-range answer for the native `markedRange` callback. */
    fun markedTextRange(): TextRange = composition.markedRange()

    /** Marked substring intersecting [proposedRange] for `attributedSubstringForProposedRange:`. */
    fun attributedSubstring(proposedRange: TextRange): AttributedSubstring? =
        composition.attributedSubstring(proposedRange)

    /** Range `firstRectForCharacterRange:` actually covers, or null for its zero/not-found answer. */
    fun firstRectActualRange(proposedRange: TextRange): TextRange? =
        composition.firstRectActualRange(proposedRange)

    private fun onButton(event: NSEvent, view: NSView, scale: Double, buttonState: ButtonState) {
        enqueue(
            WindowEvent.PointerButton(
                appKitMouseButton(event.buttonNumber()),
                buttonState,
                updatePosition(event, view, scale),
            ),
        )
    }

    private fun updatePosition(event: NSEvent, view: NSView, scale: Double): PhysicalPosition {
        val location = event.locationInWindow()
        // Only window-less SCROLL events are rerouted by AppKitEventPump, so only they report
        // screen-space locations; convert those through the window before the view. Every other
        // event — targeted or window-less — keeps the window-coordinate path.
        val point = if (event.type() == NSEventType.NSEventTypeScrollWheel && event.windowNumber() == 0L) {
            view.convertPoint_fromView(NSWindow(view.window()).convertPointFromScreen(location), MemorySegment.NULL)
        } else {
            view.convertPoint_fromView(location, MemorySegment.NULL)
        }
        val bounds = view.bounds()
        return appKitPhysicalPosition(
            x = point.x,
            y = point.y,
            boundsOriginX = bounds.origin.x,
            boundsOriginY = bounds.origin.y,
            boundsHeight = bounds.size.height,
            scale = scale,
        )
    }

    /** A consecutive position sample supersedes the previous one without reordering other events. */
    private fun enqueueMove(position: PhysicalPosition) {
        if (closed) return
        if (pending.lastOrNull() is WindowEvent.PointerMoved) pending.removeLast()
        pending.addLast(WindowEvent.PointerMoved(position))
    }

    private fun enqueue(event: WindowEvent) {
        if (!closed) pending.addLast(event)
    }
}
