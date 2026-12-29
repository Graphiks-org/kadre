@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGDisplayCopyDisplayMode
import org.graphiks.kffi.objc.CGDisplayModeGetPixelHeight
import org.graphiks.kffi.objc.CGDisplayModeGetPixelWidth
import org.graphiks.kffi.objc.CGDisplayModeRelease
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventCreate
import org.graphiks.kffi.objc.CGEventGetLocationTyped
import org.graphiks.kffi.objc.CGMomentumScrollPhase
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGScrollEventUnit
import org.graphiks.kffi.objc.CGScrollPhase
import org.graphiks.kffi.objc.CGWarpMouseCursorPosition
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRunningApplication
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowDidEnterFullScreenNotification
import org.graphiks.kffi.objc.NSWindowDidExitFullScreenNotification
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitScrollWheelEvent
import org.graphiks.kffi.objc.appkit.postScrollWheelEvent
import org.graphiks.kffi.objc.managed.observe
import org.graphiks.kffi.objc.postEvent_atStart

/** Run one native scenario per process, on AppKit's required first thread. */
fun main(args: Array<String>) {
    val scenario = args.firstOrNull().orEmpty()
    val timeoutSeconds = SCENARIO_TIMEOUTS[scenario]
    if (timeoutSeconds == null) {
        System.err.println("FAIL expected args[0] to be one of ${SCENARIO_TIMEOUTS.keys}, got '$scenario'")
        exitProcess(2)
    }

    val log = ScenarioLog()
    val completed = AtomicBoolean(false)
    val watchdog = startWatchdog(scenario, timeoutSeconds, log, completed)
    try {
        when (scenario) {
            "activation" -> runActivation(log)
            "wake" -> runWake(log)
            "input" -> runInput(log)
            "input-burst" -> runInputBurst(log)
            "fullscreen" -> runFullscreen(log)
            "fullscreen-rapid" -> runFullscreenRapid(log)
            "thread-title" -> runThreadTitle(log)
            "display-modes" -> runDisplayModes(log)
            "visibility-policy" -> runVisibilityPolicy(log)
        }
    } catch (error: Throwable) {
        log.verify(
            "scenario completes without throwing",
            false,
            "${error::class.qualifiedName}: ${error.message}",
        )
        error.printStackTrace()
    } finally {
        completed.set(true)
        watchdog.interrupt()
    }
    log.finish()
}

private val SCENARIO_TIMEOUTS = mapOf(
    "activation" to 10L,
    "wake" to 10L,
    "input" to 30L,
    "input-burst" to 15L,
    "fullscreen" to 35L,
    "fullscreen-rapid" to 25L,
    "thread-title" to 15L,
    "display-modes" to 10L,
    "visibility-policy" to 15L,
)

private class ScenarioLog {
    private val failures = AtomicInteger(0)

    @Volatile
    private var cleanup: (() -> Unit)? = null

    fun onFinish(cleanup: () -> Unit) {
        this.cleanup = cleanup
    }

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures.incrementAndGet()
        val status = if (ok) "PASS" else "FAIL"
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("$status  $label$suffix")
    }

    fun finish(): Nothing {
        try {
            cleanup?.invoke()
        } catch (_: Throwable) {
            // Cleanup is best-effort and must not hide the scenario's actual result.
        }
        val count = failures.get()
        println(if (count == 0) "RESULT ok" else "RESULT fail ($count assertion(s))")
        System.out.flush()
        exitProcess(if (count == 0) 0 else 1)
    }
}

private fun startWatchdog(
    scenario: String,
    timeoutSeconds: Long,
    log: ScenarioLog,
    completed: AtomicBoolean,
): Thread = Thread {
    try {
        Thread.sleep(timeoutSeconds * MILLIS_PER_SECOND)
    } catch (_: InterruptedException) {
        return@Thread
    }
    if (!completed.get()) {
        log.verify("$scenario outer ${timeoutSeconds}s failure deadline", false, "scenario is still running")
        log.finish()
    }
}.apply {
    name = "appkit-$scenario-watchdog"
    isDaemon = true
    start()
}

private fun runActivation(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    val applicationActive = NSApplication(NSApplication.sharedApplication()).isActive()
                    val runningApplicationActive =
                        NSRunningApplication(NSRunningApplication.currentApplication()).isActive()
                    log.verify(
                        "NSApplication.sharedApplication().isActive() is true",
                        applicationActive,
                        "actual=$applicationActive",
                    )
                    log.verify(
                        "NSRunningApplication.currentApplication().isActive() is true",
                        runningApplicationActive,
                        "actual=$runningApplicationActive",
                    )
                    host.exit()
                }
            },
        )
    } finally {
        loop.close()
    }
}

private fun runDisplayModes(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    try {
                        verifyDisplayModes(host, log)
                    } finally {
                        host.exit()
                    }
                }
            },
        )
    } finally {
        loop.close()
    }
}

private fun verifyDisplayModes(host: ApplicationHost, log: ScenarioLog) {
    // Deliberately independent from the production availability helper: a shared gate bug must not
    // make the scenario expect the empty legacy answer on a macOS 26+ host.
    val version = System.getProperty("os.version").orEmpty()
    val majorVersion = version.substringBefore('.').toIntOrNull()
    log.verify(
        "display modes scenario reads the macOS version",
        majorVersion != null,
        "os.version=$version",
    )
    if (majorVersion == null) return

    val topology = host.displays()
    log.verify("display modes have an AppKit topology", topology != null)
    if (topology == null) return
    val monitors = topology.monitors()
    log.verify(
        "display modes have at least one monitor",
        monitors.isNotEmpty(),
        "monitors=${monitors.map { it.name }}",
    )
    val primary = topology.primary
    log.verify("display modes have a primary monitor", primary != null)
    if (primary == null) return

    if (majorVersion >= 26) {
        val modes = primary.videoModes()
        val current = primary.currentVideoMode()
        val expectedCurrentSize = readPrimaryCurrentPixelSize()
        val invalidSizes = modes.filter { it.size.width <= 0 || it.size.height <= 0 }
        log.verify(
            "display modes are non-empty on macOS 26+",
            modes.isNotEmpty(),
            "primary=${primary.name} modeCount=${modes.size}",
        )
        log.verify(
            "display mode sizes are positive physical pixels",
            modes.isNotEmpty() && invalidSizes.isEmpty(),
            "invalid=$invalidSizes",
        )
        log.verify(
            "display modes include a current mode on macOS 26+",
            current != null,
            "current=$current",
        )
        log.verify(
            "display modes give the current mode a positive physical size",
            current?.size?.let { it.width > 0 && it.height > 0 } == true,
            "current=$current",
        )
        log.verify(
            "display modes use CoreGraphics pixel dimensions",
            current?.size == expectedCurrentSize,
            "expected=$expectedCurrentSize current=$current monitor=${primary.sizePx}",
        )
        log.verify(
            "display modes contain the current mode",
            current != null && modes.contains(current),
            "current=$current modeCount=${modes.size}",
        )
    } else {
        val modes = monitors.map { it.videoModes() }
        val current = monitors.map { it.currentVideoMode() }
        log.verify(
            "display modes are empty before macOS 26",
            modes.all { it.isEmpty() },
            "modeCounts=${modes.map { it.size }}",
        )
        log.verify(
            "display modes have no current mode before macOS 26",
            current.all { it == null },
            "current=$current",
        )
    }
}

