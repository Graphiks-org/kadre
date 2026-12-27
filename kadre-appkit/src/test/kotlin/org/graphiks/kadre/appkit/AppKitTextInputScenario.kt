@file:OptIn(
    org.graphiks.kffi.CallbackRuntimeApi::class,
    org.graphiks.kffi.objc.PlatformAvailability::class,
)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSAttributedString
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSInputManager
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRange
import org.graphiks.kffi.objc.NSRangePointer
import org.graphiks.kffi.objc.NSRect
import org.graphiks.kffi.objc.NSTextView
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.attributedSubstringForProposedRange_actualRange
import org.graphiks.kffi.objc.characterIndexForPoint
import org.graphiks.kffi.objc.doCommandBySelector
import org.graphiks.kffi.objc.firstRectForCharacterRange_actualRange
import org.graphiks.kffi.objc.hasMarkedText
import org.graphiks.kffi.objc.initWithString
import org.graphiks.kffi.objc.insertText_replacementRange
import org.graphiks.kffi.objc.markedRange
import org.graphiks.kffi.objc.postEvent_atStart
import org.graphiks.kffi.objc.selectedRange
import org.graphiks.kffi.objc.setMarkedText_selectedRange_replacementRange
import org.graphiks.kffi.objc.unmarkText
import org.graphiks.kffi.objc.validAttributesForMarkedText
import org.graphiks.kffi.objc.managed.respondsToSelector

/**
 * Exercises the commit-only text input path on AppKit's process main thread, outside the Gradle
 * test worker. Direct `NSTextInputClient` messages go through the generated kffi caller extensions
 * wrapped around the managed content view pointer: the Kotlin wrapper type is only a static
 * receiver, because Objective-C dispatch is dynamic and the managed view implements the selectors.
 *
 * Real input-source dead keys and IME candidate selection are deliberately NOT validated here:
 * every event in this scenario is synthetic, so that validation remains a manual opt-in.
 */
fun main() {
    val log = TextInputScenarioLog()
    val application = TextInputApplication(log)
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify("text input scenario does not throw", false, error.toString())
        error.printStackTrace()
    } finally {
        loop.close()
    }
    log.finish()
}

private class TextInputScenarioLog {
    private var failures = 0

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures++
        val status = if (ok) "PASS" else "FAIL"
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("$status  $label$suffix")
    }

    fun finish(): Nothing {
        println("MANUAL-OPT-IN: real input-source dead keys and IME candidate selection are not validated by these synthetic events")
        println(if (failures == 0) "RESULT ok" else "RESULT fail ($failures assertion(s))")
        System.out.flush()
        exitProcess(if (failures == 0) 0 else 1)
    }
}

private enum class TextPhase {
    MAPPING,
    SELECTORS,
    DIRECT_NSSTRING_COMMIT,
    DIRECT_ATTRIBUTED_COMMIT,
    MARKED_THEN_COMMIT,
    ABI_CHECKS,
    POSTED_ASCII,
    TWO_WINDOW_ROUTING,
    FOCUS_LOSS_CANCELLATION,
    POSTED_RETURN,
    DONE,
}

