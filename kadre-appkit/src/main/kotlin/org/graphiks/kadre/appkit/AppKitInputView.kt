@file:OptIn(
    org.graphiks.kffi.CallbackRuntimeApi::class,
    org.graphiks.kffi.objc.PlatformAvailability::class,
)

package org.graphiks.kadre.appkit

import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.managed.ObjCManagedClass
import org.graphiks.kffi.objc.managed.ObjCMethodSignature
import org.graphiks.kffi.objc.managed.ObjCMethodSignatures

/**
 * A managed responder that receives input in every AppKit dispatch loop, including nested modal
 * tracking and fullscreen animation loops where a manual application pump would not see the event.
 *
 * These overrides intentionally do not call super: raw responder strings are not composed text, and
 * WindowEvent.Text/IME support is a separate chantier. Key equivalents not handled here still follow
 * AppKit's normal responder and application-delegate paths. `resetCursorRects` installs the
 * per-window cursor shape and visibility instead of relying on a one-shot global cursor change.
 */
internal class AppKitInputView(
    private val nativeWindow: NSWindow,
    private val input: AppKitWindowInput,
    private val cursor: AppKitCursor,
) : AutoCloseable {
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
    }

    val view: NSView = NSView(instance.receiver.ptr)

    override fun close() {
        instance.close()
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

private val inputViewClass: ObjCManagedClass by lazy {
    val methods = buildMap<String, ObjCMethodSignature<*>> {
        put("acceptsFirstResponder", ObjCMethodSignatures.Boolean)
        put("acceptsFirstMouse:", ObjCMethodSignatures.BooleanObject)
        put("resetCursorRects", ObjCMethodSignatures.Void)
        EVENT_SELECTORS.forEach { selector -> put(selector, ObjCMethodSignatures.VoidObject) }
    }
    ObjCManagedClass.registerOnce(superclassName = "NSView", methods = methods)
}