/** Independent native oracle. The caller must establish macOS 26 before reading the display ID. */
private fun readPrimaryCurrentPixelSize(): PhysicalSize {
    val displayId = autoreleasePool {
        val screens = NSArray(NSScreen.screens())
        check(screens.count() > 0L) { "AppKit reported no primary screen" }
        NSScreen(screens.objectAtIndex(0L)).CGDirectDisplayID()
    }
    val mode = CGDisplayCopyDisplayMode(displayId)
    check(mode.address() != 0L) { "CGDisplayCopyDisplayMode returned null for display $displayId" }
    try {
        return PhysicalSize(
            Math.toIntExact(CGDisplayModeGetPixelWidth(mode)),
            Math.toIntExact(CGDisplayModeGetPixelHeight(mode)),
        )
    } finally {
        CGDisplayModeRelease(mode)
    }
}

private fun runWake(log: ScenarioLog) {
    AppKitApplication.ensureLaunched()
    val pump = AppKitEventPump()
    val wakeThreadRan = AtomicBoolean(false)
    try {
        val application = NSApplication(NSApplication.sharedApplication())
        val mask = NSEventMask.NSEventMaskApplicationDefined
        pump.pump(0.0, mask)
        postForeignApplicationDefinedEvent(application)

        val startedAt = System.nanoTime()
        Thread {
            Thread.sleep(WAKE_DELAY_MILLIS)
            wakeThreadRan.set(true)
            pump.wakeUp()
        }.apply {
            name = "appkit-wake-signal"
            isDaemon = true
            start()
        }

        // A foreign application-defined event is already queued. Only our dedicated payload may
        // satisfy the scenario, not the fact that some application-defined event arrived.
        val deadline = startedAt + (WAKE_PUMP_TIMEOUT_SECONDS * NANOS_PER_SECOND).toLong()
        var result = AppKitPumpResult.TIMEOUT
        while (true) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) break
            result = pump.pump(remainingNanos.toDouble() / NANOS_PER_SECOND.toDouble(), mask)
            if (result == AppKitPumpResult.WAKE) break
        }
        val elapsedMillis = (System.nanoTime() - startedAt) / NANOS_PER_MILLI
        log.verify(
            "the pump reports the dedicated wake event",
            result == AppKitPumpResult.WAKE,
            "result=$result elapsed=${elapsedMillis}ms",
        )
        log.verify(
            "the wake arrives at least 600ms after the second thread starts",
            elapsedMillis >= MIN_WAKE_ELAPSED_MILLIS,
            "elapsed=${elapsedMillis}ms",
        )
        log.verify(
            "the daemon wake thread ran before the pump returned",
            wakeThreadRan.get(),
            "wakeThreadRan=${wakeThreadRan.get()}",
        )
    } finally {
        pump.close()
    }
}

private fun postForeignApplicationDefinedEvent(application: NSApplication) {
    autoreleasePool {
        val event = NSEvent.otherEventWithType_location_modifierFlags_timestamp_windowNumber_context_subtype_data1_data2(
            type = NSEventType.NSEventTypeApplicationDefined,
            location = NSPoint(0.0, 0.0),
            flags = NO_MODIFIERS,
            time = 0.0,
            wNum = 0L,
            unusedPassNil = MemorySegment.NULL,
            subtype = 0,
            d1 = 0L,
            d2 = 0L,
        )
        check(event != MemorySegment.NULL) { "AppKit could not create the foreign event" }
        application.postEvent_atStart(event, false)
    }
}

private fun runInput(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(InputApplication(log))
    } finally {
        loop.close()
    }
}

private enum class InputPhase {
    MAPPING,
    POINTER_ENTER,
    INPUT_EVENTS,
    POINTER_EXIT,
    PERFORM_CLOSE,
    COMMAND_CLOSE,
    APPLICATION_TERMINATE,
    DONE,
}

