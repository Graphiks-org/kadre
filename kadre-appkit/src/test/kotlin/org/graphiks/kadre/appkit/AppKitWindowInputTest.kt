@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSEvent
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
}

private fun AppKitWindowInput.send(
    type: NSEventType,
    x: Double,
    y: Double,
    button: Long = 0L,
    deltaX: Double = 0.0,
    deltaY: Double = 0.0,
) {
    onEvent(
        FakeEvent(
            eventType = type,
            location = NSPoint(x, y),
            button = button,
            deltaX = deltaX,
            deltaY = deltaY,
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
) : NSEvent(MemorySegment.ofAddress(0x1000L)) {
    override fun type(): NSEventType = eventType

    override fun locationInWindow(): NSPoint = location

    override fun buttonNumber(): Long = button

    override fun scrollingDeltaX(): Double = deltaX

    override fun scrollingDeltaY(): Double = deltaY

    override fun hasPreciseScrollingDeltas(): Boolean = false

    override fun isDirectionInvertedFromDevice(): Boolean = false
}

private class FakeView : NSView(MemorySegment.ofAddress(0x2000L)) {
    override fun convertPoint_fromView(point: NSPoint, view: MemorySegment): NSPoint = point

    override fun bounds(): NSRect = NSRect(
        CGPoint(0.0, 0.0),
        CGSize(100.0, 100.0),
    )
}
