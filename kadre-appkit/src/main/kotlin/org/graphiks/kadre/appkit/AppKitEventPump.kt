@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kffi.objc.CFRunLoopGetMain
import org.graphiks.kffi.objc.CFRunLoopWakeUp
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSDate_distantFuture
import org.graphiks.kffi.objc.NSDate_distantPast
import org.graphiks.kffi.objc.NSDate_dateWithTimeIntervalSinceNow
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kffi.objc.managed.retain
import org.graphiks.kffi.objc.nextEventMatchingMask_untilDate_inMode_dequeue
import org.graphiks.kffi.objc.postEvent_atStart
import org.graphiks.kffi.objc.sendEvent

/** Manual NSApplication distribution with a real, thread-safe wake event. */
internal class AppKitEventPump : AutoCloseable {
    private val application = NSApplication(NSApplication.sharedApplication())
    private val lock = Any()
    private var closed = false

    private val wakeEvent: MemorySegment = autoreleasePool {
        val event = NSEvent.otherEventWithType_location_modifierFlags_timestamp_windowNumber_context_subtype_data1_data2(
            type = NSEventType.NSEventTypeApplicationDefined,
            location = NSPoint(0.0, 0.0),
            flags = NSEventModifierFlags(0L),
            time = 0.0,
            wNum = 0L,
            unusedPassNil = MemorySegment.NULL,
            subtype = WAKE_EVENT_SUBTYPE,
            d1 = WAKE_EVENT_DATA,
            d2 = 0L,
        )
        check(event != MemorySegment.NULL) { "AppKit could not create the wake event" }
        // The factory returns an autoreleased object; the loop owns one retain until close().
        ObjCRuntime.retain(event)
    }

    /** Negative seconds waits until an event or wake; zero drains without blocking. */
    fun pump(
        seconds: Double,
        mask: NSEventMask = NSEventMask.NSEventMaskAny,
    ): AppKitPumpResult {
        var result = AppKitPumpResult.TIMEOUT
        autoreleasePool {
            val expiration = when {
                seconds < 0.0 -> NSDate_distantFuture()
                seconds == 0.0 -> NSDate_distantPast()
                else -> NSDate_dateWithTimeIntervalSinceNow(seconds)
            }
            var event = application.nextEventMatchingMask_untilDate_inMode_dequeue(
                mask,
                expiration,
                NSDefaultRunLoopMode,
                true,
            )
            if (event != MemorySegment.NULL) result = AppKitPumpResult.EVENTS
            var dispatched = 0
            while (event != MemorySegment.NULL && dispatched < MAX_EVENTS_PER_TURN) {
                val nativeEvent = NSEvent(event)
                if (isWakeEvent(nativeEvent)) {
                    result = AppKitPumpResult.WAKE
                } else {
                    dispatch(nativeEvent)
                }
                dispatched++
                // `dequeue=true` would otherwise remove the next event without dispatching it.
                // Leave it in NSApplication's queue for the next pump turn.
                if (dispatched >= MAX_EVENTS_PER_TURN) break
                event = application.nextEventMatchingMask_untilDate_inMode_dequeue(
                    mask,
                    NSDate_distantPast(),
                    NSDefaultRunLoopMode,
                    true,
                )
            }
        }
        // Mapping a window and committing a resize are run-loop transactions, not NSEvent delivery.
        AppKitRuntime.turnRunLoop()
        return result
    }

    fun wakeUp() {
        synchronized(lock) {
            if (closed) return@synchronized
            try {
                // Apple documents postEvent:atStart: as callable from a secondary thread. Posting an
                // event also covers a wake that races with the transition into the native wait.
                application.postEvent_atStart(wakeEvent, false)
            } finally {
                CFRunLoopWakeUp(CFRunLoopGetMain())
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return@synchronized
            closed = true
            ObjCRuntime.release(wakeEvent)
        }
    }

    private fun isWakeEvent(event: NSEvent): Boolean =
        event.type() == NSEventType.NSEventTypeApplicationDefined &&
            event.subtype().rawValue == WAKE_EVENT_SUBTYPE.toLong() &&
            event.data1() == WAKE_EVENT_DATA &&
            event.data2() == 0L

    private fun dispatch(event: NSEvent) {
        if (event.windowNumber() == 0L && event.type() == NSEventType.NSEventTypeScrollWheel) {
            // CoreGraphics scroll events have no responder target. Other window-less events keep
            // NSApplication's normal routing, notably system-defined and application-defined ones.
            val target = scrollTargetWindow(event)
            if (target != MemorySegment.NULL) {
                deliverScrollToWindow(NSWindow(target), event)
                return
            }
        }
        application.sendEvent(event.ptr)
    }

    /**
     * Delivers a window-less scroll to [window]'s managed content view, which is the input surface
     * this backend registers for every window.
     *
     * `NSApplication.sendEvent` drops window-less scrolls (no responder target), and
     * `NSWindow.sendEvent` hit-tests the event's `locationInWindow` as window coordinates even
     * though a window-less event reports screen coordinates — measured empirically: delivery
     * succeeds only when the window's frame sits at the screen origin, where the two spaces
     * coincide. Invoking the content view's `scrollWheel:` directly is the delivery path that
     * reaches the hovered window at any frame position; [AppKitWindowInput] converts the
     * screen-space location for window-less events.
     */
    private fun deliverScrollToWindow(window: NSWindow, event: NSEvent) {
        val contentView = NSView(window.contentView())
        ObjCRuntime.msgSend(null, contentView.ptr, ObjCRuntime.sel("scrollWheel:"), event.ptr)
    }

    /**
     * The window a window-less scroll belongs to: the own window hit-testing the event-time
     * location, with the key window only as fallback when the point resolves to no own window
     * (empty desktop or a foreign window). Returns NULL when there is no target at all, preserving
     * the [NSApplication.sendEvent] fall-through.
     */
    private fun scrollTargetWindow(event: NSEvent): MemorySegment {
        val point = eventTimeScreenPoint(event)
        val hoveredNumber = NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(point, 0L)
        if (hoveredNumber != 0L) {
            val hovered = application.windowWithWindowNumber(hoveredNumber)
            if (hovered != MemorySegment.NULL) return hovered
        }
        return application.keyWindow()
    }

    /**
     * The event-time location in AppKit's bottom-left screen space, which is the space
     * `windowNumberAtPoint:belowWindowWithWindowNumber:` expects. A window-less event reports its
     * location in screen coordinates through [NSEvent.locationInWindow].
     *
     * `eventRef()` was measured to read back (0,0) for events created with `eventWithCGEvent:` even
     * when the CoreGraphics event carries a location, so the NSEvent's own location is the reliable
     * event-time point here; [NSEvent.mouseLocation] would read the cursor at dispatch time instead.
     */
    private fun eventTimeScreenPoint(event: NSEvent): NSPoint = event.locationInWindow()
}

internal enum class AppKitPumpResult {
    EVENTS,
    WAKE,
    TIMEOUT,
}

private const val MAX_EVENTS_PER_TURN: Int = 256
private const val WAKE_EVENT_SUBTYPE: Short = 0x4B41
private const val WAKE_EVENT_DATA: Long = 0x4B4152454445L
