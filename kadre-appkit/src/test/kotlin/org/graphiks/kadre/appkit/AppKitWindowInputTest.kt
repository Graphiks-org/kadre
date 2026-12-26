@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRect
import org.graphiks.kffi.objc.NSView

class AppKitWindowInputTest {
    @Test
    fun closeRequestsCoalesceOnlyUntilTheQueueIsDrained() {
        val input = AppKitWindowInput()

        input.requestClose()
        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())

        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())
        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun duplicateFocusNotificationsAreCoalesced() {
        val input = AppKitWindowInput()

        input.onFocus(true)
        input.onFocus(true)
        input.onFocus(false)
        input.onFocus(false)

        assertEquals(
            listOf(WindowEvent.Focused(true), WindowEvent.Focused(false)),
            input.drain(),
        )
    }

    @Test
    fun closeDropsPendingEventsAndIgnoresLaterCallbacks() {
        val input = AppKitWindowInput()
        input.requestClose()
        input.onFocus(true)

        input.close()
        input.requestClose()
        input.onFocus(false)

        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun aMoveBurstIsCoalescedToTheLatestPosition() {
        val input = AppKitWindowInput()

        for (index in 0 until 1_000) {
            input.send(NSEventType.NSEventTypeMouseMoved, x = index.toDouble(), y = 0.0)
        }

        val events = input.drain()
        assertEquals(1, events.size)
        assertEquals(WindowEvent.PointerMoved(PhysicalPosition(999, 100)), events.single())
    }

    @Test
    fun dragVariantsCoalesceWithMoves() {
        val input = AppKitWindowInput()
        val types = listOf(
            NSEventType.NSEventTypeMouseMoved,
            NSEventType.NSEventTypeLeftMouseDragged,
            NSEventType.NSEventTypeRightMouseDragged,
            NSEventType.NSEventTypeOtherMouseDragged,
        )

        types.forEachIndexed { index, type ->
            input.send(type, x = (index * 10).toDouble(), y = 0.0)
        }

        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(30, 100))),
            input.drain(),
        )
    }

    @Test
    fun movesSeparatedByButtonsKeepOrderAndPosition() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeLeftMouseDown, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 40.0, y = 40.0)
        input.send(NSEventType.NSEventTypeLeftMouseUp, x = 40.0, y = 40.0)

        assertEquals(
            listOf(
                WindowEvent.PointerMoved(PhysicalPosition(20, 80)),
                WindowEvent.PointerButton(
                    MouseButton.LEFT,
                    ButtonState.PRESSED,
                    PhysicalPosition(20, 80),
                ),
                WindowEvent.PointerMoved(PhysicalPosition(40, 60)),
                WindowEvent.PointerButton(
                    MouseButton.LEFT,
                    ButtonState.RELEASED,
                    PhysicalPosition(40, 60),
                ),
            ),
            input.drain(),
        )
    }

    @Test
    fun movesSeparatedByScrollKeepOrderAndDeltasAreNotMerged() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        input.send(
            NSEventType.NSEventTypeScrollWheel,
            x = 15.0,
            y = 15.0,
            deltaX = 1.0,
            deltaY = 2.0,
        )
        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)
        input.send(
            NSEventType.NSEventTypeScrollWheel,
            x = 35.0,
            y = 35.0,
            deltaX = 3.0,
            deltaY = 4.0,
        )

        assertEquals(
            listOf(
                WindowEvent.PointerMoved(PhysicalPosition(10, 90)),
                WindowEvent.Scroll(
                    ScrollDelta.Lines(-1.0, -2.0),
                    PhysicalPosition(15, 85),
                ),
                WindowEvent.PointerMoved(PhysicalPosition(30, 70)),
                WindowEvent.Scroll(
                    ScrollDelta.Lines(-3.0, -4.0),
                    PhysicalPosition(35, 65),
                ),
            ),
            input.drain(),
        )
    }

    @Test
    fun theCoalescingWindowEndsAtDrain() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(10, 90))),
            input.drain(),
        )

        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)

        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(30, 70))),
            input.drain(),
        )
    }

    @Test
    fun windowLessNonScrollEventKeepsWindowCoordinatePath() {
        // Review I-3: AppKitEventPump reroutes only window-less SCROLL events, so only they carry
        // screen-space locations. A window-less non-scroll event must keep the window-coordinate
        // path instead of being converted through its absent window. With the fake view's bounds
        // (0,0,100,100) and scale 1, the window-coordinate location (37,42) maps to (37,58); the
        // screen-conversion branch would map it through a nil window to (0,100).
        val input = AppKitWindowInput()

        input.send(NSEventType.NSEventTypeMouseMoved, x = 37.0, y = 42.0, windowNumber = 0L)

        val events = input.drain()
        assertEquals(1, events.size)
        assertEquals(WindowEvent.PointerMoved(PhysicalPosition(37, 58)), events.single())
    }

    @Test
    fun commandQWithHostCallbackFiresItOnceAndKeepsKeyQWithoutLocalClose() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ })

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(1, callbackCount)
        val events = input.drain()
        val key = events.filterIsInstance<WindowEvent.Key>().single()
        assertEquals(PhysicalKey.Named(Scancode.Q), key.physical)
        assertEquals(ButtonState.PRESSED, key.state)
        assertTrue(key.modifiers.meta)
        assertTrue(events.none { it == WindowEvent.CloseRequested })
    }

    @Test
    fun commandQWithoutHostCallbackFallsBackToExactlyOneLocalCloseAfterKeyQ() {
        val input = AppKitWindowInput()

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        val events = input.drain()
        assertEquals(2, events.size)
        assertTrue(events[0] is WindowEvent.Key)
        assertEquals(WindowEvent.CloseRequested, events[1])
    }

    @Test
    fun qWithoutCommandAndCommandWithAnotherKeyDoNotRequestClose() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ })

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = COMMAND_Q_KEY)
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = A_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(0, callbackCount)
        assertTrue(input.drain().none { it == WindowEvent.CloseRequested })
    }

    @Test
    fun closeClearsTheHostCallbackEdgeAndCmdQBeforeCloseIsUnchanged() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ })
        // Reflection on the internal field avoids adding a production test API; no GC is involved,
        // so the retention proof is deterministic.
        val callbackField = AppKitWindowInput::class.java.getDeclaredField("onCommandQ").apply {
            isAccessible = true
        }

        // Before close the host callback edge is present and Cmd-Q routes through it (unchanged).
        assertNotNull(callbackField.get(input))
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
        assertEquals(1, callbackCount)

        // After close the strong host back-reference is cleared, so a consumer retaining a closed
        // window cannot retain the host through window -> input -> callback -> host.
        input.close()
        assertNull(callbackField.get(input))

        // A closed input ignores further events, so the cleared edge is never invoked again.
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
        assertEquals(1, callbackCount)
    }
}