private class InputApplication(
    private val log: ScenarioLog,
) : Application {
    private val events = mutableListOf<WindowEvent>()
    private var host: ApplicationHost? = null
    private var window: Window? = null
    private var nativeWindow: NSWindow? = null
    private var windowNumber = 0L
    private var surfaceCreated = false
    private var phase = InputPhase.MAPPING
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var closeBaseline = 0

    @Volatile
    private var originalCursor: CGPoint? = null
    private var cursorTargets: CursorTargets? = null
    private var pointerEntryBaseline = 0
    private var pointerExitBaseline = 0
    private var inputPosted = false

    init {
        log.onFinish(::restoreCursor)
    }

    override fun onStart(host: ApplicationHost) {
        this.host = host
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre native input scenario",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
            ),
        )
        val created = result.getOrNull()
        log.verify("input window creation succeeds", created != null, result.toString())
        if (created == null) {
            phase = InputPhase.DONE
            host.exit()
            return
        }
        window = created
        beginPhase(InputPhase.MAPPING, MAPPING_TIMEOUT_SECONDS)
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += event
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Created) {
            surfaceCreated = true
        }
    }

    override fun onExit(host: ApplicationHost) {
        restoreCursor()
    }

    private fun restoreCursor() {
        val point = synchronized(this) {
            originalCursor?.also { originalCursor = null }
        } ?: return
        try {
            warpCursor(point)
        } catch (_: IllegalStateException) {
            // Restoring the user's cursor is best-effort; the scenario result is already fixed.
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == InputPhase.DONE) return
        pace(host)
        when (phase) {
            InputPhase.MAPPING -> advanceMapping(host)
            InputPhase.POINTER_ENTER -> advancePointerEnter()
            InputPhase.INPUT_EVENTS -> advanceInputEvents()
            InputPhase.POINTER_EXIT -> advancePointerExit()
            InputPhase.PERFORM_CLOSE -> advancePerformClose()
            InputPhase.COMMAND_CLOSE -> advanceCommandClose(host)
            InputPhase.APPLICATION_TERMINATE -> advanceApplicationTerminate(host)
            InputPhase.DONE -> Unit
        }
    }

    private fun advanceMapping(host: ApplicationHost) {
        val native = onlyNativeWindow()
        val number = native?.windowNumber() ?: 0L
        val visible = native?.isVisible() == true
        if (surfaceCreated && visible && number != 0L) {
            nativeWindow = native
            windowNumber = number
            log.verify("input window maps within ${MAPPING_TIMEOUT_SECONDS}s", true, "windowNumber=$number")
            originalCursor = currentCursorPosition()
            cursorTargets = computeCursorTargets(native)
            pointerEntryBaseline = pointerEntryCount()
            pointerExitBaseline = pointerExitCount()
            warpCursor(requireNotNull(cursorTargets).outside)
            beginPhase(InputPhase.POINTER_ENTER, INPUT_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "input window maps within ${MAPPING_TIMEOUT_SECONDS}s",
                false,
                "created=$surfaceCreated visible=$visible windowNumber=$number",
            )
            phase = InputPhase.DONE
            host.exit()
        }
    }

    private fun advancePointerEnter() {
        if (!inputPosted && System.nanoTime() - phaseStartedAt >= CURSOR_SETTLE_NANOS) {
            warpCursor(requireNotNull(cursorTargets).inside)
            postInputEvents(NSApplication(NSApplication.sharedApplication()), windowNumber)
            inputPosted = true
        }
        if (inputPosted && pointerEntryCount() > pointerEntryBaseline) {
            beginPhase(InputPhase.INPUT_EVENTS, INPUT_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            verifyInputEvents()
            log.finish()
        }
    }

    private fun advanceInputEvents() {
        if (!allInputEventsArrived() && System.nanoTime() < phaseDeadline) return
        verifyInputEvents()
        if (nativeWindow == null) {
            log.verify("performClose has a live native window", false)
            log.finish()
        }
        pointerExitBaseline = pointerExitCount()
        warpCursor(requireNotNull(cursorTargets).outside)
        beginPhase(InputPhase.POINTER_EXIT, PERFORM_CLOSE_TIMEOUT_SECONDS)
    }

    private fun advancePointerExit() {
        val exitDelivered = pointerExitCount() > pointerExitBaseline
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (exitDelivered && withinDeadline) {
            log.verify("pointer exit is delivered", true)
            beginPerformClose()
            return
        }
        if (!withinDeadline) {
            log.verify("pointer exit is delivered", false, "events=$events")
            log.finish()
        }
    }

    private fun beginPerformClose() {
        closeBaseline = closeRequestCount()
        beginPhase(InputPhase.PERFORM_CLOSE, PERFORM_CLOSE_TIMEOUT_SECONDS)
        requireNotNull(nativeWindow).performClose(MemorySegment.NULL)
    }

    private fun advancePerformClose() {
        val closeDelivered = closeRequestCount() > closeBaseline
        val windowOpen = windowRemainsOpen()
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (closeDelivered && windowOpen && withinDeadline) {
            log.verify(
                "performClose delivers CloseRequested within ${PERFORM_CLOSE_TIMEOUT_SECONDS}s",
                true,
            )
            log.verify("performClose keeps the window open", true)
            postCommandQ()
            return
        }
        if (!windowOpen || !withinDeadline) {
            log.verify(
                "performClose delivers CloseRequested within ${PERFORM_CLOSE_TIMEOUT_SECONDS}s",
                closeDelivered && withinDeadline,
                "closeDelivered=$closeDelivered withinDeadline=$withinDeadline",
            )
            log.verify("performClose keeps the window open", windowOpen, "windowOpen=$windowOpen")
            // A native close invalidates later event-routing assumptions. Do not post Command+Q or
            // make any more AppKit calls after this guard fails.
            log.finish()
        }
    }

    private fun postCommandQ() {
        closeBaseline = closeRequestCount()
        beginPhase(InputPhase.COMMAND_CLOSE, COMMAND_CLOSE_TIMEOUT_SECONDS)
        postKeyEvent(
            application = NSApplication(NSApplication.sharedApplication()),
            type = NSEventType.NSEventTypeKeyDown,
            windowNumber = windowNumber,
            characters = "q",
            keyCode = COMMAND_Q_KEY_CODE,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
    }

    private fun advanceCommandClose(host: ApplicationHost) {
        val closeDelivered = closeRequestCount() > closeBaseline
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (closeDelivered && withinDeadline) {
            log.verify("Command+Q delivers CloseRequested without process termination", true)
            closeBaseline = closeRequestCount()
            beginPhase(InputPhase.APPLICATION_TERMINATE, COMMAND_CLOSE_TIMEOUT_SECONDS)
            NSApplication(NSApplication.sharedApplication()).terminate(MemorySegment.NULL)
            return
        }
        if (!withinDeadline) {
            log.verify(
                "Command+Q delivers CloseRequested without process termination",
                false,
                "closeDelivered=$closeDelivered events=$events",
            )
            phase = InputPhase.DONE
            host.exit()
        }
    }

    private fun allInputEventsArrived(): Boolean =
        hasPhysicalA(ButtonState.PRESSED) &&
            hasPhysicalA(ButtonState.RELEASED) &&
            hasLeftButton(ButtonState.PRESSED) &&
            hasLeftButton(ButtonState.RELEASED) &&
            events.any { it is WindowEvent.PointerMoved } &&
            pointerEntryCount() > pointerEntryBaseline &&
            events.any { it is WindowEvent.Scroll } &&
            events.any { it == WindowEvent.Focused(true) }

    private fun verifyInputEvents() {
        verifyEvent("physical A is pressed", hasPhysicalA(ButtonState.PRESSED))
        verifyEvent("physical A is released", hasPhysicalA(ButtonState.RELEASED))
        verifyEvent("left pointer button is pressed", hasLeftButton(ButtonState.PRESSED))
        verifyEvent("left pointer button is released", hasLeftButton(ButtonState.RELEASED))
        verifyEvent("pointer movement is delivered", events.any { it is WindowEvent.PointerMoved })
        verifyEvent("pointer entry is delivered", pointerEntryCount() > pointerEntryBaseline)
        verifyEvent("scroll is delivered", events.any { it is WindowEvent.Scroll })
        verifyEvent("Focused(true) is delivered", events.any { it == WindowEvent.Focused(true) })
    }

    private fun verifyEvent(label: String, ok: Boolean) {
        log.verify(label, ok, if (ok) "" else "events=$events")
    }

    private fun hasPhysicalA(state: ButtonState): Boolean = events.any { event ->
        (event as? WindowEvent.Key)?.let { key ->
            key.physical == PhysicalKey.Named(Scancode.A) && key.state == state
        } == true
    }

    private fun hasLeftButton(state: ButtonState): Boolean = events.any { event ->
        (event as? WindowEvent.PointerButton)?.let { button ->
            button.button == MouseButton.LEFT && button.state == state
        } == true
    }

    private fun closeRequestCount(): Int = events.count { it == WindowEvent.CloseRequested }

    private fun pointerEntryCount(): Int = events.count { it == WindowEvent.PointerEntered(true) }

    private fun pointerExitCount(): Int = events.count { it == WindowEvent.PointerEntered(false) }

    private fun windowRemainsOpen(): Boolean {
        val currentWindow = window ?: return false
        val currentHost = host ?: return false
        return currentHost.window(currentWindow.id) === currentWindow &&
            currentWindow.surface.current != null &&
            nativeWindow?.isVisible() == true
    }

    private fun advanceApplicationTerminate(host: ApplicationHost) {
        val closeDelivered = closeRequestCount() > closeBaseline
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (closeDelivered && withinDeadline) {
            log.verify("NSApplication.terminate is cancelled and delivers CloseRequested", true)
            phase = InputPhase.DONE
            host.exit()
            return
        }
        if (!withinDeadline) {
            log.verify(
                "NSApplication.terminate is cancelled and delivers CloseRequested",
                false,
                "closeDelivered=$closeDelivered events=$events",
            )
            phase = InputPhase.DONE
            host.exit()
        }
    }

    private fun beginPhase(next: InputPhase, timeoutSeconds: Long) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + timeoutSeconds * NANOS_PER_SECOND
    }

    private companion object {
        const val MAPPING_TIMEOUT_SECONDS: Long = 5L
        const val INPUT_TIMEOUT_SECONDS: Long = 5L
        const val PERFORM_CLOSE_TIMEOUT_SECONDS: Long = 4L
        const val COMMAND_CLOSE_TIMEOUT_SECONDS: Long = 5L
        const val COMMAND_Q_KEY_CODE: Short = 12
        const val CURSOR_SETTLE_NANOS: Long = 100_000_000L
    }
}