private class TextInputApplication(
    private val log: TextInputScenarioLog,
) : Application {
    private val received = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nativeA: NSWindow? = null
    private var nativeB: NSWindow? = null
    private var viewA: NSView? = null
    private var viewB: NSView? = null
    private var numberA = 0L
    private var numberB = 0L
    private var phase = TextPhase.MAPPING
    private var deadlineNanos = 0L
    private var framesInPhase = 0
    private var eventBaseline = 0
    private var metFrame = -1

    override fun onStart(host: ApplicationHost) {
        host.controlFlow = ControlFlow.Poll
        val a = host.createWindow(
            WindowAttributes(
                title = TITLE_A,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                activateOnShow = true,
            ),
        )
        val b = host.createWindow(
            WindowAttributes(
                title = TITLE_B,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                activateOnShow = false,
            ),
        )
        idA = a.getOrNull()?.id
        idB = b.getOrNull()?.id
        log.verify("two text input windows are created", idA != null && idB != null, "$a $b")
        if (idA == null || idB == null) {
            phase = TextPhase.DONE
            host.exit()
            return
        }
        beginPhase(TextPhase.MAPPING)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        received += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == TextPhase.DONE) return
        framesInPhase++
        when (phase) {
            TextPhase.MAPPING -> advanceMapping(host)
            TextPhase.SELECTORS -> advanceSelectors(host)
            TextPhase.DIRECT_NSSTRING_COMMIT -> advanceDirectNSStringCommit(host)
            TextPhase.DIRECT_ATTRIBUTED_COMMIT -> advanceDirectAttributedCommit(host)
            TextPhase.MARKED_THEN_COMMIT -> advanceMarkedThenCommit(host)
            TextPhase.ABI_CHECKS -> advanceAbiChecks(host)
            TextPhase.POSTED_ASCII -> advancePostedAscii(host)
            TextPhase.TWO_WINDOW_ROUTING -> advanceTwoWindowRouting(host)
            TextPhase.FOCUS_LOSS_CANCELLATION -> advanceFocusLossCancellation(host)
            TextPhase.POSTED_RETURN -> advancePostedReturn(host)
            TextPhase.DONE -> Unit
        }
    }

    private fun beginPhase(next: TextPhase) {
        phase = next
        framesInPhase = 0
        eventBaseline = received.size
        metFrame = -1
        deadlineNanos = System.nanoTime() + PHASE_TIMEOUT_NANOS
    }

    private fun abort(host: ApplicationHost, label: String, detail: String) {
        log.verify(label, false, detail)
        phase = TextPhase.DONE
        host.exit()
    }

    private fun timedOut(): Boolean = System.nanoTime() > deadlineNanos

    /**
     * Waits until [conditionMet] holds for [SETTLE_FRAMES] consecutive frames so late duplicates
     * are observed before asserting. Returns false while still waiting; aborts on timeout.
     */
    private fun settled(host: ApplicationHost, label: String, conditionMet: Boolean): Boolean {
        if (conditionMet && metFrame < 0) metFrame = framesInPhase
        if (metFrame >= 0 && framesInPhase >= metFrame + SETTLE_FRAMES) return true
        if (timedOut()) abort(host, label, "condition not met within timeout")
        return false
    }

    private fun eventsSinceBaseline(): List<Pair<WindowId, WindowEvent>> =
        received.drop(eventBaseline)

    private fun eventsFor(window: WindowId?): List<WindowEvent> =
        eventsSinceBaseline().filter { it.first == window }.map { it.second }

    private fun textsFor(window: WindowId?): List<WindowEvent.Text> =
        eventsFor(window).filterIsInstance<WindowEvent.Text>()

    private fun advanceMapping(host: ApplicationHost) {
        if (framesInPhase == 1) return
        val windows = nativeWindowsByTitle()
        val a = windows[TITLE_A]
        val b = windows[TITLE_B]
        val mapped = a != null && b != null && a.isVisible() && b.isVisible()
        if (!settled(host, "two native windows map by title", mapped)) return
        if (a == null || b == null) {
            abort(host, "two native windows map by title", "unmapped after settle: ${windows.keys}")
            return
        }
        nativeA = a
        nativeB = b
        numberA = a.windowNumber()
        numberB = b.windowNumber()
        viewA = NSView(a.contentView())
        viewB = NSView(b.contentView())
        val ok = numberA != 0L && numberB != 0L && numberA != numberB
        if (!ok) {
            abort(host, "two native windows map by title", "numberA=$numberA numberB=$numberB")
            return
        }
        log.verify("two native windows map by title", true, "numberA=$numberA numberB=$numberB")
        beginPhase(TextPhase.SELECTORS)
    }

    private fun advanceSelectors(host: ApplicationHost) {
        val view = viewA ?: return abort(host, "managed view adopts all 11 NSTextInputClient selectors", "no view")
        // Safe respondsToSelector checks gate every direct message below, so a view that does not
        // adopt the protocol fails cleanly instead of raising an unrecognized-selector exception.
        val missing = TEXT_INPUT_SELECTORS.filterNot { view.respondsToSelector(it) }
        if (missing.isNotEmpty()) {
            abort(host, "managed view adopts all 11 NSTextInputClient selectors", "missing=$missing")
            return
        }
        log.verify("managed view adopts all 11 NSTextInputClient selectors", true)
        beginPhase(TextPhase.DIRECT_NSSTRING_COMMIT)
    }

    private fun advanceDirectNSStringCommit(host: ApplicationHost) {
        val view = viewA ?: return
        val window = idA ?: return
        if (framesInPhase == 1) {
            directInsertText(view, "a")
            return
        }
        if (!settled(host, "direct NSString insertText commits one Text under the focused window", textsFor(window).isNotEmpty())) return
        val texts = textsFor(window)
        val keys = eventsFor(window).filterIsInstance<WindowEvent.Key>()
        val ok = texts == listOf(WindowEvent.Text("a")) && keys.isEmpty() && textsFor(idB).isEmpty()
        if (!ok) {
            abort(host, "direct NSString insertText commits one Text under the focused window", "texts=$texts keys=$keys textsB=${textsFor(idB)}")
            return
        }
        log.verify("direct NSString insertText commits one Text under the focused window", true)
        log.verify("a direct commit produces no Text on the other window", true)
        beginPhase(TextPhase.DIRECT_ATTRIBUTED_COMMIT)
    }

    private fun advanceDirectAttributedCommit(host: ApplicationHost) {
        val view = viewA ?: return
        val window = idA ?: return
        if (framesInPhase == 1) {
            directInsertAttributedText(view, "b")
            return
        }
        if (!settled(host, "direct NSAttributedString insertText commits one Text", textsFor(window).isNotEmpty())) return
        val texts = textsFor(window)
        if (texts != listOf(WindowEvent.Text("b"))) {
            abort(host, "direct NSAttributedString insertText commits one Text", "texts=$texts")
            return
        }
        log.verify("direct NSAttributedString insertText commits one Text", true)
        beginPhase(TextPhase.MARKED_THEN_COMMIT)
    }

    private fun advanceMarkedThenCommit(host: ApplicationHost) {
        val view = viewA ?: return
        val window = idA ?: return
        if (framesInPhase == 1) {
            directSetMarkedText(view, "xy", selectedLocation = 1L, selectedLength = 0L)
            return
        }
        if (framesInPhase == 2) {
            // One drain turn has passed, so a wrongly emitted marked-text Text would be visible.
            val markedRange = directMarkedRange(view)
            val selectedRange = directSelectedRange(view)
            val ok = textsFor(window).isEmpty() &&
                directHasMarkedText(view) &&
                markedRange.first == 0L && markedRange.second == 2L &&
                selectedRange.first == 1L && selectedRange.second == 0L
            if (!ok) {
                abort(
                    host,
                    "marked text emits no Text and reports coherent ranges",
                    "marked=$markedRange selected=$selectedRange texts=${textsFor(window)} hasMarked=${directHasMarkedText(view)}",
                )
                return
            }
            log.verify("marked text emits no Text and reports coherent ranges", true)
            directInsertText(view, "z")
            return
        }
        if (!settled(host, "marked then insert commits exactly once and clears marked", textsFor(window).isNotEmpty())) return
        val texts = textsFor(window)
        val markedRange = directMarkedRange(view)
        val ok = texts == listOf(WindowEvent.Text("z")) &&
            !directHasMarkedText(view) &&
            markedRange.first == NOT_FOUND_LOCATION
        if (!ok) {
            abort(host, "marked then insert commits exactly once and clears marked", "texts=$texts marked=$markedRange")
            return
        }
        log.verify("marked then insert commits exactly once and clears marked", true)
        beginPhase(TextPhase.ABI_CHECKS)
    }

    private fun advanceAbiChecks(host: ApplicationHost) {
        val view = viewA ?: return
        if (framesInPhase == 1) {
            directSetMarkedText(view, "abc", selectedLocation = 0L, selectedLength = 0L)
            return
        }
        if (framesInPhase == 2) {
            runComposingAbiChecks(host, view)
            if (phase == TextPhase.DONE) return
            directUnmarkText(view)
            return
        }
        if (framesInPhase == 3) {
            runIdleAbiChecks(host, view)
            if (phase == TextPhase.DONE) return
            // A direct doCommandBySelector: outside any interpretation frame must commit nothing.
            directDoCommand(view, "insertNewline:")
            return
        }
        // One drain turn after the direct command: any wrongly emitted Text is now visible.
        val ok = textsFor(idA).isEmpty()
        if (!ok) {
            abort(host, "a direct insertNewline: command outside interpretation emits no Text", "texts=${textsFor(idA)}")
            return
        }
        log.verify("a direct insertNewline: command outside interpretation emits no Text", true)
        beginPhase(TextPhase.POSTED_ASCII)
    }

    private fun runComposingAbiChecks(host: ApplicationHost, view: NSView) {
        Arena.ofConfined().use { arena ->
            val outRange = NSRange.allocateArray(1L, arena)
            val substring = directAttributedSubstring(view, 1L, 2L, outRange)
            val actual = outRange.pointed(0L)
            val substringOk = substring != MemorySegment.NULL &&
                actual.location == 1L && actual.length == 2L
            // The trampoline's callback pool already drained when the direct call returned; an
            // explicit extra pool drain must not invalidate the returned value.
            autoreleasePool { }
            val survives = substring != MemorySegment.NULL &&
                NSAttributedString(substring).stringAsString() == "bc"
            val attributes = directValidAttributes(view)
            autoreleasePool { }
            val attributesOk = attributes != MemorySegment.NULL && NSArray(attributes).count() == 0L
            val rectOut = NSRange.allocateArray(1L, arena)
            val rect = directFirstRect(view, 0L, 2L, rectOut)
            val rectActual = rectOut.pointed(0L)
            val rectOk = (rect.size.width > 0.0 || rect.size.height > 0.0) &&
                rectActual.location == 0L && rectActual.length == 2L
            val booleanOk = directHasMarkedText(view)
            val nullOut = callAttributedSubstringWithNullOutRange(view, 0L, 2L)
            val nullOutOk = nullOut != MemorySegment.NULL
            val ok = substringOk && survives && attributesOk && rectOk && booleanOk && nullOutOk
            val label = "range, struct, Boolean and NULL-out-range ABI answers are coherent"
            if (!ok) {
                abort(
                    host,
                    label,
                    "substringOk=$substringOk survives=$survives attributesOk=$attributesOk rectOk=$rectOk " +
                        "booleanOk=$booleanOk nullOutOk=$nullOutOk",
                )
                return
            }
            log.verify(label, true)
            log.verify("returned attributed string and attributes survive the callback pool", survives && attributesOk)
        }
    }

    private fun runIdleAbiChecks(host: ApplicationHost, view: NSView) {
        Arena.ofConfined().use { arena ->
            val outRange = NSRange.allocateArray(1L, arena)
            val idleSubstring = directAttributedSubstring(view, 0L, 1L, outRange)
            val idleSubstringActual = outRange.pointed(0L)
            val rectOut = NSRange.allocateArray(1L, arena)
            val idleRect = directFirstRect(view, 0L, 1L, rectOut)
            val idleActual = rectOut.pointed(0L)
            val nullOut = callAttributedSubstringWithNullOutRange(view, 0L, 1L)
            // characterIndexForPoint: is explicitly not hit-tested, so it answers NSNotFound rather
            // than a fabricated index such as zero; a NULL substring carries the NSNotFound actual
            // range for the same reason.
            val indexOk = directCharacterIndex(view, NSPoint(5.0, 5.0)) == NOT_FOUND_LOCATION
            val ok = idleSubstring == MemorySegment.NULL &&
                idleSubstringActual.location == NOT_FOUND_LOCATION &&
                !directHasMarkedText(view) &&
                idleRect.size.width == 0.0 && idleRect.size.height == 0.0 &&
                idleActual.location == NOT_FOUND_LOCATION &&
                nullOut == MemorySegment.NULL &&
                indexOk
            val label = "idle answers are NULL, zero-rect/not-found and command-safe"
            if (!ok) {
                abort(
                    host,
                    label,
                    "substring=$idleSubstring substringActual=${idleSubstringActual.location} " +
                        "rect=${idleRect.size.width}x${idleRect.size.height} " +
                        "actual=${idleActual.location} nullOut=$nullOut indexOk=$indexOk",
                )
                return
            }
            log.verify(label, true)
        }
    }

    private fun advancePostedAscii(host: ApplicationHost) {
        val window = idA ?: return
        if (framesInPhase == 1) {
            postKeyEvent(NSEventType.NSEventTypeKeyDown, numberA, "a", KEY_A)
            return
        }
        if (!settled(host, "posted ASCII produces Key then Text under the correct WindowId", textsFor(window).isNotEmpty())) return
        val events = eventsFor(window)
        val texts = events.filterIsInstance<WindowEvent.Text>()
        val keys = events.filterIsInstance<WindowEvent.Key>()
        val keyThenText = keys.isNotEmpty() && texts.isNotEmpty() &&
            events.indexOf(keys.first()) < events.indexOf(texts.first())
        val ok = texts == listOf(WindowEvent.Text("a")) && keys.size == 1 && keyThenText &&
            eventsSinceBaseline().none { it.first == idB }
        if (!ok) {
            abort(host, "posted ASCII produces Key then Text under the correct WindowId", "events=$events")
            return
        }
        log.verify("posted ASCII produces Key then Text under the correct WindowId", true)
        log.verify("posted ASCII produces nothing on the other window", true)
        postKeyEvent(NSEventType.NSEventTypeKeyUp, numberA, "a", KEY_A)
        beginPhase(TextPhase.TWO_WINDOW_ROUTING)
    }

    private fun advanceTwoWindowRouting(host: ApplicationHost) {
        val a = idA ?: return
        val b = idB ?: return
        val nativeBWindow = nativeB ?: return
        if (framesInPhase == 1) {
            // Let the keyUp drain, then move focus to window B.
            nativeBWindow.makeKeyAndOrderFront(MemorySegment.NULL)
            return
        }
        if (framesInPhase == 2) {
            postKeyEvent(NSEventType.NSEventTypeKeyDown, numberB, "b", KEY_B)
            return
        }
        if (!settled(host, "two-window routing keeps posted Text under the focused WindowId", textsFor(b).isNotEmpty())) return
        val eventsB = eventsFor(b)
        val ok = textsFor(b) == listOf(WindowEvent.Text("b")) &&
            eventsB.filterIsInstance<WindowEvent.Key>().size == 1 &&
            textsFor(a).isEmpty()
        if (!ok) {
            abort(host, "two-window routing keeps posted Text under the focused WindowId", "eventsB=$eventsB textsA=${textsFor(a)}")
            return
        }
        log.verify("two-window routing keeps posted Text under the focused WindowId", true)
        // Window A resigned key, so its late direct callbacks must now be rejected by the guard,
        // while the focused window B still accepts direct commits.
        directInsertText(viewA ?: return, "late")
        directInsertText(viewB ?: return, "c")
        beginPhase(TextPhase.FOCUS_LOSS_CANCELLATION)
    }

    private fun advanceFocusLossCancellation(host: ApplicationHost) {
        val a = idA ?: return
        val b = idB ?: return
        val nativeAWindow = nativeA ?: return
        val nativeBWindow = nativeB ?: return
        val viewAWindow = viewA ?: return
        when (framesInPhase) {
            1 -> {
                // One drain turn after the direct commits of the previous phase.
                val ok = textsFor(a).isEmpty() && textsFor(b) == listOf(WindowEvent.Text("c"))
                if (!ok) {
                    abort(
                        host,
                        "an unfocused window rejects late direct commits while the focused one accepts",
                        "textsA=${textsFor(a)} textsB=${textsFor(b)}",
                    )
                    return
                }
                log.verify("an unfocused window rejects late direct commits while the focused one accepts", true)
                nativeAWindow.makeKeyAndOrderFront(MemorySegment.NULL)
            }
            2 -> directSetMarkedText(viewAWindow, "q", selectedLocation = 1L, selectedLength = 0L)
            3 -> {
                val ok = textsFor(a).isEmpty() && directHasMarkedText(viewAWindow)
                if (!ok) {
                    abort(host, "marked text on the re-focused window emits no Text", "texts=${textsFor(a)}")
                    return
                }
                log.verify("marked text on the re-focused window emits no Text", true)
                // Steal focus: A resigns key, which must cancel the composition without a commit.
                nativeBWindow.makeKeyAndOrderFront(MemorySegment.NULL)
            }
            4 -> {
                val ok = textsFor(a).isEmpty() && !directHasMarkedText(viewAWindow)
                if (!ok) {
                    abort(
                        host,
                        "focus loss cancels composition without a stale commit",
                        "texts=${textsFor(a)} hasMarked=${directHasMarkedText(viewAWindow)}",
                    )
                    return
                }
                log.verify("focus loss cancels composition without a stale commit", true)
                // Regain focus: nothing may be replayed.
                nativeAWindow.makeKeyAndOrderFront(MemorySegment.NULL)
            }
            else -> {
                if (framesInPhase < 5 + SETTLE_FRAMES) return
                val ok = textsFor(a).isEmpty()
                if (!ok) {
                    abort(host, "focus regain does not replay the cancelled composition", "texts=${textsFor(a)}")
                    return
                }
                log.verify("focus regain does not replay the cancelled composition", true)
                beginPhase(TextPhase.POSTED_RETURN)
            }
        }
    }

    private fun advancePostedReturn(host: ApplicationHost) {
        val a = idA ?: return
        if (framesInPhase == 1) {
            postKeyEvent(NSEventType.NSEventTypeKeyDown, numberA, "\r", KEY_RETURN)
            return
        }
        val texts = textsFor(a)
        if (texts.isEmpty()) {
            if (timedOut()) {
                // Empirical probe result: AppKit interpreted Return without any insertText: commit
                // (only doCommandBySelector:insertNewline: arrived), so no newline Text exists yet.
                abort(
                    host,
                    "posted Return produces exactly one newline Text",
                    "no Text within timeout; events=${eventsFor(a)} - AppKit sent no insertText: for Return",
                )
            }
            return
        }
        if (metFrame < 0) metFrame = framesInPhase
        if (framesInPhase < metFrame + SETTLE_FRAMES) return
        val events = eventsFor(a)
        val ok = texts.size == 1 && (texts[0].text == "\n" || texts[0].text == "\r")
        if (!ok) {
            abort(host, "posted Return produces exactly one newline Text", "events=$events")
            return
        }
        log.verify("posted Return produces exactly one newline Text", true, "events=$events")
        beginPhase(TextPhase.DONE)
        host.exit()
    }

    private fun postKeyEvent(type: NSEventType, windowNumber: Long, characters: String, keyCode: Short) {
        autoreleasePool {
            val event = NSEvent.keyEventWithType_location_modifierFlags_timestamp_windowNumber_context_characters_charactersIgnoringModifiers_isARepeat_keyCode(
                type = type,
                location = NSPoint(EVENT_X, EVENT_Y),
                flags = NO_MODIFIERS,
                time = 0.0,
                wNum = windowNumber,
                unusedPassNil = MemorySegment.NULL,
                keys = characters,
                ukeys = characters,
                flag = false,
                code = keyCode,
            )
            check(event != MemorySegment.NULL) { "AppKit could not create key event $type" }
            NSApplication(NSApplication.sharedApplication()).postEvent_atStart(event, false)
        }
    }

    private fun directInsertText(view: NSView, text: String) {
        autoreleasePool {
            Arena.ofConfined().use { arena ->
                NSTextView(view.ptr).insertText_replacementRange(
                    ObjCRuntime.newNSString(arena, text),
                    NSRange(0L, 0L),
                )
            }
        }
    }

    private fun directInsertAttributedText(view: NSView, text: String) {
        autoreleasePool {
            Arena.ofConfined().use { arena ->
                val allocated = ObjCRuntime.msgSend(
                    ValueLayout.ADDRESS,
                    ObjCRuntime.getClass("NSAttributedString"),
                    ObjCRuntime.sel("alloc"),
                ) as MemorySegment
                check(allocated != MemorySegment.NULL) { "NSAttributedString alloc returned nil" }
                val attributed = NSAttributedString(allocated)
                    .initWithString(ObjCRuntime.newNSString(arena, text))
                check(attributed != MemorySegment.NULL) { "NSAttributedString initWithString: returned nil" }
                NSTextView(view.ptr).insertText_replacementRange(attributed, NSRange(0L, 0L))
            }
        }
    }

    private fun directSetMarkedText(
        view: NSView,
        text: String,
        selectedLocation: Long,
        selectedLength: Long,
    ) {
        autoreleasePool {
            Arena.ofConfined().use { arena ->
                NSTextView(view.ptr).setMarkedText_selectedRange_replacementRange(
                    ObjCRuntime.newNSString(arena, text),
                    NSRange(selectedLocation, selectedLength),
                    NSRange(0L, 0L),
                )
            }
        }
    }

    private fun directHasMarkedText(view: NSView): Boolean = NSTextView(view.ptr).hasMarkedText()

    private fun directMarkedRange(view: NSView): Pair<Long, Long> {
        val range = NSTextView(view.ptr).markedRange()
        return range.location to range.length
    }

    private fun directSelectedRange(view: NSView): Pair<Long, Long> {
        val range = NSInputManager(view.ptr).selectedRange()
        return range.location to range.length
    }

    private fun directAttributedSubstring(
        view: NSView,
        location: Long,
        length: Long,
        outRange: NSRangePointer,
    ): MemorySegment = NSTextView(view.ptr)
        .attributedSubstringForProposedRange_actualRange(NSRange(location, length), outRange)

    private fun directFirstRect(
        view: NSView,
        location: Long,
        length: Long,
        outRange: NSRangePointer,
    ): NSRect = NSTextView(view.ptr)
        .firstRectForCharacterRange_actualRange(NSRange(location, length), outRange)

    private fun directValidAttributes(view: NSView): MemorySegment =
        NSTextView(view.ptr).validAttributesForMarkedText()

    private fun directCharacterIndex(view: NSView, point: NSPoint): Long =
        NSTextView(view.ptr).characterIndexForPoint(point)

    private fun directUnmarkText(view: NSView) {
        NSTextView(view.ptr).unmarkText()
    }

    private fun directDoCommand(view: NSView, selectorName: String) {
        NSTextView(view.ptr).doCommandBySelector(ObjCRuntime.sel(selectorName))
    }

    /**
     * Calls `attributedSubstringForProposedRange:actualRange:` with a literal NULL out-range
     * pointer through a raw FFM downcall, which the public kffi caller extensions cannot express.
     * The resolved bridge guards the NULL write, so the call must return the value without crashing.
     */
    private fun callAttributedSubstringWithNullOutRange(
        view: NSView,
        location: Long,
        length: Long,
    ): MemorySegment {
        val rangeLayout = MemoryLayout.structLayout(
            ValueLayout.JAVA_LONG.withName("location"),
            ValueLayout.JAVA_LONG.withName("length"),
        )
        val descriptor = FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            rangeLayout,
            ValueLayout.ADDRESS,
        )
        val handle = Linker.nativeLinker()
            .downcallHandle(ObjCRuntime.objcMsgSendAddr, descriptor)
        return Arena.ofConfined().use { arena ->
            val range = arena.allocate(rangeLayout)
            range.set(ValueLayout.JAVA_LONG, 0L, location)
            range.set(ValueLayout.JAVA_LONG, 8L, length)
            handle.invokeWithArguments(
                view.ptr,
                ObjCRuntime.sel("attributedSubstringForProposedRange:actualRange:"),
                range,
                MemorySegment.NULL,
            ) as MemorySegment
        }
    }

    private fun nativeWindowsByTitle(): Map<String, NSWindow> = autoreleasePool {
        val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
        buildMap {
            for (index in 0L until windows.count()) {
                val window = NSWindow(windows.objectAtIndex(index))
                put(window.titleAsString(), window)
            }
        }
    }
}

private val TEXT_INPUT_SELECTORS = listOf(
    "insertText:replacementRange:",
    "doCommandBySelector:",
    "setMarkedText:selectedRange:replacementRange:",
    "unmarkText",
    "selectedRange",
    "markedRange",
    "hasMarkedText",
    "attributedSubstringForProposedRange:actualRange:",
    "validAttributesForMarkedText",
    "firstRectForCharacterRange:actualRange:",
    "characterIndexForPoint:",
)

private const val TITLE_A = "kadre text input A"
private const val TITLE_B = "kadre text input B"
private const val KEY_A: Short = 0x00
private const val KEY_B: Short = 0x0B
private const val KEY_RETURN: Short = 0x24
private const val NOT_FOUND_LOCATION: Long = Long.MAX_VALUE
private const val EVENT_X: Double = 40.0
private const val EVENT_Y: Double = 40.0
private const val PHASE_TIMEOUT_NANOS: Long = 5_000_000_000L
private const val SETTLE_FRAMES: Int = 2
private val NO_MODIFIERS = NSEventModifierFlags(0L)
