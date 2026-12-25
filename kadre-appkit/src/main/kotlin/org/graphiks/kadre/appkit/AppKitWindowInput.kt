@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.CGEventSourceKeyState
import org.graphiks.kffi.objc.CGEventSourceStateID
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow

/**
 * The Kotlin-side input queue for one window. Native callbacks copy everything they need before
 * returning; no borrowed NSEvent or view pointer escapes this class.
 */
internal class AppKitWindowInput(
    private var onCommandQ: (() -> Unit)? = null,
) {
    private val state = AppKitInputState()
    private val pending = ArrayDeque<WindowEvent>()
    private var closeRequested = false
    private var focused: Boolean? = null
    private var closed = false

    fun onEvent(event: NSEvent, view: NSView, scale: Double) {
        if (closed) return
        when (val type = event.type()) {
            NSEventType.NSEventTypeKeyDown -> {
                val flags = event.modifierFlags()
                val keyCode = event.keyCode()
                enqueue(state.key(keyCode, true, event.isARepeat(), appKitModifiers(flags)))
                if (isCommandQ(type, flags, keyCode)) {
                    // Cmd-Q replaces the local close with the host callback when one is wired, so
                    // exactly one CloseRequested per open window results by construction rather
                    // than by timing. The null fallback keeps the standalone/test local close.
                    (onCommandQ ?: ::requestClose).invoke()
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

    fun onFocus(value: Boolean) {
        if (closed || focused == value) return
        if (!value) state.releaseAll().forEach(::enqueue)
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
        pending.clear()
        closeRequested = false
        state.clear()
        focused = null
    }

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