private fun postInputEvents(application: NSApplication, windowNumber: Long) {
    postKeyEvent(application, NSEventType.NSEventTypeKeyDown, windowNumber, "a", A_KEY_CODE)
    postKeyEvent(application, NSEventType.NSEventTypeKeyUp, windowNumber, "a", A_KEY_CODE)
    postMouseEvent(
        application,
        NSEventType.NSEventTypeLeftMouseDown,
        windowNumber,
        clickCount = 1L,
        pressure = 1.0f,
    )
    postMouseEvent(
        application,
        NSEventType.NSEventTypeLeftMouseUp,
        windowNumber,
        clickCount = 1L,
        pressure = 0.0f,
    )
    postMouseEvent(
        application,
        NSEventType.NSEventTypeMouseMoved,
        windowNumber,
        clickCount = 0L,
        pressure = 0.0f,
    )
    // kffi creates this through CoreGraphics; its NSEvent windowNumber is expected to be zero.
    // The cursor was warped inside the content view immediately before posting this event.
    application.postScrollWheelEvent(
        AppKitScrollWheelEvent(
            unit = CGScrollEventUnit.kCGScrollEventUnitLine,
            deltaX = 1.0,
            deltaY = 2.0,
            phase = CGScrollPhase.kCGScrollPhaseEnded,
            momentumPhase = CGMomentumScrollPhase.kCGMomentumScrollPhaseNone,
            isContinuous = false,
        ),
    )
}

private fun postKeyEvent(
    application: NSApplication,
    type: NSEventType,
    windowNumber: Long,
    characters: String,
    keyCode: Short,
    modifiers: NSEventModifierFlags = NO_MODIFIERS,
) {
    autoreleasePool {
        val event = NSEvent.keyEventWithType_location_modifierFlags_timestamp_windowNumber_context_characters_charactersIgnoringModifiers_isARepeat_keyCode(
            type = type,
            location = NSPoint(EVENT_X, EVENT_Y),
            flags = modifiers,
            time = 0.0,
            wNum = windowNumber,
            unusedPassNil = MemorySegment.NULL,
            keys = characters,
            ukeys = characters,
            flag = false,
            code = keyCode,
        )
        check(event != MemorySegment.NULL) { "AppKit could not create key event $type" }
        application.postEvent_atStart(event, false)
    }
}

private fun postMouseEvent(
    application: NSApplication,
    type: NSEventType,
    windowNumber: Long,
    clickCount: Long,
    pressure: Float,
    location: NSPoint = NSPoint(EVENT_X, EVENT_Y),
) {
    autoreleasePool {
        val event = NSEvent.mouseEventWithType_location_modifierFlags_timestamp_windowNumber_context_eventNumber_clickCount_pressure(
            type = type,
            location = location,
            flags = NO_MODIFIERS,
            time = 0.0,
            wNum = windowNumber,
            unusedPassNil = MemorySegment.NULL,
            eNum = 0L,
            cNum = clickCount,
            pressure = pressure,
        )
        check(event != MemorySegment.NULL) { "AppKit could not create mouse event $type" }
        application.postEvent_atStart(event, false)
    }
}

private data class CursorTargets(
    val inside: CGPoint,
    val outside: CGPoint,
)

/** Real cursor targets produce tracking events owned by the view's actual NSTrackingArea. */
private fun computeCursorTargets(window: NSWindow): CursorTargets = autoreleasePool {
    val view = NSView(window.contentView())
    val bounds = view.bounds()
    val centerX = bounds.origin.x + bounds.size.width / 2.0
    val centerY = bounds.origin.y + bounds.size.height / 2.0
    val centerInWindow = view.convertPoint_toView(NSPoint(centerX, centerY), MemorySegment.NULL)
    val centerOnScreen = window.convertPointToScreen(centerInWindow)
    val screens = NSArray(NSScreen.screens())
    check(screens.count() > 0L) { "AppKit reported no screen" }
    val primaryFrame = NSScreen(screens.objectAtIndex(0L)).frame()

    // Stay outside the whole NSWindow frame: its title bar is non-client space and does not forward
    // the mouse move that would make the content view's tracking area emit an exit.
    val frame = window.frame()
    val frameCenterX = frame.origin.x + frame.size.width / 2.0
    val frameCenterY = frame.origin.y + frame.size.height / 2.0
    val minX = primaryFrame.origin.x
    val maxX = minX + primaryFrame.size.width
    val minY = primaryFrame.origin.y
    val maxY = minY + primaryFrame.size.height
    val right = frame.origin.x + frame.size.width + CURSOR_OUTSIDE_OFFSET
    val left = frame.origin.x - CURSOR_OUTSIDE_OFFSET
    val above = frame.origin.y + frame.size.height + CURSOR_OUTSIDE_OFFSET
    val below = frame.origin.y - CURSOR_OUTSIDE_OFFSET
    val outsideOnScreen = when {
        right <= maxX -> NSPoint(right, frameCenterY)
        left >= minX -> NSPoint(left, frameCenterY)
        above <= maxY -> NSPoint(frameCenterX, above)
        else -> {
            check(below >= minY) { "the input scenario needs screen space outside its window" }
            NSPoint(frameCenterX, below)
        }
    }

    // AppKit uses a bottom-left global origin; CoreGraphics uses the main display's top-left one.
    fun toCoreGraphics(point: NSPoint): CGPoint = CGPoint(
        point.x - primaryFrame.origin.x,
        primaryFrame.origin.y + primaryFrame.size.height - point.y,
    )

    CursorTargets(
        inside = toCoreGraphics(centerOnScreen),
        outside = toCoreGraphics(outsideOnScreen),
    )
}

private fun currentCursorPosition(): CGPoint {
    val event = CGEventCreate(MemorySegment.NULL)
    check(event != MemorySegment.NULL) { "CoreGraphics could not snapshot the cursor position" }
    try {
        Arena.ofConfined().use { arena ->
            val location = CGEventGetLocationTyped(arena, event)
            return CGPoint(location.x, location.y)
        }
    } finally {
        CFRelease(event)
    }
}

