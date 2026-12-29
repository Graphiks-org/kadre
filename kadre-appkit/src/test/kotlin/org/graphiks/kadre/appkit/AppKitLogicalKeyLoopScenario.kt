@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.Key
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.postEvent_atStart

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("${if (ok) "PASS" else "FAIL"}  $label$suffix")
}

fun main() {
    lateinit var application: LogicalKeyLoopApplication
    val closeJournal = mutableListOf<String>()
    val us = FakeLoopLayout("US", 'a') { id ->
        closeJournal += "$id:${application.windowClosed}"
    }
    val french = FakeLoopLayout("French", 'q') { id ->
        closeJournal += "$id:${application.windowClosed}"
    }
    val source = FakeLoopLayoutSource(
        sourceId = "US",
        layouts = mapOf("US" to us, "French" to french),
    )
    application = LogicalKeyLoopApplication(source, closeJournal)
    val loop = AppKitEventLoop(
        pointerNative = CoreGraphicsPointerNative,
        eventMask = NSEventMask.NSEventMaskAny,
        preStartHook = {},
        gamepadFactory = NoAppKitGamepadFactory,
        logicalLayoutSource = source,
    )
    val failure = try {
        loop.runBlocking(application)
        null
    } catch (error: Throwable) {
        error
    } finally {
        loop.close()
    }

    verify("loop scenario does not throw", failure == null, failure?.toString() ?: "null")
    application.verifyResult()
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private enum class LogicalKeyLoopPhase {
    MAPPING,
    FIRST_KEY,
    SECOND_KEY,
    DONE,
}

private class LogicalKeyLoopApplication(
    private val source: FakeLoopLayoutSource,
    private val closeJournal: List<String>,
) : Application {
    private var window: AppKitWindow? = null
    private var windowNumber = 0L
    private var surfaceCreated = false
    private var phase = LogicalKeyLoopPhase.MAPPING
    private var phaseDeadline = 0L
    private val keys = mutableListOf<WindowEvent.Key>()
    var exitCalls = 0
        private set

    val windowClosed: Boolean get() = window?.isClosed == true

    override fun onStart(host: ApplicationHost) {
        host.controlFlow = ControlFlow.Poll
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre logical keyboard loop scenario",
                size = LogicalSize(320.0, 240.0),
                visible = true,
            ),
        )
        val created = result.getOrNull()
        verify("loop scenario window creation succeeds", created != null, result.toString())
        if (created == null) {
            phase = LogicalKeyLoopPhase.DONE
            host.exit()
            return
        }
        window = created as? AppKitWindow
        phaseDeadline = deadline()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (window != windowIdOrNull()) return
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Created) surfaceCreated = true
        if (event is WindowEvent.Key && event.physical == PhysicalKey.Named(Scancode.A)) {
            keys += event
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        when (phase) {
            LogicalKeyLoopPhase.MAPPING -> advanceMapping(host)
            LogicalKeyLoopPhase.FIRST_KEY -> advanceFirstKey(host)
            LogicalKeyLoopPhase.SECOND_KEY -> advanceSecondKey(host)
            LogicalKeyLoopPhase.DONE -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        exitCalls++
    }

    fun verifyResult() {
        val states = keys.map { it.state }
        val physicalStable = keys.all { it.physical == PhysicalKey.Named(Scancode.A) }
        verify(
            "real loop delivers four physical A transitions",
            keys.size == 4 && physicalStable && states == listOf(
                ButtonState.PRESSED,
                ButtonState.RELEASED,
                ButtonState.PRESSED,
                ButtonState.RELEASED,
            ),
            "keys=$keys",
        )
        verify(
            "first layout logical value reaches the real event loop",
            keys.take(2).map { it.logical } == listOf(Key.Character('a'), Key.Character('a')),
            "first=${keys.take(2).map { it.logical }}",
        )
        verify(
            "source switch is picked up on the next turn",
            keys.drop(2).map { it.logical } == listOf(Key.Character('q'), Key.Character('q')) &&
                source.sourceIdReads == 2 && source.openCount == 2,
            "second=${keys.drop(2).map { it.logical }} sourceIdReads=${source.sourceIdReads} " +
                "openCount=${source.openCount}",
        )
        verify(
            "layout close follows window teardown",
            closeJournal == listOf("US:false", "French:true"),
            "closeJournal=$closeJournal",
        )
        verify("event loop exits once", exitCalls == 1, "exitCalls=$exitCalls")
    }

    private fun advanceMapping(host: ApplicationHost) {
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
        val number = native?.windowNumber() ?: 0L
        if (surfaceCreated && native?.isVisible() == true && native.isKeyWindow() && number != 0L) {
            windowNumber = number
            postAKeyEvents()
            phase = LogicalKeyLoopPhase.FIRST_KEY
            phaseDeadline = deadline()
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            verify(
                "loop scenario window becomes key",
                false,
                "created=$surfaceCreated visible=${native?.isVisible()} key=${native?.isKeyWindow()} number=$number",
            )
            phase = LogicalKeyLoopPhase.DONE
            host.exit()
        }
    }

    private fun advanceFirstKey(host: ApplicationHost) {
        if (keys.size >= 2) {
            source.sourceId = "French"
            // Deliberately keep characters="a": logical q must come from the fake layout, not NSEvent.
            postAKeyEvents()
            phase = LogicalKeyLoopPhase.SECOND_KEY
            phaseDeadline = deadline()
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            verify("first key round trip arrives", false, "keys=$keys")
            phase = LogicalKeyLoopPhase.DONE
            host.exit()
        }
    }

    private fun advanceSecondKey(host: ApplicationHost) {
        if (keys.size >= 4) {
            phase = LogicalKeyLoopPhase.DONE
            host.exit()
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            verify("second key round trip arrives", false, "keys=$keys")
            phase = LogicalKeyLoopPhase.DONE
            host.exit()
        }
    }

    private fun postAKeyEvents() {
        val application = NSApplication(NSApplication.sharedApplication())
        postKeyEvent(application, NSEventType.NSEventTypeKeyDown, windowNumber)
        postKeyEvent(application, NSEventType.NSEventTypeKeyUp, windowNumber)
    }

    private fun windowIdOrNull(): WindowId? = window?.id

    private fun deadline(): Long = System.nanoTime() + PHASE_TIMEOUT_NANOS

    private companion object {
        const val PHASE_TIMEOUT_NANOS: Long = 5_000_000_000L
    }
}