private const val COMMAND_Q_KEY: Short = 12
private const val A_KEY: Short = 0

private fun AppKitWindowInput.send(
    type: NSEventType,
    x: Double,
    y: Double,
    button: Long = 0L,
    deltaX: Double = 0.0,
    deltaY: Double = 0.0,
    windowNumber: Long = 1L,
    keyCode: Short = 0,
    modifiers: NSEventModifierFlags = NSEventModifierFlags(0L),
) {
    onEvent(
        FakeEvent(
            eventType = type,
            location = NSPoint(x, y),
            button = button,
            deltaX = deltaX,
            deltaY = deltaY,
            windowNumber = windowNumber,
            keyCode = keyCode,
            modifiers = modifiers,
        ),
        FakeView(),
        scale = 1.0,
    )
}

private class FakeEvent(
    private val eventType: NSEventType,
    private val location: NSPoint,
    private val button: Long,
    private val deltaX: Double,
    private val deltaY: Double,
    private val windowNumber: Long = 1L,
    private val keyCode: Short = 0,
    private val modifiers: NSEventModifierFlags = NSEventModifierFlags(0L),
) : NSEvent(MemorySegment.ofAddress(0x1000L)) {
    override fun type(): NSEventType = eventType

    override fun locationInWindow(): NSPoint = location

    override fun modifierFlags(): NSEventModifierFlags = modifiers

    override fun keyCode(): Short = keyCode

    override fun isARepeat(): Boolean = false

    // Defaults to a targeted event (window-space location); window-less events pass 0 and model
    // screen-space locations. Every selector production messages is overridden, so the bogus
    // fake pointer is never dereferenced.
    override fun windowNumber(): Long = windowNumber

    override fun buttonNumber(): Long = button

    override fun scrollingDeltaX(): Double = deltaX

    override fun scrollingDeltaY(): Double = deltaY

    override fun hasPreciseScrollingDeltas(): Boolean = false

    override fun isDirectionInvertedFromDevice(): Boolean = false
}

private class FakeView : NSView(MemorySegment.ofAddress(0x2000L)) {
    override fun convertPoint_fromView(point: NSPoint, view: MemorySegment): NSPoint = point

    // ABI-safe stand-in for a window-less event's absent window: messaging nil is defined AppKit
    // behavior (zero return), unlike messaging the bogus fake pointer, which would crash.
    override fun window(): MemorySegment = MemorySegment.NULL

    override fun bounds(): NSRect = NSRect(
        CGPoint(0.0, 0.0),
        CGSize(100.0, 100.0),
    )
}