private fun warpCursor(point: CGPoint) {
    val error = CGWarpMouseCursorPosition(point)
    check(error == CGError.kCGErrorSuccess) { "CGWarpMouseCursorPosition failed: $error" }
}

private fun runFullscreen(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(FullscreenApplication(log))
    } finally {
        loop.close()
    }
}

private enum class FullscreenPhase {
    MAPPING,
    ENTERING,
    EXITING,
    DONE,
}

private class FullscreenApplication(
    private val log: ScenarioLog,
) : Application {
    private var window: Window? = null
    private var nativeWindow: NSWindow? = null
    private var surfaceCreated = false
    private var phase = FullscreenPhase.MAPPING
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private val observations = mutableListOf<AutoCloseable>()
    private var enterNotifications = 0
    private var exitNotifications = 0

    override fun onStart(host: ApplicationHost) {
        val invisibleAtCreation = host.createWindow(
            WindowAttributes(
                title = "kadre invisible fullscreen creation",
                visible = false,
                fullscreen = FullscreenMode.Borderless,
            ),
        )
        val refusedAtCreation = invisibleAtCreation is RequestResult.Failure &&
            invisibleAtCreation.error is RequestError.Invalid
        log.verify(
            "creating an invisible window directly fullscreen reports Invalid",
            refusedAtCreation,
            invisibleAtCreation.toString(),
        )
        if (!refusedAtCreation) log.finish()

        val result = host.createWindow(
            WindowAttributes(
                title = "kadre native fullscreen scenario",
                size = LogicalSize(640.0, 480.0),
                visible = false,
                resizable = false,
            ),
        )
        val created = result.getOrNull()
        log.verify("fullscreen window creation succeeds", created != null, result.toString())
        if (created == null) {
            phase = FullscreenPhase.DONE
            host.exit()
            return
        }
        window = created
        val chrome = requireNotNull(created.chrome)
        chrome.resizable = true
        val invisibleRequest = chrome.setFullscreen(FullscreenMode.Borderless)
        val refusedInvisible = invisibleRequest is RequestResult.Failure &&
            invisibleRequest.error is RequestError.Invalid
        log.verify(
            "requesting fullscreen while the window is invisible reports Invalid",
            refusedInvisible,
            invisibleRequest.toString(),
        )
        if (!refusedInvisible) log.finish()

        chrome.visible = true
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        observations += center.observe(name = NSWindowDidEnterFullScreenNotification) {
            enterNotifications++
        }
        observations += center.observe(name = NSWindowDidExitFullScreenNotification) {
            exitNotifications++
        }
        beginPhase(FullscreenPhase.MAPPING, MAPPING_TIMEOUT_SECONDS)
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Created) {
            surfaceCreated = true
        }
    }

    override fun onExit(host: ApplicationHost) {
        observations.forEach { observation -> observation.close() }
        observations.clear()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == FullscreenPhase.DONE) return
        pace(host)
        when (phase) {
            FullscreenPhase.MAPPING -> advanceMapping(host)
            FullscreenPhase.ENTERING -> advanceEntering(host)
            FullscreenPhase.EXITING -> advanceExiting(host)
            FullscreenPhase.DONE -> Unit
        }
    }

    private fun advanceMapping(host: ApplicationHost) {
        val native = onlyNativeWindow()
        val number = native?.windowNumber() ?: 0L
        val visible = native?.isVisible() == true
        if (surfaceCreated && visible && number != 0L) {
            nativeWindow = native
            log.verify("fullscreen window maps within ${MAPPING_TIMEOUT_SECONDS}s", true)
            val chrome = requireNotNull(window?.chrome)
            chrome.resizable = true
            val fullScreenPrimary =
                NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
            log.verify(
                "making the window resizable enables the fullscreen collection behavior",
                (native.collectionBehavior().rawValue and fullScreenPrimary) != 0L,
                "collection=${native.collectionBehavior().rawValue}",
            )
            val result = chrome.setFullscreen(FullscreenMode.Borderless)
            val accepted = result is RequestResult.Success
            log.verify("enter fullscreen request succeeds", accepted, result.toString())
            if (!accepted) {
                phase = FullscreenPhase.DONE
                host.exit()
                return
            }
            beginPhase(FullscreenPhase.ENTERING, FULLSCREEN_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "fullscreen window maps within ${MAPPING_TIMEOUT_SECONDS}s",
                false,
                "created=$surfaceCreated visible=$visible windowNumber=$number",
            )
            phase = FullscreenPhase.DONE
            host.exit()
        }
    }

    private fun advanceEntering(host: ApplicationHost) {
        val native = requireNotNull(nativeWindow)
        val maskEntered = native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val transitioned = maskEntered && enterNotifications > 0
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (transitioned && withinDeadline) {
            log.verify(
                "fullscreen enter notification and mask arrive within ${FULLSCREEN_TIMEOUT_SECONDS}s",
                true,
                "elapsed=${elapsedMillis()}ms notifications=$enterNotifications",
            )
            val chrome = requireNotNull(window?.chrome)
            chrome.resizable = false
            chrome.decorations = false
            val fullScreenPrimary =
                NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
            val maskDuring = native.styleMask()
            val collectionDuring = native.collectionBehavior().rawValue
            val preserved = maskDuring.contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen) &&
                (collectionDuring and fullScreenPrimary) != 0L
            log.verify(
                "chrome changes during fullscreen preserve the native transition",
                preserved,
                "mask=${maskDuring.rawValue} collection=$collectionDuring",
            )
            if (!preserved) log.finish()

            val result = chrome.setFullscreen(null)
            val accepted = result is RequestResult.Success
            log.verify("leave fullscreen request succeeds", accepted, result.toString())
            if (!accepted) {
                phase = FullscreenPhase.DONE
                host.exit()
                return
            }
            beginPhase(FullscreenPhase.EXITING, FULLSCREEN_TIMEOUT_SECONDS)
            return
        }
        if (!withinDeadline) {
            log.verify(
                "fullscreen enter notification and mask arrive within ${FULLSCREEN_TIMEOUT_SECONDS}s",
                false,
                "elapsed=${elapsedMillis()}ms enterNotifications=$enterNotifications " +
                    "mask=${native.styleMask().rawValue} collection=${native.collectionBehavior().rawValue}",
            )
            phase = FullscreenPhase.DONE
            host.exit()
        }
    }

    private fun advanceExiting(host: ApplicationHost) {
        val native = requireNotNull(nativeWindow)
        val cleared = !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val transitioned = cleared && exitNotifications > 0
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (transitioned && withinDeadline) {
            log.verify(
                "fullscreen exit notification and mask clearance arrive within ${FULLSCREEN_TIMEOUT_SECONDS}s",
                true,
                "elapsed=${elapsedMillis()}ms notifications=$exitNotifications",
            )
            val fullScreenPrimary =
                NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
            val style = native.styleMask()
            val collection = native.collectionBehavior().rawValue
            log.verify(
                "deferred chrome changes apply after fullscreen exit",
                !style.contains(NSWindowStyleMask.NSWindowStyleMaskResizable) &&
                    !style.contains(NSWindowStyleMask.NSWindowStyleMaskTitled) &&
                    (collection and fullScreenPrimary) == 0L,
                "mask=${style.rawValue} collection=$collection",
            )
            phase = FullscreenPhase.DONE
            host.exit()
            return
        }
        if (!withinDeadline) {
            log.verify(
                "fullscreen exit notification and mask clearance arrive within ${FULLSCREEN_TIMEOUT_SECONDS}s",
                false,
                "elapsed=${elapsedMillis()}ms exitNotifications=$exitNotifications " +
                    "mask=${native.styleMask().rawValue} collection=${native.collectionBehavior().rawValue}",
            )
            phase = FullscreenPhase.DONE
            host.exit()
        }
    }

    private fun beginPhase(next: FullscreenPhase, timeoutSeconds: Long) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + timeoutSeconds * NANOS_PER_SECOND
    }

    private fun elapsedMillis(): Long = (System.nanoTime() - phaseStartedAt) / NANOS_PER_MILLI

    private companion object {
        const val MAPPING_TIMEOUT_SECONDS: Long = 5L
        const val FULLSCREEN_TIMEOUT_SECONDS: Long = 10L
    }
}