private class FakeLoopLayoutSource(
    var sourceId: String,
    private val layouts: Map<String, FakeLoopLayout>,
) : AppKitLogicalLayoutSource {
    var sourceIdReads = 0
    var openCount = 0

    override fun currentSourceId(): String {
        sourceIdReads++
        return sourceId
    }

    override fun openCurrentLayout(): AppKitLogicalLayout {
        openCount++
        return layouts.getValue(sourceId)
    }

    override fun keyboardType(): UInt = 40u
}

private class FakeLoopLayout(
    private val id: String,
    private val character: Char,
    private val onClose: (String) -> Unit,
) : AppKitLogicalLayout {
    override fun translate(request: AppKitLogicalTranslationRequest): AppKitLogicalTranslationResult =
        AppKitLogicalTranslationResult(
            status = 0,
            text = character.toString(),
            deadKeyActive = false,
        )

    override fun close() {
        onClose(id)
    }
}

private fun postKeyEvent(
    application: NSApplication,
    type: NSEventType,
    windowNumber: Long,
) {
    autoreleasePool {
        val event = NSEvent.keyEventWithType_location_modifierFlags_timestamp_windowNumber_context_characters_charactersIgnoringModifiers_isARepeat_keyCode(
            type = type,
            location = NSPoint(20.0, 20.0),
            flags = NSEventModifierFlags(0L),
            time = 0.0,
            wNum = windowNumber,
            unusedPassNil = MemorySegment.NULL,
            keys = "a",
            ukeys = "a",
            flag = false,
            code = 0x00,
        )
        check(event != MemorySegment.NULL) { "AppKit could not create key event $type" }
        application.postEvent_atStart(event, false)
    }
}
