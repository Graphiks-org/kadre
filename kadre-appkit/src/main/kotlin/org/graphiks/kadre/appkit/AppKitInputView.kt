@file:OptIn(
    org.graphiks.kffi.CallbackRuntimeApi::class,
    org.graphiks.kffi.objc.PlatformAvailability::class,
)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import org.graphiks.kffi.objc.NSAttributedString
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSObject
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRange
import org.graphiks.kffi.objc.NSRect
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSTextInputContext
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.ObjCManagedClass
import org.graphiks.kffi.objc.managed.ObjCManagedTextInputValues
import org.graphiks.kffi.objc.managed.ObjCMethodSignature
import org.graphiks.kffi.objc.managed.ObjCMethodSignatures
import org.graphiks.kffi.objc.managed.ObjCObjectRangeResult
import org.graphiks.kffi.objc.managed.ObjCRectRangeResult

/**
 * A managed responder that receives input in every AppKit dispatch loop, including nested modal
 * tracking and fullscreen animation loops where a manual application pump would not see the event.
 *
 * These overrides intentionally do not call super: raw responder strings are not composed text, and
 * `WindowEvent.Text` is never derived from `NSEvent.characters`. Key equivalents not handled here
 * still follow AppKit's normal responder and application-delegate paths. `resetCursorRects`
 * installs the per-window cursor shape and visibility instead of relying on a one-shot global
 * cursor change.
 *
 * The view also adopts `NSTextInputClient` for the commit-only text scope. `insertText:` is the
 * only immediate `WindowEvent.Text` funnel for native strings and copies the borrowed string
 * immediately; the input side adds at most one deferred newline `Text` per outermost interpretation
 * chain when Return is interpreted as only `insertNewline:` with no commit anywhere in that chain.
 * Marked-text updates only change the per-window composition state in [AppKitWindowInput].
 * Returned attributed strings and the empty attributes array are owned by [textInputValues], which
 * closes before the managed instance so no callback
 * can return a value whose owner is already gone.
 */
internal class AppKitInputView(
    private val nativeWindow: NSWindow,
    private val input: AppKitWindowInput,
    private val cursor: AppKitCursor,
) : AutoCloseable {
    private val textInputValues = ObjCManagedTextInputValues()
    private val instance = inputViewClass.createInstance {
        onBoolean("acceptsFirstResponder", fallback = true) { true }
        // The activating click on a background window must reach the responder chain as a real
        // mouseDown:/mouseUp:, not only focus the window (multi-window routing requirement).
        onBooleanObject("acceptsFirstMouse:", fallback = true) { true }
        onVoid("resetCursorRects") { cursor.resetCursorRects() }
        EVENT_SELECTORS.forEach { selector ->
            onVoidObject(selector) { event ->
                input.onEvent(
                    NSEvent(event.ptr),
                    NSView(nativeWindow.contentView()),
                    nativeWindow.backingScaleFactor().coerceAtLeast(1.0),
                )
            }
        }
        // NSTextInputClient, commit-only scope. Every borrowed string is copied before return.
        onVoidObjectRange("insertText:replacementRange:") { string, replacementRange ->
            input.onInsertText(copyBorrowedText(string), replacementRange.toTextRange())
        }
        onVoidSelector("doCommandBySelector:") { selector -> input.onDoCommand(selector) }
        onVoidObjectRangeRange(
            "setMarkedText:selectedRange:replacementRange:",
        ) { string, selectedRange, replacementRange ->
            input.onSetMarkedText(
                copyBorrowedText(string),
                selectedRange.toTextRange(),
                replacementRange.toTextRange(),
            )
        }
        onVoid("unmarkText") { input.onUnmarkText() }
        onRange("selectedRange", fallback = NSRange(0L, 0L)) { input.selectedTextRange().toNSRange() }
        onRange("markedRange", fallback = TEXT_RANGE_NOT_FOUND.toNSRange()) {
            input.markedTextRange().toNSRange()
        }
        onBoolean("hasMarkedText", fallback = false) { input.hasMarkedText() }
        onObjectRangeOutRange(
            "attributedSubstringForProposedRange:actualRange:",
            fallback = ObjCObjectRangeResult(null, TEXT_RANGE_NOT_FOUND.toNSRange()),
        ) { range ->
            val substring = input.attributedSubstring(range.toTextRange())
            if (substring == null) {
                // Documented not-found answer: NULL value with the NSNotFound actual range, never
                // a zero range that could make an IME believe character zero exists.
                ObjCObjectRangeResult(null, TEXT_RANGE_NOT_FOUND.toNSRange())
            } else {
                ObjCObjectRangeResult(
                    textInputValues.attributedString(substring.text),
                    substring.actualRange.toNSRange(),
                )
            }
        }
        onObject("validAttributesForMarkedText", fallback = null) { textInputValues.markedTextAttributes() }
        onRectRangeOutRange(
            "firstRectForCharacterRange:actualRange:",
            fallback = ObjCRectRangeResult(ZERO_RECT, TEXT_RANGE_NOT_FOUND.toNSRange()),
        ) { range ->
            val actual = input.firstRectActualRange(range.toTextRange())
            if (actual == null) {
                // Documented idle/out-of-range answer: zero rect with a not-found actual range.
                ObjCRectRangeResult(ZERO_RECT, TEXT_RANGE_NOT_FOUND.toNSRange())
            } else {
                // Whole-view geometry while composing; per-character geometry is out of scope.
                ObjCRectRangeResult(viewScreenRect(), actual.toNSRange())
            }
        }
        onULongPoint("characterIndexForPoint:", fallback = TEXT_RANGE_NOT_FOUND.location) { _ ->
            // Explicitly not hit-tested in the commit-only scope: always the NSNotFound answer,
            // never a fabricated character index such as zero.
            TEXT_RANGE_NOT_FOUND.location
        }
    }

    val view: NSView = NSView(instance.receiver.ptr)

    init {
        // Wire the single interpretation call for eligible keyDowns. The lambda runs synchronously
        // inside the native keyDown: callback, so the borrowed event never escapes its extent.
        input.interpreter = { event -> interpret(event) }
    }

    /** Calls `interpretKeyEvents:` exactly once with the borrowed event wrapped in an NSArray. */
    private fun interpret(event: NSEvent) {
        autoreleasePool {
            val array = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                ObjCRuntime.getClass("NSArray"),
                ObjCRuntime.sel("arrayWithObject:"),
                event.ptr,
            ) as MemorySegment
            view.interpretKeyEvents(array)
        }
    }

    /**
     * Cancels the native marked text. The window wiring calls this only after the local
     * composition was already cancelled, so any callback this triggers finds cleared state and
     * emits no stale commit.
     */
    fun discardMarkedText() {
        val context = view.inputContext()
        if (context != MemorySegment.NULL) NSTextInputContext(context).discardMarkedText()
    }

    override fun close() {
        input.interpreter = {}
        // Returned-value ownership closes before the managed instance, in both the normal close
        // path and the creation-failure cleanup that calls this same close().
        try {
            textInputValues.close()
        } finally {
            instance.close()
        }
    }

    /** Whole-view geometry in screen coordinates, reported while a composition is active. */
    private fun viewScreenRect(): NSRect {
        val inWindow = view.convertRect_toView(view.bounds(), MemorySegment.NULL)
        return nativeWindow.convertRectToScreen(inWindow)
    }

    /**
     * Copies a borrowed `insertText:`/`setMarkedText:` argument into a Kotlin String before the
     * callback returns. Accepts NSString and NSAttributedString; a nil or nil-string argument
     * copies as null.
     */
    private fun copyBorrowedText(value: NSObject): String? {
        if (value.ptr == MemorySegment.NULL) return null
        val isAttributed = ObjCRuntime.msgSend(
            ValueLayout.JAVA_BOOLEAN,
            value.ptr,
            ObjCRuntime.sel("isKindOfClass:"),
            ObjCRuntime.getClass("NSAttributedString"),
        ) as Boolean
        val stringPtr = if (isAttributed) NSAttributedString(value.ptr).string() else value.ptr
        if (stringPtr == MemorySegment.NULL) return null
        return ObjCRuntime.toJavaString(stringPtr)
    }
}