private fun runInputBurst(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(InputBurstApplication(log))
    } finally {
        loop.close()
    }
}

private class InputBurstApplication(
    private val log: ScenarioLog,
) : Application {
    private var surfaceCreated = false
    private var finished = false
    private var deadline = 0L

    override fun onStart(host: ApplicationHost) {
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre input burst scenario",
                size = LogicalSize(640.0, 480.0),
                visible = true,
            ),
        )
        val created = result.getOrNull()
        log.verify("input burst window creation succeeds", created != null, result.toString())
        if (created == null) {
            finished = true
            host.exit()
            return
        }
        deadline = System.nanoTime() + 10L * NANOS_PER_SECOND
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Created) {
            surfaceCreated = true
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) return
        pace(host)
        val native = onlyNativeWindow()
        val number = native?.windowNumber() ?: 0L
        if (surfaceCreated && native?.isVisible() == true && number != 0L) {
            log.verify("input burst window maps before its deadline", true, "windowNumber=$number")
            finished = true
            runNativeBurst(host, native, number)
            return
        }
        if (System.nanoTime() >= deadline) {
            log.verify(
                "input burst window maps before its deadline",
                false,
                "created=$surfaceCreated visible=${native?.isVisible()} windowNumber=$number",
            )
            finished = true
            host.exit()
        }
    }

    /**
     * Feeds real factory NSEvents straight into a test-owned [AppKitWindowInput] on the main
     * thread. Nothing is posted to NSApplication and this queue is registered with no view, so
     * real hardware input and AppKit delivery-turn spanning cannot reach it. The assertions
     * cover replace-tail coalescing within one input-queue drain, not across delivery turns.
     */
    private fun runNativeBurst(host: ApplicationHost, native: NSWindow, windowNumber: Long) {
        val testInput = AppKitWindowInput()
        try {
            val contentView = NSView(native.contentView())
            val scale = native.backingScaleFactor().coerceAtLeast(1.0)
            val bounds = contentView.bounds()
            log.verify(
                "input burst content view has non-zero bounds",
                bounds.size.width > 0.0 && bounds.size.height > 0.0,
                "bounds=$bounds scale=$scale",
            )
            feedBurst(testInput, contentView, scale, windowNumber, firstIndex = 0)
            val firstExpected = expectedBurstPosition(contentView, scale, BURST_EVENT_COUNT - 1)
            verifyDrainedBurst(testInput, firstExpected, "first")

            feedBurst(testInput, contentView, scale, windowNumber, firstIndex = BURST_EVENT_COUNT)
            val secondExpected =
                expectedBurstPosition(contentView, scale, 2 * BURST_EVENT_COUNT - 1)
            log.verify(
                "the two bursts expect distinct latest positions",
                firstExpected != secondExpected,
                "first=$firstExpected second=$secondExpected",
            )
            verifyDrainedBurst(testInput, secondExpected, "second")
        } finally {
            testInput.close()
        }
        host.exit()
    }

    private fun feedBurst(
        testInput: AppKitWindowInput,
        contentView: NSView,
        scale: Double,
        windowNumber: Long,
        firstIndex: Int,
    ) {
        for (index in firstIndex until firstIndex + BURST_EVENT_COUNT) {
            autoreleasePool {
                val event = NSEvent.mouseEventWithType_location_modifierFlags_timestamp_windowNumber_context_eventNumber_clickCount_pressure(
                    type = NSEventType.NSEventTypeMouseMoved,
                    location = burstLocation(index),
                    flags = NO_MODIFIERS,
                    time = 0.0,
                    wNum = windowNumber,
                    unusedPassNil = MemorySegment.NULL,
                    eNum = 0L,
                    cNum = 0L,
                    pressure = 0.0f,
                )
                check(event != MemorySegment.NULL) {
                    "AppKit could not create burst move event $index"
                }
                testInput.onEvent(NSEvent(event), contentView, scale)
            }
        }
    }

    private fun verifyDrainedBurst(
        testInput: AppKitWindowInput,
        expected: PhysicalPosition,
        label: String,
    ) {
        val drained = testInput.drain()
        val moves = drained.filterIsInstance<WindowEvent.PointerMoved>()
        log.verify(
            "$label burst coalesces $BURST_EVENT_COUNT native moves into one PointerMoved " +
                "within a single input-queue drain",
            drained.size == 1 && moves.size == 1,
            "drained=$drained",
        )
        log.verify(
            "$label burst drains the latest position",
            moves.size == 1 && moves[0].position == expected,
            "expected=$expected actual=${moves.singleOrNull()?.position}",
        )
    }
}

private fun runThreadTitle(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(ThreadTitleApplication(log))
    } finally {
        loop.close()
    }
}

private class ThreadTitleApplication(
    private val log: ScenarioLog,
) : Application {
    override fun onStart(host: ApplicationHost) {
        val result = host.createWindow(
            WindowAttributes(
                title = "title-0",
                size = LogicalSize(640.0, 480.0),
                visible = true,
            ),
        )
        val created = result.getOrNull()
        log.verify("thread/title window creation succeeds", created != null, result.toString())
        if (created == null) {
            host.exit()
            return
        }
        val native = onlyNativeWindow()
        if (native == null) {
            log.verify("thread/title scenario has one native window", false)
            host.exit()
            return
        }
        val chrome = requireNotNull(created.chrome)
        log.verify(
            "the creation title round-trips natively",
            autoreleasePool { native.titleAsString() } == "title-0",
            autoreleasePool { native.titleAsString() },
        )

        var roundTrip = true
        for (index in 1..64) {
            val title = "title-$index-€"
            chrome.title = title
            val actual = autoreleasePool { native.titleAsString() }
            if (actual != title) {
                roundTrip = false
                log.verify("distinct title round-trip at $index", false, "actual=$actual")
                break
            }
        }
        log.verify("64 distinct titles round-trip natively", roundTrip)
        if (!roundTrip) {
            host.exit()
            return
        }

        val creationResult = AtomicReference<RequestResult<Window>?>(null)
        val externalCreationResult = AtomicReference<RequestResult<Window>?>(null)
        val propertyFailure = AtomicReference<Throwable?>(null)
        val functionResult = AtomicReference<RequestResult<Unit>?>(null)
        val thread = Thread {
            creationResult.set(host.createWindow(WindowAttributes()))
            externalCreationResult.set(
                host.createWindow(
                    ExternalSurface.AppKitView(NativeAddress(0x1234L)),
                    WindowAttributes(),
                ),
            )
            propertyFailure.set(runCatching { chrome.title = "off-thread" }.exceptionOrNull())
            functionResult.set(chrome.setMinSize(LogicalSize(100.0, 100.0)))
        }.apply {
            name = "appkit-off-thread-guards"
            isDaemon = true
            start()
        }
        thread.join(THREAD_JOIN_MILLIS)
        log.verify("the off-thread guard caller finishes", !thread.isAlive)
        if (thread.isAlive) {
            host.exit()
            return
        }

        val offThreadCreation = creationResult.get()
        val invalidCreation = offThreadCreation is RequestResult.Failure &&
            offThreadCreation.error is RequestError.Invalid
        log.verify(
            "standard creation off the main thread reports Invalid",
            invalidCreation,
            offThreadCreation.toString(),
        )
        val offThreadExternalCreation = externalCreationResult.get()
        val invalidExternalCreation = offThreadExternalCreation is RequestResult.Failure &&
            offThreadExternalCreation.error is RequestError.Invalid
        log.verify(
            "external-surface creation off the main thread reports Invalid",
            invalidExternalCreation,
            offThreadExternalCreation.toString(),
        )
        log.verify(
            "a chrome property off the main thread throws",
            propertyFailure.get() is IllegalStateException,
            propertyFailure.get()?.toString().orEmpty(),
        )
        val offThreadFunction = functionResult.get()
        val invalidFunction = offThreadFunction is RequestResult.Failure &&
            offThreadFunction.error is RequestError.Invalid
        log.verify(
            "a chrome function off the main thread reports Invalid",
            invalidFunction,
            offThreadFunction.toString(),
        )

        val nextResult = host.createWindow(WindowAttributes(visible = false))
        val nextId = nextResult.getOrNull()?.id
        log.verify(
            "a rejected off-thread creation does not consume a window id",
            nextId == WindowId(2L),
            "expected=${WindowId(2L)} actual=$nextId result=$nextResult",
        )
        host.exit()
    }
}

private fun runFullscreenRapid(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(RapidFullscreenApplication(log))
    } finally {
        loop.close()
    }
}

private class RapidFullscreenApplication(
    private val log: ScenarioLog,
) : Application {
    private var window: Window? = null
    private var nativeWindow: NSWindow? = null
    private var surfaceCreated = false
    private var posted = false
    private var exiting = false
    private var finished = false
    private var deadline = 0L
    private var lastChange = 0L
    private var lastMask = false
    private var lastEnter = 0
    private var lastExit = 0
    private var enterNotifications = 0
    private var exitNotifications = 0
    private var maskEdges = 0
    private val observations = mutableListOf<AutoCloseable>()

    override fun onStart(host: ApplicationHost) {
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre rapid fullscreen scenario",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
            ),
        )
        val created = result.getOrNull()
        log.verify("rapid fullscreen window creation succeeds", created != null, result.toString())
        if (created == null) {
            finished = true
            host.exit()
            return
        }
        window = created
        nativeWindow = onlyNativeWindow()
        if (nativeWindow == null) {
            log.verify("rapid fullscreen starts with one native window", false)
            finished = true
            host.exit()
            return
        }
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        observations += center.observe(name = NSWindowDidEnterFullScreenNotification) {
            enterNotifications++
        }
        observations += center.observe(name = NSWindowDidExitFullScreenNotification) {
            exitNotifications++
        }
        deadline = System.nanoTime() + 20L * NANOS_PER_SECOND
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Created) {
            surfaceCreated = true
        }
    }

    override fun onExit(host: ApplicationHost) {
        observations.forEach { observation -> observation.close() }
        observations.clear()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) return
        pace(host)
        val native = nativeWindow
        if (native == null) {
            log.verify("rapid fullscreen keeps one native window", false)
            finished = true
            host.exit()
            return
        }
        if (!posted) {
            if (surfaceCreated && native.isVisible()) {
                val chrome = requireNotNull(window?.chrome)
                val results = listOf(
                    chrome.setFullscreen(FullscreenMode.Borderless),
                    chrome.setFullscreen(null),
                    chrome.setFullscreen(FullscreenMode.Borderless),
                )
                val accepted = results.all { it is RequestResult.Success<*> }
                log.verify("three rapid fullscreen requests succeed", accepted, results.toString())
                if (!accepted) {
                    finished = true
                    host.exit()
                    return
                }
                posted = true
                lastMask = native.fullScreenMask()
                lastEnter = enterNotifications
                lastExit = exitNotifications
                lastChange = System.nanoTime()
            } else if (System.nanoTime() >= deadline) {
                log.verify("rapid fullscreen window maps before its deadline", false)
                finished = true
                host.exit()
            }
            return
        }

        val mask = native.fullScreenMask()
        val maskChanged = mask != lastMask
        val notificationsChanged = enterNotifications != lastEnter || exitNotifications != lastExit
        if (maskChanged || notificationsChanged) {
            if (maskChanged && !exiting) {
                maskEdges++
                val result = requireNotNull(window?.chrome).setFullscreen(FullscreenMode.Borderless)
                log.verify(
                    "the latest enter intent is reasserted on mask edge $maskEdges",
                    result is RequestResult.Success<*>,
                    result.toString(),
                )
            }
            lastMask = mask
            lastEnter = enterNotifications
            lastExit = exitNotifications
            lastChange = System.nanoTime()
        }

        if (exiting) {
            val quiet = System.nanoTime() - lastChange >= 2L * NANOS_PER_SECOND
            if (!mask && quiet) {
                val style = native.styleMask()
                log.verify(
                    "deferred decorations apply after the rapid fullscreen exit",
                    !style.contains(NSWindowStyleMask.NSWindowStyleMaskTitled),
                    "mask=${style.rawValue}",
                )
                finished = true
                host.exit()
            } else if (System.nanoTime() >= deadline) {
                log.verify(
                    "deferred decorations apply after the rapid fullscreen exit",
                    false,
                    "mask=$mask quiet=$quiet style=${native.styleMask().rawValue}",
                )
                finished = true
                host.exit()
            }
            return
        }

        val quiet = System.nanoTime() - lastChange >= 2L * NANOS_PER_SECOND
        val netNotifications = enterNotifications - exitNotifications
        val expectedNotificationCount =
            (enterNotifications == 2 && exitNotifications == 1) ||
            (enterNotifications == 1 && exitNotifications == 0)
        if (mask && quiet && netNotifications == 1 && expectedNotificationCount) {
            log.verify(
                "rapid fullscreen converges without extra transitions",
                true,
                "enters=$enterNotifications exits=$exitNotifications edges=$maskEdges",
            )
            val chrome = requireNotNull(window?.chrome)
            chrome.decorations = false
            val exitResult = chrome.setFullscreen(null)
            log.verify(
                "the rapid fullscreen exit request succeeds",
                exitResult is RequestResult.Success<*>,
                exitResult.toString(),
            )
            if (exitResult is RequestResult.Failure) {
                finished = true
                host.exit()
                return
            }
            exiting = true
            lastChange = System.nanoTime()
            deadline = lastChange + 10L * NANOS_PER_SECOND
            return
        }
        if (System.nanoTime() >= deadline) {
            log.verify(
                "rapid fullscreen converges without extra transitions",
                false,
                "mask=$mask enters=$enterNotifications exits=$exitNotifications " +
                    "edges=$maskEdges quiet=$quiet",
            )
            finished = true
            host.exit()
        }
    }
}