private val EVENT_SELECTORS = listOf(
    "keyDown:",
    "keyUp:",
    "flagsChanged:",
    "mouseDown:",
    "mouseUp:",
    "rightMouseDown:",
    "rightMouseUp:",
    "otherMouseDown:",
    "otherMouseUp:",
    "mouseMoved:",
    "mouseDragged:",
    "rightMouseDragged:",
    "otherMouseDragged:",
    "mouseEntered:",
    "mouseExited:",
    "scrollWheel:",
)

private val ZERO_RECT: NSRect = NSRect(NSPoint(0.0, 0.0), NSSize(0.0, 0.0))

private val inputViewClass: ObjCManagedClass by lazy {
    val methods = buildMap<String, ObjCMethodSignature<*>> {
        put("acceptsFirstResponder", ObjCMethodSignatures.Boolean)
        put("acceptsFirstMouse:", ObjCMethodSignatures.BooleanObject)
        put("resetCursorRects", ObjCMethodSignatures.Void)
        EVENT_SELECTORS.forEach { selector -> put(selector, ObjCMethodSignatures.VoidObject) }
        put("insertText:replacementRange:", ObjCMethodSignatures.VoidObjectRange)
        put("doCommandBySelector:", ObjCMethodSignatures.VoidSelector)
        put("setMarkedText:selectedRange:replacementRange:", ObjCMethodSignatures.VoidObjectRangeRange)
        put("unmarkText", ObjCMethodSignatures.Void)
        put("selectedRange", ObjCMethodSignatures.Range)
        put("markedRange", ObjCMethodSignatures.Range)
        put("hasMarkedText", ObjCMethodSignatures.Boolean)
        put(
            "attributedSubstringForProposedRange:actualRange:",
            ObjCMethodSignatures.ObjectRangeOutRange,
        )
        put("validAttributesForMarkedText", ObjCMethodSignatures.Object)
        put("firstRectForCharacterRange:actualRange:", ObjCMethodSignatures.RectRangeOutRange)
        put("characterIndexForPoint:", ObjCMethodSignatures.ULongPoint)
    }
    ObjCManagedClass.registerOnce(
        superclassName = "NSView",
        protocols = setOf("NSTextInputClient"),
        methods = methods,
    )
}