private fun runVisibilityPolicy(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    try {
                        verifyVisibilityPolicy(host, log)
                    } finally {
                        host.exit()
                    }
                }
            },
        )
    } finally {
        loop.close()
    }
}

private fun verifyVisibilityPolicy(host: ApplicationHost, log: ScenarioLog) {
    val optOutTitle = "kadre visibility policy opt-out"
    val defaultResult = host.createWindow(
        WindowAttributes(
            title = "kadre visibility policy default",
            size = LogicalSize(640.0, 480.0),
            visible = true,
        ),
    )
    val defaultWindow = defaultResult.getOrNull()
    log.verify(
        "default policy window creation succeeds",
        defaultWindow != null,
        defaultResult.toString(),
    )
    if (defaultWindow == null) return
    val defaultNative = onlyNativeWindow()
    log.verify("default policy scenario has one native window", defaultNative != null)
    if (defaultNative == null) return
    log.verify(
        "default policy window is visible at creation",
        defaultNative.isVisible(),
        "isVisible=${defaultNative.isVisible()}",
    )
    log.verify(
        "default policy window is key at creation",
        defaultNative.isKeyWindow(),
        "isKeyWindow=${defaultNative.isKeyWindow()}",
    )
    val defaultChrome = requireNotNull(defaultWindow.chrome)
    defaultChrome.visible = false
    defaultChrome.visible = true
    log.verify(
        "default policy window is visible after a hide/show",
        defaultNative.isVisible(),
        "isVisible=${defaultNative.isVisible()}",
    )
    log.verify(
        "default policy window is key after a hide/show",
        defaultNative.isKeyWindow(),
        "isKeyWindow=${defaultNative.isKeyWindow()}",
    )
    defaultWindow.close()

    val optOutResult = host.createWindow(
        WindowAttributes(
            title = optOutTitle,
            size = LogicalSize(640.0, 480.0),
            visible = true,
            activateOnShow = false,
        ),
    )
    val optOutWindow = optOutResult.getOrNull()
    log.verify(
        "opt-out policy window creation succeeds",
        optOutWindow != null,
        optOutResult.toString(),
    )
    if (optOutWindow == null) return
    // The closed default window can still appear in NSApplication.windows() within the same turn of
    // the loop, so the opt-out window is identified by its title rather than by window count.
    val optOutNative = nativeWindowTitled(optOutTitle)
    log.verify("opt-out policy scenario finds its native window", optOutNative != null)
    if (optOutNative == null) return
    log.verify(
        "opt-out policy window is visible at creation",
        optOutNative.isVisible(),
        "isVisible=${optOutNative.isVisible()}",
    )
    log.verify(
        "opt-out policy window is not key at creation",
        !optOutNative.isKeyWindow(),
        "isKeyWindow=${optOutNative.isKeyWindow()}",
    )
    val optOutChrome = requireNotNull(optOutWindow.chrome)
    optOutChrome.visible = false
    optOutChrome.visible = true
    log.verify(
        "opt-out policy window is visible after a hide/show",
        optOutNative.isVisible(),
        "isVisible=${optOutNative.isVisible()}",
    )
    log.verify(
        "opt-out policy window is not key after a hide/show",
        !optOutNative.isKeyWindow(),
        "isKeyWindow=${optOutNative.isKeyWindow()}",
    )
    optOutWindow.close()
}

/** Finds a live window by title: a closed window can linger in `NSApplication.windows()` for a turn. */
private fun nativeWindowTitled(title: String): NSWindow? {
    val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
    for (index in 0L until windows.count()) {
        val window = NSWindow(windows.objectAtIndex(index))
        if (autoreleasePool { window.titleAsString() } == title) return window
    }
    return null
}

private fun NSWindow.fullScreenMask(): Boolean =
    styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)

private fun burstLocation(index: Int): NSPoint = NSPoint(
    20.0 + (index % 100) * 2.0,
    20.0 + (index / 100) * 2.0,
)

private fun expectedBurstPosition(view: NSView, scale: Double, index: Int): PhysicalPosition {
    val point = view.convertPoint_fromView(burstLocation(index), MemorySegment.NULL)
    val bounds = view.bounds()
    return PhysicalPosition(
        ((point.x - bounds.origin.x) * scale).roundToInt(),
        ((bounds.origin.y + bounds.size.height - point.y) * scale).roundToInt(),
    )
}

private const val BURST_EVENT_COUNT: Int = 256
private const val THREAD_JOIN_MILLIS: Long = 5_000L

private fun onlyNativeWindow(): NSWindow? {
    val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
    if (windows.count() != 1L) return null
    return NSWindow(windows.objectAtIndex(0L))
}

private fun pace(host: ApplicationHost) {
    host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
}

private val NO_MODIFIERS = NSEventModifierFlags(0L)
private val FRAME_PACE = 16.milliseconds
private const val WAKE_DELAY_MILLIS: Long = 700L
private const val MIN_WAKE_ELAPSED_MILLIS: Long = 600L
private const val WAKE_PUMP_TIMEOUT_SECONDS: Double = 5.0
private const val A_KEY_CODE: Short = 0
private const val CURSOR_OUTSIDE_OFFSET: Double = 10.0
private const val EVENT_X: Double = 40.0
private const val EVENT_Y: Double = 40.0
private const val NANOS_PER_MILLI: Long = 1_000_000L
private const val NANOS_PER_SECOND: Long = 1_000_000_000L
private const val MILLIS_PER_SECOND: Long = 1_000L
