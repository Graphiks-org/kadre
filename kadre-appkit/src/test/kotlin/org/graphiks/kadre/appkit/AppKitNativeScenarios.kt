@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.Key
import org.graphiks.kadre.LogicalBounds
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
import org.graphiks.kffi.objc.NSApplicationActivationOptions
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRunningApplication
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSThread
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowDidEnterFullScreenNotification
import org.graphiks.kffi.objc.NSWindowDidExitFullScreenNotification
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.NSWindowTabbingMode
import org.graphiks.kffi.objc.NSWorkspace
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitScrollWheelEvent
import org.graphiks.kffi.objc.appkit.CGListenOnlyEventTap
import org.graphiks.kffi.objc.appkit.EventTapPermissionState
import org.graphiks.kffi.objc.appkit.postScrollWheelEvent
import org.graphiks.kffi.objc.managed.KeyboardInputSources
import org.graphiks.kffi.objc.managed.observe
import org.graphiks.kffi.objc.postEvent_atStart
import java.lang.foreign.ValueLayout
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kffi.objc.CGDisplayBoundsTyped
import org.graphiks.kffi.objc.CGEventCreateMouseEvent
import org.graphiks.kffi.objc.CGEventCreateScrollWheelEvent2
import org.graphiks.kffi.objc.CGEventField
import org.graphiks.kffi.objc.CGEventPost
import org.graphiks.kffi.objc.CGEventSetDoubleValueField
import org.graphiks.kffi.objc.CGEventSetIntegerValueField
import org.graphiks.kffi.objc.CGEventSetLocation
import org.graphiks.kffi.objc.CGEventSourceCreate
import org.graphiks.kffi.objc.CGEventSourceStateID
import org.graphiks.kffi.objc.CGEventTapLocation
import org.graphiks.kffi.objc.CGEventType
import org.graphiks.kffi.objc.CGMainDisplayID
import org.graphiks.kffi.objc.CGMouseButton
import org.graphiks.kffi.objc.NSCursor
import org.graphiks.kffi.objc.NSData
import org.graphiks.kffi.objc.NSImage
import org.graphiks.kffi.objc.NSRect
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.isEqualToData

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
            "active-loop-refusal" -> runActiveLoopRefusal(log)
            "active-loop-nested" -> runActiveLoopNested(log)
            "active-loop-sequential" -> runActiveLoopSequential(log)
            "wake" -> runWake(log)
            "programmatic-create-wait" -> runProgrammaticCreateWait(log)
            "programmatic-create-waituntil" -> runProgrammaticCreateWaitUntil(log)
            "programmatic-wake-wait" -> runProgrammaticWakeWait(log)
            "programmatic-wake-waituntil" -> runProgrammaticWakeWaitUntil(log)
            "programmatic-request-thread" -> runProgrammaticRequestThread(log)
            "wait-no-spin-redraw" -> runWaitNoSpinRedraw(log)
            "waituntil-deadline-wake" -> runWaitUntilDeadlineWake(log)
            "input" -> runInput(log)
            "input-burst" -> runInputBurst(log)
            "pump-burst" -> runPumpBurst(log)
            "fullscreen" -> runFullscreen(log)
            "fullscreen-rapid" -> runFullscreenRapid(log)
            "thread-title" -> runThreadTitle(log)
            "display-modes" -> runDisplayModes(log)
            "visibility-policy" -> runVisibilityPolicy(log)
            "multi-window" -> runMultiWindow(log)
            "multi-window-fullscreen" -> runMultiWindowFullscreen(log)
            "tabbing-policy" -> runTabbingPolicy(log)
            "surface-loss" -> runSurfaceLoss(log)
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
    "active-loop-refusal" to 10L,
    "active-loop-nested" to 10L,
    "active-loop-sequential" to 15L,
    "wake" to 10L,
    "programmatic-create-wait" to 6L,
    "programmatic-create-waituntil" to 8L,
    "programmatic-wake-wait" to 6L,
    "programmatic-wake-waituntil" to 8L,
    "programmatic-request-thread" to 10L,
    "wait-no-spin-redraw" to 10L,
    "waituntil-deadline-wake" to 15L,
    "input" to 30L,
    "input-burst" to 15L,
    "pump-burst" to 40L,
    "fullscreen" to 35L,
    "fullscreen-rapid" to 25L,
    "thread-title" to 15L,
    "display-modes" to 10L,
    "visibility-policy" to 15L,
    "multi-window" to 30L,
    "multi-window-fullscreen" to 35L,
    "tabbing-policy" to 15L,
    "surface-loss" to 60L,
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

private const val ACTIVE_LOOP_GUARD_MESSAGE = "an AppKit event loop is already active in this process"
private const val ACTIVE_LOOP_SEQUENTIAL_FAILURE = "expected active-loop sequential failure"

private fun runActiveLoopRefusal(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val application = activeLoopImmediateExitApplication()
    var manualAcquisitionHeld = false
    try {
        val initiallyLaunched = readAppKitApplicationLaunched()
        log.verify(
            "active-loop-refusal starts with AppKitApplication.launched=false",
            !initiallyLaunched,
            "launched=$initiallyLaunched",
        )
        if (initiallyLaunched) return

        AppKitActiveLoopGuard.acquire()
        manualAcquisitionHeld = true
        val refusal = runCatching { loop.runBlocking(application) }.exceptionOrNull()
        log.verify(
            "active-loop-refusal runBlocking throws the exact guard refusal",
            refusal is IllegalStateException && refusal.message == ACTIVE_LOOP_GUARD_MESSAGE,
            activeLoopOutcome(refusal),
        )
        log.verify(
            "active-loop-refusal delivers zero application callbacks",
            application.callbacks.isEmpty(),
            application.callbackDetail(),
        )
        val launchedAfterRefusal = readAppKitApplicationLaunched()
        log.verify(
            "active-loop-refusal leaves AppKitApplication.launched=false",
            !launchedAfterRefusal,
            "launched=$launchedAfterRefusal",
        )
        val secondAcquire = runCatching { AppKitActiveLoopGuard.acquire() }.exceptionOrNull()
        log.verify(
            "active-loop-refusal does not release the manual owner",
            secondAcquire is IllegalStateException && secondAcquire.message == ACTIVE_LOOP_GUARD_MESSAGE,
            activeLoopOutcome(secondAcquire),
        )
    } finally {
        if (manualAcquisitionHeld) AppKitActiveLoopGuard.release()
        loop.close()
    }
}

private fun runActiveLoopNested(log: ScenarioLog) {
    val outerLoop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val innerLoop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val innerApplication = activeLoopImmediateExitApplication()
    val outerApplication = ActiveLoopRecordingApplication(
        startAction = { outerHost ->
            try {
                val refusal = runCatching { innerLoop.runBlocking(innerApplication) }.exceptionOrNull()
                log.verify(
                    "active-loop-nested inner runBlocking throws the exact guard refusal",
                    refusal is IllegalStateException && refusal.message == ACTIVE_LOOP_GUARD_MESSAGE,
                    activeLoopOutcome(refusal),
                )
                log.verify(
                    "active-loop-nested delivers zero inner application callbacks",
                    innerApplication.callbacks.isEmpty(),
                    innerApplication.callbackDetail(),
                )
            } finally {
                innerLoop.close()
                outerHost.exit()
            }
        },
        aboutToWaitAction = { host -> host.exit() },
    )

    try {
        val outerFailure = runCatching { outerLoop.runBlocking(outerApplication) }.exceptionOrNull()
        log.verify(
            "active-loop-nested outer runBlocking returns after bounded cleanup",
            outerFailure == null,
            activeLoopOutcome(outerFailure),
        )
        log.verify(
            "active-loop-nested outer cleanup records one start/exit pair",
            outerApplication.callbacks == listOf("onStart", "onExit"),
            outerApplication.callbackDetail(),
        )
    } finally {
        innerLoop.close()
        outerLoop.close()
    }
}

private fun runActiveLoopSequential(log: ScenarioLog) {
    val sameLoop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val firstApplication = activeLoopImmediateExitApplication()
    val secondApplication = activeLoopImmediateExitApplication()
    try {
        val firstFailure = runCatching { sameLoop.runBlocking(firstApplication) }.exceptionOrNull()
        val secondFailure = runCatching { sameLoop.runBlocking(secondApplication) }.exceptionOrNull()
        log.verify(
            "active-loop-sequential same loop first normal run returns",
            firstFailure == null,
            activeLoopOutcome(firstFailure),
        )
        log.verify(
            "active-loop-sequential same loop second normal run returns",
            secondFailure == null,
            activeLoopOutcome(secondFailure),
        )
        log.verify(
            "active-loop-sequential same loop records one start/exit pair per run",
            firstApplication.callbacks == listOf("onStart", "onExit") &&
                secondApplication.callbacks == listOf("onStart", "onExit"),
            "first=${firstApplication.callbackDetail()} second=${secondApplication.callbackDetail()}",
        )
    } finally {
        sameLoop.close()
    }

    val throwingLoop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val throwingApplication = ActiveLoopRecordingApplication(
        startAction = { throw ActiveLoopSequentialException(ACTIVE_LOOP_SEQUENTIAL_FAILURE) },
        aboutToWaitAction = { host -> host.exit() },
    )
    try {
        val applicationFailure = runCatching {
            throwingLoop.runBlocking(throwingApplication)
        }.exceptionOrNull()
        log.verify(
            "active-loop-sequential propagates the application exception",
            applicationFailure is ActiveLoopSequentialException &&
                applicationFailure.message == ACTIVE_LOOP_SEQUENTIAL_FAILURE,
            activeLoopOutcome(applicationFailure),
        )
        log.verify(
            "active-loop-sequential exceptional run records one start/exit pair",
            throwingApplication.callbacks == listOf("onStart", "onExit"),
            throwingApplication.callbackDetail(),
        )
    } finally {
        throwingLoop.close()
    }

    val freshLoop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val freshApplication = activeLoopImmediateExitApplication()
    try {
        val freshFailure = runCatching { freshLoop.runBlocking(freshApplication) }.exceptionOrNull()
        log.verify(
            "active-loop-sequential fresh loop after application exception returns",
            freshFailure == null,
            activeLoopOutcome(freshFailure),
        )
        log.verify(
            "active-loop-sequential fresh loop records one start/exit pair",
            freshApplication.callbacks == listOf("onStart", "onExit"),
            freshApplication.callbackDetail(),
        )
    } finally {
        freshLoop.close()
    }
}

private fun activeLoopImmediateExitApplication(): ActiveLoopRecordingApplication =
    ActiveLoopRecordingApplication(
        startAction = { host -> host.exit() },
        aboutToWaitAction = { host -> host.exit() },
    )

private class ActiveLoopRecordingApplication(
    private val startAction: (ApplicationHost) -> Unit,
    private val aboutToWaitAction: (ApplicationHost) -> Unit,
) : Application {
    val callbacks = mutableListOf<String>()

    override fun onStart(host: ApplicationHost) {
        callbacks += "onStart"
        startAction(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        callbacks += "onWindowEvent"
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        callbacks += "onDeviceEvent"
    }

    override fun onAboutToWait(host: ApplicationHost) {
        callbacks += "onAboutToWait"
        aboutToWaitAction(host)
    }

    override fun onSuspended(host: ApplicationHost) {
        callbacks += "onSuspended"
    }

    override fun onResumed(host: ApplicationHost) {
        callbacks += "onResumed"
    }

    override fun onExit(host: ApplicationHost) {
        callbacks += "onExit"
    }
}

private fun ActiveLoopRecordingApplication.callbackDetail(): String =
    "count=${callbacks.size} callbacks=$callbacks"

private fun activeLoopOutcome(failure: Throwable?): String =
    failure?.let { "${it::class.qualifiedName}: ${it.message}" } ?: "returned normally"

/** Accessibility changes only; this helper never writes AppKitApplication.launched. */
private fun readAppKitApplicationLaunched(): Boolean {
    val field = AppKitApplication::class.java.getDeclaredField("launched")
    field.isAccessible = true
    return field.getBoolean(AppKitApplication)
}

private class ActiveLoopSequentialException(message: String) : RuntimeException(message)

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

private fun runProgrammaticCreateWait(log: ScenarioLog) {
    runProgrammaticTemporal(log, ProgrammaticKind.CREATE, waitUntil = false)
}

private fun runProgrammaticCreateWaitUntil(log: ScenarioLog) {
    runProgrammaticTemporal(log, ProgrammaticKind.CREATE, waitUntil = true)
}

private fun runProgrammaticWakeWait(log: ScenarioLog) {
    runProgrammaticTemporal(log, ProgrammaticKind.WAKE, waitUntil = false)
}

private fun runProgrammaticWakeWaitUntil(log: ScenarioLog) {
    runProgrammaticTemporal(log, ProgrammaticKind.WAKE, waitUntil = true)
}

private fun runProgrammaticTemporal(
    log: ScenarioLog,
    kind: ProgrammaticKind,
    waitUntil: Boolean,
) {
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, PROGRAMMATIC_EVENT_MASK)
    try {
        loop.runBlocking(ProgrammaticTemporalApplication(log, kind, waitUntil))
    } finally {
        loop.close()
    }
}

private enum class ProgrammaticKind {
    CREATE,
    WAKE,
}

private enum class ProgrammaticTemporalPhase {
    PREPARE,
    POLL_CREATED,
    CREATE_DELIVERY,
    REQUEST_PREPARE,
    REQUEST_DELIVERY,
}

private class ProgrammaticTemporalApplication(
    private val log: ScenarioLog,
    private val kind: ProgrammaticKind,
    private val waitUntil: Boolean,
) : Application {
    private val scenarioLabel = when (kind) {
        ProgrammaticKind.CREATE -> if (waitUntil) {
            "programmatic-create-waituntil"
        } else {
            "programmatic-create-wait"
        }
        ProgrammaticKind.WAKE -> if (waitUntil) {
            "programmatic-wake-waituntil"
        } else {
            "programmatic-wake-wait"
        }
    }
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nativePump: AppKitEventPump? = null
    private var nativePollCount = 0
    private var phase = ProgrammaticTemporalPhase.PREPARE
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var done = false

    override fun onStart(host: ApplicationHost) {
        nativePump = AppKitEventPump()
        host.controlFlow = ControlFlow.Poll
        beginPhase(ProgrammaticTemporalPhase.PREPARE)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (done) return
        when (phase) {
            ProgrammaticTemporalPhase.PREPARE -> advancePrepare(host)
            ProgrammaticTemporalPhase.POLL_CREATED -> advancePollCreated(host)
            ProgrammaticTemporalPhase.CREATE_DELIVERY -> advanceCreateDelivery(host)
            ProgrammaticTemporalPhase.REQUEST_PREPARE -> advanceRequestPrepare(host)
            ProgrammaticTemporalPhase.REQUEST_DELIVERY -> advanceRequestDelivery(host)
        }
    }

    override fun onExit(host: ApplicationHost) {
        nativePump?.close()
        nativePump = null
    }

    private fun beginPhase(next: ProgrammaticTemporalPhase) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PROGRAMMATIC_PHASE_DEADLINE_NANOS
        nativePollCount = 0
    }

    private fun advancePrepare(host: ApplicationHost) {
        if (!reachMaskedQuiescence("masked quiescence before creation", host)) return
        when (kind) {
            ProgrammaticKind.CREATE -> {
                beginPhase(ProgrammaticTemporalPhase.CREATE_DELIVERY)
                arm(host)
                createAAndB(host)
            }
            ProgrammaticKind.WAKE -> {
                beginPhase(ProgrammaticTemporalPhase.POLL_CREATED)
                createAAndB(host)
            }
        }
    }

    private fun createAAndB(host: ApplicationHost) {
        val a = createWindow(host, "A")
        if (a == null) {
            abort(host)
            return
        }
        windowA = a
        idA = a.id
        val b = createWindow(host, "B")
        if (b == null) {
            abort(host)
            return
        }
        windowB = b
        idB = b.id
    }

    private fun createWindow(host: ApplicationHost, label: String): Window? {
        val result = host.createWindow(programmaticWindowAttributes(label))
        val created = result.getOrNull()
        log.verify("$scenarioLabel $label creation succeeds", created != null, result.toString())
        return created
    }

    private fun reachMaskedQuiescence(label: String, host: ApplicationHost): Boolean {
        val pump = nativePump
        if (pump == null) {
            log.verify("$scenarioLabel $label has a native pump", false)
            abort(host)
            return false
        }
        val result = pump.pump(0.0, PROGRAMMATIC_EVENT_MASK)
        nativePollCount++
        val observedAt = System.nanoTime()
        if (result != AppKitPumpResult.TIMEOUT && observedAt < phaseDeadline) return false
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val quiescent = result == AppKitPumpResult.TIMEOUT && withinDeadline
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " mask=NSEventMaskApplicationDefined result=$result polls=$nativePollCount"
        log.verify("$scenarioLabel $label reaches zero-second TIMEOUT", quiescent, detail)
        if (!quiescent) {
            abort(host)
            return false
        }
        return true
    }

    private fun advancePollCreated(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel Poll setup has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = programmaticCreatedCount(events, a)
        val createdB = programmaticCreatedCount(events, b)
        val arrived = createdA > 0 && createdB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val exact = createdA == 1 && createdB == 1
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " createdA=$createdA createdB=$createdB events=$events"
        log.verify(
            "$scenarioLabel Poll setup Created A/B arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify("$scenarioLabel Poll setup Created A/B occur exactly once", exact, detail)
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        beginPhase(ProgrammaticTemporalPhase.REQUEST_PREPARE)
    }

    private fun advanceCreateDelivery(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel creation delivery has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = programmaticCreatedCount(events, a)
        val createdB = programmaticCreatedCount(events, b)
        val arrived = createdA > 0 && createdB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val exact = createdA == 1 && createdB == 1
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " createdA=$createdA createdB=$createdB events=$events"
        log.verify(
            "$scenarioLabel Created A/B arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify("$scenarioLabel Created A/B occur exactly once", exact, detail)
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        done = true
        host.exit()
    }

    private fun advanceRequestPrepare(host: ApplicationHost) {
        if (!reachMaskedQuiescence("masked quiescence before redraw/close", host)) return
        beginPhase(ProgrammaticTemporalPhase.REQUEST_DELIVERY)
        arm(host)
        issueRequests(host)
    }

    private fun issueRequests(host: ApplicationHost) {
        val a = windowA
        val b = windowB
        if (a == null || b == null) {
            log.verify("$scenarioLabel request phase has open A/B windows", false)
            abort(host)
            return
        }
        a.requestRedraw()
        a.requestRedraw()
        b.requestRedraw()
        b.requestClose()
    }

    private fun advanceRequestDelivery(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel request delivery has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = programmaticCreatedCount(events, a)
        val createdB = programmaticCreatedCount(events, b)
        val redrawA = programmaticRedrawCount(events, a)
        val redrawB = programmaticRedrawCount(events, b)
        val closeA = programmaticCloseCount(events, a)
        val closeB = programmaticCloseCount(events, b)
        val arrived = createdA > 0 && createdB > 0 && redrawA > 0 && redrawB > 0 && closeB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val bOpen = host.window(b) != null
        val exact = createdA == 1 && createdB == 1 &&
            redrawA == 1 && redrawB == 1 && closeA == 0 && closeB == 1 && bOpen
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " createdA=$createdA createdB=$createdB redrawA=$redrawA redrawB=$redrawB" +
            " closeA=$closeA closeB=$closeB bOpen=$bOpen events=$events"
        log.verify(
            "$scenarioLabel programmatic requests arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify(
            "$scenarioLabel Created/redraw/close counts are exact and B remains open",
            exact,
            detail,
        )
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        done = true
        host.exit()
    }

    private fun arm(host: ApplicationHost) {
        host.controlFlow = if (waitUntil) {
            ControlFlow.WaitUntil(host.now() + PROGRAMMATIC_WAKE_HORIZON)
        } else {
            ControlFlow.Wait
        }
    }

    private fun abort(host: ApplicationHost) {
        done = true
        host.exit()
    }
}

private fun runProgrammaticRequestThread(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val wakeSignal = programmaticThreadWakeSignal(loop)
    try {
        loop.runBlocking(ProgrammaticRequestThreadApplication(log, wakeSignal))
    } finally {
        loop.close()
    }
}

private fun programmaticThreadWakeSignal(loop: EventLoop): AtomicBoolean {
    val field = AppKitEventLoop::class.java.getDeclaredField("wakeUpRequested")
    field.isAccessible = true
    return field.get(loop) as AtomicBoolean
}

private class ProgrammaticRequestThreadApplication(
    private val log: ScenarioLog,
    private val wakeSignal: AtomicBoolean,
) : Application {
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowId: WindowId? = null
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var redrawIssued = false
    private var closeIssued = false
    private var done = false

    override fun onStart(host: ApplicationHost) {
        host.controlFlow = ControlFlow.Poll
        val result = host.createWindow(programmaticWindowAttributes("thread"))
        val created = result.getOrNull()
        log.verify("programmatic-request-thread window creation succeeds", created != null, result.toString())
        if (created == null) {
            abort(host)
            return
        }
        windowId = created.id
        if (!verifyOffThreadRejection(host, created)) {
            abort(host)
            return
        }
        val appKitWindow = created as AppKitWindow
        val redrawMutation = appKitWindow.consumeRedrawRequest()
        log.verify(
            "programmatic-request-thread off-thread requestRedraw leaves consumeRedrawRequest false",
            !redrawMutation,
            "consumeRedrawRequest=$redrawMutation",
        )
        if (redrawMutation) {
            abort(host)
            return
        }
        resetPhase()
        wakeSignal.set(false)
        appKitWindow.requestRedraw()
        val redrawWoke = wakeSignal.get()
        log.verify(
            "programmatic-request-thread valid main-thread requestRedraw wakes",
            redrawWoke,
            "wakeUpRequested=$redrawWoke",
        )
        if (!redrawWoke) {
            abort(host)
            return
        }
        redrawIssued = true
    }

    private fun resetPhase() {
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PROGRAMMATIC_PHASE_DEADLINE_NANOS
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (done || !redrawIssued) return
        val id = windowId
        if (id == null) {
            log.verify("programmatic-request-thread delivery phase has a window ID", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val created = programmaticCreatedCount(events, id)
        val redraw = programmaticRedrawCount(events, id)
        val close = programmaticCloseCount(events, id)
        if (!closeIssued) {
            val arrived = created > 0 && redraw > 0
            if (!arrived && close == 0 && observedAt < phaseDeadline) return
            val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
            val open = (host.window(id) as? AppKitWindow)?.isClosed == false
            val exact = created == 1 && redraw == 1 && close == 0 &&
                events.all { it.first == id } && open
            val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
                " phase=redraw created=$created redraw=$redraw close=$close open=$open events=$events"
            log.verify(
                "programmatic-request-thread valid main-thread requestRedraw arrives by the phase deadline",
                arrived && withinDeadline,
                detail,
            )
            log.verify(
                "programmatic-request-thread redraw phase rejects off-thread mutation and phantom CloseRequested",
                exact,
                detail,
            )
            if (!arrived || !exact || !withinDeadline) {
                abort(host)
                return
            }
            issueValidClose(host, id)
            return
        }
        val arrived = created > 0 && redraw > 0 && close > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val open = (host.window(id) as? AppKitWindow)?.isClosed == false
        val exact = created == 1 && redraw == 1 && close == 1 &&
            events.all { it.first == id } && open
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " phase=close created=$created redraw=$redraw close=$close open=$open events=$events"
        log.verify(
            "programmatic-request-thread valid main-thread requests arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify(
            "programmatic-request-thread rejected calls leave no lost or phantom queue entries",
            exact,
            detail,
        )
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        done = true
        host.exit()
    }

    private fun issueValidClose(host: ApplicationHost, id: WindowId) {
        val appKitWindow = host.window(id) as? AppKitWindow
        if (appKitWindow == null || appKitWindow.isClosed) {
            log.verify(
                "programmatic-request-thread valid close phase has an open AppKitWindow",
                false,
                "window=${host.window(id)}",
            )
            abort(host)
            return
        }
        resetPhase()
        wakeSignal.set(false)
        appKitWindow.requestClose()
        val closeWoke = wakeSignal.get()
        log.verify(
            "programmatic-request-thread valid main-thread requestClose wakes",
            closeWoke,
            "wakeUpRequested=$closeWoke",
        )
        if (!closeWoke) {
            abort(host)
            return
        }
        closeIssued = true
    }

    private fun verifyOffThreadRejection(host: ApplicationHost, created: Window): Boolean {
        val redrawOutcome = AtomicReference<Result<Unit>?>(null)
        val closeOutcome = AtomicReference<Result<Unit>?>(null)
        val creationOutcome = AtomicReference<RequestResult<Window>?>(null)
        val redrawWakeObserved = AtomicBoolean(true)
        val closeWakeObserved = AtomicBoolean(true)
        val creationWakeObserved = AtomicBoolean(true)
        val joinDeadline = System.nanoTime() + THREAD_JOIN_MILLIS * NANOS_PER_MILLI
        val thread = Thread {
            wakeSignal.set(false)
            redrawOutcome.set(runCatching { created.requestRedraw() })
            redrawWakeObserved.set(wakeSignal.get())
            wakeSignal.set(false)
            closeOutcome.set(runCatching { created.requestClose() })
            closeWakeObserved.set(wakeSignal.get())
            wakeSignal.set(false)
            creationOutcome.set(host.createWindow(programmaticWindowAttributes("off-thread-control")))
            creationWakeObserved.set(wakeSignal.get())
        }.apply {
            name = "appkit-programmatic-request-thread"
            isDaemon = true
            start()
        }
        thread.join(THREAD_JOIN_MILLIS)
        val observedAt = System.nanoTime()
        val withinDeadline = observedWithinDeadline(observedAt, joinDeadline)
        val finished = !thread.isAlive
        log.verify(
            "programmatic-request-thread off-thread caller finishes within the bounded join",
            finished && withinDeadline,
            "alive=${thread.isAlive} observedAt=$observedAt joinDeadline=$joinDeadline",
        )
        if (!finished || !withinDeadline) return false

        val creation = creationOutcome.get()
        val creationRejected = creation is RequestResult.Failure &&
            creation.error is RequestError.Invalid &&
            creation.error.message == WINDOW_REQUEST_WRONG_THREAD
        val redrawRejected = isProgrammaticWrongThreadFailure(redrawOutcome.get())
        val closeRejected = isProgrammaticWrongThreadFailure(closeOutcome.get())
        val creationWakeFree = !creationWakeObserved.get()
        val redrawWakeFree = !redrawWakeObserved.get()
        val closeWakeFree = !closeWakeObserved.get()
        log.verify(
            "programmatic-request-thread off-thread createWindow reports Invalid as a control",
            creationRejected,
            "outcome=$creation",
        )
        log.verify(
            "programmatic-request-thread off-thread requestRedraw throws WINDOW_REQUEST_WRONG_THREAD",
            redrawRejected,
            "outcome=${redrawOutcome.get()}",
        )
        log.verify(
            "programmatic-request-thread off-thread requestClose throws WINDOW_REQUEST_WRONG_THREAD",
            closeRejected,
            "outcome=${closeOutcome.get()}",
        )
        log.verify(
            "programmatic-request-thread off-thread createWindow does not wake",
            creationWakeFree,
            "wakeUpRequested=${creationWakeObserved.get()}",
        )
        log.verify(
            "programmatic-request-thread off-thread requestRedraw does not wake",
            redrawWakeFree,
            "wakeUpRequested=${redrawWakeObserved.get()}",
        )
        log.verify(
            "programmatic-request-thread off-thread requestClose does not wake",
            closeWakeFree,
            "wakeUpRequested=${closeWakeObserved.get()}",
        )
        return creationRejected && redrawRejected && closeRejected &&
            creationWakeFree && redrawWakeFree && closeWakeFree
    }

    private fun abort(host: ApplicationHost) {
        done = true
        host.exit()
    }
}

private fun programmaticWindowAttributes(label: String): WindowAttributes = WindowAttributes(
    title = "kadre programmatic request $label",
    size = LogicalSize(320.0, 240.0),
    visible = false,
)

private fun programmaticCreatedCount(
    events: List<Pair<WindowId, WindowEvent>>,
    id: WindowId,
): Int = events.count {
    it.first == id && (it.second as? WindowEvent.Surface)?.event is SurfaceEvent.Created
}

private fun programmaticRedrawCount(events: List<Pair<WindowId, WindowEvent>>, id: WindowId): Int =
    events.count { it.first == id && it.second == WindowEvent.RedrawRequested }

private fun programmaticCloseCount(events: List<Pair<WindowId, WindowEvent>>, id: WindowId): Int =
    events.count { it.first == id && it.second == WindowEvent.CloseRequested }

private fun isProgrammaticWrongThreadFailure(outcome: Result<Unit>?): Boolean {
    val failure = outcome?.exceptionOrNull()
    return failure is IllegalStateException && failure.message == WINDOW_REQUEST_WRONG_THREAD
}

private fun programmaticTimingDetail(startedAt: Long, deadline: Long, observedAt: Long): String {
    val elapsedMs = (observedAt - startedAt) / NANOS_PER_MILLI
    val lateByMs = (observedAt - deadline).coerceAtLeast(0L) / NANOS_PER_MILLI
    return "elapsedMs=$elapsedMs observedAt=$observedAt phaseDeadline=$deadline lateByMs=$lateByMs"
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

private fun runWaitNoSpinRedraw(log: ScenarioLog) {
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, PROGRAMMATIC_EVENT_MASK)
    try {
        loop.runBlocking(WaitNoSpinRedrawApplication(log))
    } finally {
        loop.close()
    }
}

private fun runWaitUntilDeadlineWake(log: ScenarioLog) {
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, PROGRAMMATIC_EVENT_MASK)
    try {
        loop.runBlocking(WaitUntilDeadlineWakeApplication(log))
    } finally {
        loop.close()
    }
}

/** Outcome of one masked quiescence probe; see [probeMaskedQuiescence]. */
private enum class MaskedQuiescenceProbe {
    QUIESCENT,
    RETRY,
    FAILED,
}

/**
 * One zero-second probe of the application-defined mask, shared by the frame-pacing scenarios.
 * Mirrors the programmatic scenarios' reachMaskedQuiescence: a non-TIMEOUT result before the phase
 * deadline is a silent [MaskedQuiescenceProbe.RETRY]; otherwise the probe is verified and reported
 * as [MaskedQuiescenceProbe.QUIESCENT] or [MaskedQuiescenceProbe.FAILED].
 */
private fun probeMaskedQuiescence(
    pump: AppKitEventPump,
    log: ScenarioLog,
    label: String,
    phaseStartedAt: Long,
    phaseDeadline: Long,
    pollCount: Int,
): MaskedQuiescenceProbe {
    val result = pump.pump(0.0, PROGRAMMATIC_EVENT_MASK)
    val observedAt = System.nanoTime()
    if (result != AppKitPumpResult.TIMEOUT && observedAt < phaseDeadline) {
        return MaskedQuiescenceProbe.RETRY
    }
    val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
    val quiescent = result == AppKitPumpResult.TIMEOUT && withinDeadline
    val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
        " mask=NSEventMaskApplicationDefined result=$result polls=$pollCount"
    log.verify("$label reaches zero-second TIMEOUT", quiescent, detail)
    return if (quiescent) MaskedQuiescenceProbe.QUIESCENT else MaskedQuiescenceProbe.FAILED
}

private enum class WaitNoSpinRedrawPhase {
    PREPARE,
    QUIESCENCE,
    SETTLE,
    FOREIGN_CONTROL,
    REDRAW_DELIVERY,
    DONE,
}

/**
 * PR 8 characterization: two invisible windows at masked quiescence, then an armed [ControlFlow.Wait].
 * Turns are counted only from the arming turn on. The bounded settle may contain at most one
 * post-initiation turn, with zero redraw callbacks before any request. A settle turn is accepted
 * only when it begins after wake initiation: [settleWakeInitiatedAtTurnStart] snapshots
 * [settleWakeInitiated] at the very start of the turn, and the settle thread sets
 * [settleWakeInitiated] immediately before `wakeUp()`. The flag excludes turns that begin before
 * initiation but does NOT prove the cause or payload of a later turn; payload-level WAKE/EVENTS
 * discrimination is covered by the existing `wake` scenario. A foreign application-defined event
 * then shows an unrelated event delivers no redraw, and the A/A/B requests must coalesce to exactly
 * one [WindowEvent.RedrawRequested] per correct [WindowId], delivered within the existing phase
 * deadline.
 */
private class WaitNoSpinRedrawApplication(
    private val log: ScenarioLog,
) : Application {
    private val scenarioLabel = "wait-no-spin-redraw"
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nsApplication: NSApplication? = null
    private var nativePump: AppKitEventPump? = null
    private var phase = WaitNoSpinRedrawPhase.PREPARE
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var nativePollCount = 0
    private var armed = false
    private val settleWakeInitiated = AtomicBoolean(false)
    private var settleWakeInitiatedAtTurnStart = false
    private var turnsSinceArm = 0
    private var armedAtNanos = 0L
    private var done = false

    override fun onStart(host: ApplicationHost) {
        // Post-launch: runBlocking calls onStart only after AppKitApplication.ensureLaunched().
        nsApplication = NSApplication(NSApplication.sharedApplication())
        nativePump = AppKitEventPump()
        host.controlFlow = ControlFlow.Poll
        val resultA = host.createWindow(programmaticWindowAttributes("wait-no-spin A"))
        val createdA = resultA.getOrNull()
        log.verify("$scenarioLabel A creation succeeds", createdA != null, resultA.toString())
        if (createdA == null) {
            abort(host)
            return
        }
        windowA = createdA
        idA = createdA.id
        val resultB = host.createWindow(programmaticWindowAttributes("wait-no-spin B"))
        val createdB = resultB.getOrNull()
        log.verify("$scenarioLabel B creation succeeds", createdB != null, resultB.toString())
        if (createdB == null) {
            abort(host)
            return
        }
        windowB = createdB
        idB = createdB.id
        beginPhase(WaitNoSpinRedrawPhase.PREPARE)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        // Turn-start snapshot, taken before the done check and before any turn processing:
        // advanceSettle judges only whether this turn BEGAN after wake initiation, never a later
        // read of the atomic that the settle thread could set while this callback is running.
        settleWakeInitiatedAtTurnStart = settleWakeInitiated.get()
        if (done) return
        if (armed) turnsSinceArm++
        when (phase) {
            WaitNoSpinRedrawPhase.PREPARE -> advancePrepare(host)
            WaitNoSpinRedrawPhase.QUIESCENCE -> advanceQuiescence(host)
            WaitNoSpinRedrawPhase.SETTLE -> advanceSettle(host)
            WaitNoSpinRedrawPhase.FOREIGN_CONTROL -> advanceForeignControl(host)
            WaitNoSpinRedrawPhase.REDRAW_DELIVERY -> advanceRedrawDelivery(host)
            WaitNoSpinRedrawPhase.DONE -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        nativePump?.close()
        nativePump = null
    }

    private fun beginPhase(next: WaitNoSpinRedrawPhase) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PROGRAMMATIC_PHASE_DEADLINE_NANOS
        nativePollCount = 0
    }

    private fun advancePrepare(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel prepare has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = programmaticCreatedCount(events, a)
        val createdB = programmaticCreatedCount(events, b)
        val arrived = createdA > 0 && createdB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val exact = createdA == 1 && createdB == 1
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " createdA=$createdA createdB=$createdB events=$events"
        log.verify(
            "$scenarioLabel Created A/B arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify("$scenarioLabel Created A/B occur exactly once", exact, detail)
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        beginPhase(WaitNoSpinRedrawPhase.QUIESCENCE)
    }

    private fun advanceQuiescence(host: ApplicationHost) {
        val pump = nativePump
        if (pump == null) {
            log.verify("$scenarioLabel quiescence has a native pump", false)
            abort(host)
            return
        }
        nativePollCount++
        when (probeMaskedQuiescence(
            pump,
            log,
            "$scenarioLabel masked quiescence before arming Wait",
            phaseStartedAt,
            phaseDeadline,
            nativePollCount,
        )) {
            MaskedQuiescenceProbe.RETRY -> return
            MaskedQuiescenceProbe.FAILED -> {
                abort(host)
                return
            }
            MaskedQuiescenceProbe.QUIESCENT -> Unit
        }
        // The settle window starts at this arming turn; only later turns are counted.
        host.controlFlow = ControlFlow.Wait
        beginPhase(WaitNoSpinRedrawPhase.SETTLE)
        armed = true
        turnsSinceArm = 0
        armedAtNanos = phaseStartedAt
        val armedHost = host
        Thread {
            try {
                Thread.sleep(WAIT_SETTLE_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            // Documented cross-thread wake path: the host forwards to EventLoop.wakeUp, which posts
            // the dedicated application-defined wake event and wakes the main run loop. The flag is
            // set immediately before the wake is initiated; it records initiation only and does not
            // prove the cause or payload of any later turn.
            settleWakeInitiated.set(true)
            armedHost.wakeUp()
        }.apply {
            name = "appkit-wait-no-spin-settle"
            isDaemon = true
            start()
        }
    }

    private fun advanceSettle(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel settle has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val elapsedMillis = (observedAt - armedAtNanos) / NANOS_PER_MILLI
        val redrawA = programmaticRedrawCount(events, a)
        val redrawB = programmaticRedrawCount(events, b)
        val redrawTotal = events.count { it.second == WindowEvent.RedrawRequested }
        val initiatedAtTurnStart = settleWakeInitiatedAtTurnStart
        val detail = "elapsedMs=$elapsedMillis turnsSinceArm=$turnsSinceArm" +
            " settleWakeInitiatedAtTurnStart=$initiatedAtTurnStart" +
            " redrawA=$redrawA redrawB=$redrawB redrawTotal=$redrawTotal events=$events"
        // A settle turn is accepted only when it BEGAN after wake initiation (turn-start snapshot)
        // AND the coarse elapsed floor passed. The snapshot excludes turns that begin before
        // initiation even if the atomic is set while this callback runs; it does not prove the
        // cause or payload of a post-initiation turn (runWake covers WAKE/EVENTS payloads).
        val early = elapsedMillis < WAIT_SETTLE_FLOOR_MILLIS || !initiatedAtTurnStart
        log.verify("$scenarioLabel no settle turn begins before wake initiation", !early, detail)
        if (early) {
            abort(host)
            return
        }
        log.verify(
            "$scenarioLabel the bounded settle contains at most one post-initiation turn",
            turnsSinceArm == 1,
            detail,
        )
        log.verify(
            "$scenarioLabel zero redraw callbacks before any request",
            redrawA == 0 && redrawB == 0 && redrawTotal == 0,
            detail,
        )
        println(
            "MEASURE $scenarioLabel settle elapsedMs=$elapsedMillis" +
                " turnsSinceArm=$turnsSinceArm redrawTotal=$redrawTotal",
        )
        if (turnsSinceArm != 1 || redrawA != 0 || redrawB != 0 || redrawTotal != 0) {
            abort(host)
            return
        }
        // Foreign application-defined control: an unrelated event may turn the loop but must not
        // satisfy the redraw assertions that follow.
        val application = nsApplication
        if (application == null) {
            log.verify("$scenarioLabel settle has the shared application", false)
            abort(host)
            return
        }
        postForeignApplicationDefinedEvent(application)
        beginPhase(WaitNoSpinRedrawPhase.FOREIGN_CONTROL)
    }

    private fun advanceForeignControl(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel foreign control has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val redrawA = programmaticRedrawCount(events, a)
        val redrawB = programmaticRedrawCount(events, b)
        val redrawTotal = events.count { it.second == WindowEvent.RedrawRequested }
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " turnsSinceArm=$turnsSinceArm redrawA=$redrawA redrawB=$redrawB" +
            " redrawTotal=$redrawTotal events=$events"
        log.verify(
            "$scenarioLabel the foreign application-defined event delivers no redraw",
            redrawA == 0 && redrawB == 0 && redrawTotal == 0,
            detail,
        )
        log.verify(
            "$scenarioLabel the foreign control is exactly one extra turn",
            turnsSinceArm == 2,
            detail,
        )
        if (redrawA != 0 || redrawB != 0 || redrawTotal != 0 || turnsSinceArm != 2) {
            abort(host)
            return
        }
        val windowA = windowA
        val windowB = windowB
        if (windowA == null || windowB == null) {
            log.verify("$scenarioLabel foreign control has open A/B windows", false)
            abort(host)
            return
        }
        beginPhase(WaitNoSpinRedrawPhase.REDRAW_DELIVERY)
        windowA.requestRedraw()
        windowA.requestRedraw()
        windowB.requestRedraw()
    }

    private fun advanceRedrawDelivery(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel redraw delivery has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val redrawA = programmaticRedrawCount(events, a)
        val redrawB = programmaticRedrawCount(events, b)
        val redrawTotal = events.count { it.second == WindowEvent.RedrawRequested }
        val arrived = redrawA > 0 && redrawB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val exact = redrawA == 1 && redrawB == 1 && redrawTotal == 2
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " turnsSinceArm=$turnsSinceArm redrawA=$redrawA redrawB=$redrawB" +
            " redrawTotal=$redrawTotal events=$events"
        log.verify(
            "$scenarioLabel A/A/B redraw requests arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify(
            "$scenarioLabel exactly one RedrawRequested per correct WindowId, coalesced, no cross-routing",
            exact,
            detail,
        )
        log.verify(
            "$scenarioLabel exactly one post-request turn",
            turnsSinceArm == 3,
            detail,
        )
        println(
            "MEASURE $scenarioLabel redraw turnsSinceArm=$turnsSinceArm" +
                " redrawA=$redrawA redrawB=$redrawB redrawTotal=$redrawTotal",
        )
        if (!arrived || !withinDeadline || !exact || turnsSinceArm != 3) {
            abort(host)
            return
        }
        done = true
        host.exit()
    }

    private fun abort(host: ApplicationHost) {
        done = true
        host.exit()
    }
}

private enum class WaitUntilDeadlineWakePhase {
    PREPARE,
    QUIESCENCE,
    DEADLINE,
    WAKE_PREPARE,
    WAKE_DELIVERY,
    MEASURE,
    DONE,
}

/**
 * PR 8 characterization: [ControlFlow.WaitUntil] takes an absolute deadline in the
 * [ApplicationHost.now] scale. After masked quiescence, an armed deadline with no requests must
 * produce exactly one turn, and that turn must observe now() >= deadline: no early return and no
 * spin during the horizon. A later horizon must then produce a post-request turn before that
 * later deadline, with exact per-ID redraw counts. These application-level observations do not
 * prove native WAKE/EVENTS payload causality; the existing `wake` scenario covers payload-level
 * discrimination. The closing frames only MEASURE a short absolute schedule
 * origin + frameIndex * budget; no wall-clock cadence tolerance is asserted.
 */
private class WaitUntilDeadlineWakeApplication(
    private val log: ScenarioLog,
) : Application {
    private val scenarioLabel = "waituntil-deadline-wake"
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nativePump: AppKitEventPump? = null
    private var phase = WaitUntilDeadlineWakePhase.PREPARE
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var nativePollCount = 0
    private var phaseTurns = 0
    private var deadline: Duration? = null
    private var laterDeadline: Duration? = null
    private var measureOrigin: Duration? = null
    private var frameIndex = 0
    private var done = false

    override fun onStart(host: ApplicationHost) {
        nativePump = AppKitEventPump()
        host.controlFlow = ControlFlow.Poll
        val resultA = host.createWindow(programmaticWindowAttributes("waituntil-deadline A"))
        val createdA = resultA.getOrNull()
        log.verify("$scenarioLabel A creation succeeds", createdA != null, resultA.toString())
        if (createdA == null) {
            abort(host)
            return
        }
        windowA = createdA
        idA = createdA.id
        val resultB = host.createWindow(programmaticWindowAttributes("waituntil-deadline B"))
        val createdB = resultB.getOrNull()
        log.verify("$scenarioLabel B creation succeeds", createdB != null, resultB.toString())
        if (createdB == null) {
            abort(host)
            return
        }
        windowB = createdB
        idB = createdB.id
        beginPhase(WaitUntilDeadlineWakePhase.PREPARE)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (done) return
        phaseTurns++
        when (phase) {
            WaitUntilDeadlineWakePhase.PREPARE -> advancePrepare(host)
            WaitUntilDeadlineWakePhase.QUIESCENCE -> advanceQuiescence(host)
            WaitUntilDeadlineWakePhase.DEADLINE -> advanceDeadline(host)
            WaitUntilDeadlineWakePhase.WAKE_PREPARE -> advanceWakePrepare(host)
            WaitUntilDeadlineWakePhase.WAKE_DELIVERY -> advanceWakeDelivery(host)
            WaitUntilDeadlineWakePhase.MEASURE -> advanceMeasure(host)
            WaitUntilDeadlineWakePhase.DONE -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        nativePump?.close()
        nativePump = null
    }

    private fun beginPhase(next: WaitUntilDeadlineWakePhase) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PROGRAMMATIC_PHASE_DEADLINE_NANOS
        nativePollCount = 0
        phaseTurns = 0
    }

    private fun advancePrepare(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("$scenarioLabel prepare has A/B IDs", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = programmaticCreatedCount(events, a)
        val createdB = programmaticCreatedCount(events, b)
        val arrived = createdA > 0 && createdB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val exact = createdA == 1 && createdB == 1
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " createdA=$createdA createdB=$createdB events=$events"
        log.verify(
            "$scenarioLabel Created A/B arrive by the phase deadline",
            arrived && withinDeadline,
            detail,
        )
        log.verify("$scenarioLabel Created A/B occur exactly once", exact, detail)
        if (!arrived || !exact || !withinDeadline) {
            abort(host)
            return
        }
        beginPhase(WaitUntilDeadlineWakePhase.QUIESCENCE)
    }

    private fun advanceQuiescence(host: ApplicationHost) {
        val pump = nativePump
        if (pump == null) {
            log.verify("$scenarioLabel quiescence has a native pump", false)
            abort(host)
            return
        }
        nativePollCount++
        when (probeMaskedQuiescence(
            pump,
            log,
            "$scenarioLabel masked quiescence before the absolute deadline",
            phaseStartedAt,
            phaseDeadline,
            nativePollCount,
        )) {
            MaskedQuiescenceProbe.RETRY -> return
            MaskedQuiescenceProbe.FAILED -> {
                abort(host)
                return
            }
            MaskedQuiescenceProbe.QUIESCENT -> Unit
        }
        val deadline = host.now() + WAITUNTIL_DEADLINE_HORIZON
        this.deadline = deadline
        host.controlFlow = ControlFlow.WaitUntil(deadline)
        beginPhase(WaitUntilDeadlineWakePhase.DEADLINE)
    }

    private fun advanceDeadline(host: ApplicationHost) {
        val deadline = deadline
        if (deadline == null) {
            log.verify("$scenarioLabel deadline phase has an armed deadline", false)
            abort(host)
            return
        }
        val now = host.now()
        val deltaNs = (now - deadline).inWholeNanoseconds
        val detail = "nowMs=${now.inWholeMilliseconds} deadlineMs=${deadline.inWholeMilliseconds}" +
            " deltaNs=$deltaNs phaseTurns=$phaseTurns"
        // Any turn before the absolute deadline is an early return: a spin or a spurious wake.
        val early = now < deadline
        log.verify(
            "$scenarioLabel the next turn observes now() >= the absolute deadline, no early return",
            !early,
            detail,
        )
        if (early) {
            abort(host)
            return
        }
        log.verify(
            "$scenarioLabel one deadline turn, no spin during the horizon",
            phaseTurns == 1,
            detail,
        )
        println(
            "MEASURE $scenarioLabel deadline targetMs=${deadline.inWholeMilliseconds}" +
                " actualMs=${now.inWholeMilliseconds} deltaNs=$deltaNs turns=$phaseTurns",
        )
        if (phaseTurns != 1) {
            abort(host)
            return
        }
        beginPhase(WaitUntilDeadlineWakePhase.WAKE_PREPARE)
    }

    private fun advanceWakePrepare(host: ApplicationHost) {
        val pump = nativePump
        if (pump == null) {
            log.verify("$scenarioLabel wake prepare has a native pump", false)
            abort(host)
            return
        }
        nativePollCount++
        when (probeMaskedQuiescence(
            pump,
            log,
            "$scenarioLabel masked quiescence before the later horizon",
            phaseStartedAt,
            phaseDeadline,
            nativePollCount,
        )) {
            MaskedQuiescenceProbe.RETRY -> return
            MaskedQuiescenceProbe.FAILED -> {
                abort(host)
                return
            }
            MaskedQuiescenceProbe.QUIESCENT -> Unit
        }
        val a = idA
        val b = idB
        val windowA = windowA
        val windowB = windowB
        if (a == null || b == null || windowA == null || windowB == null) {
            log.verify("$scenarioLabel wake prepare has open A/B windows", false)
            abort(host)
            return
        }
        val laterDeadline = host.now() + PROGRAMMATIC_WAKE_HORIZON
        this.laterDeadline = laterDeadline
        beginPhase(WaitUntilDeadlineWakePhase.WAKE_DELIVERY)
        host.controlFlow = ControlFlow.WaitUntil(laterDeadline)
        windowA.requestRedraw()
        windowA.requestRedraw()
        windowB.requestRedraw()
    }

    private fun advanceWakeDelivery(host: ApplicationHost) {
        val a = idA
        val b = idB
        val laterDeadline = laterDeadline
        if (a == null || b == null || laterDeadline == null) {
            log.verify("$scenarioLabel wake delivery has A/B IDs and a later deadline", false)
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val now = host.now()
        val redrawA = programmaticRedrawCount(events, a)
        val redrawB = programmaticRedrawCount(events, b)
        val redrawTotal = events.count { it.second == WindowEvent.RedrawRequested }
        val arrived = redrawA > 0 && redrawB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedWithinDeadline(observedAt, phaseDeadline)
        val beforeLaterDeadline = now < laterDeadline
        val exact = redrawA == 1 && redrawB == 1 && redrawTotal == 2
        val detail = programmaticTimingDetail(phaseStartedAt, phaseDeadline, observedAt) +
            " nowMs=${now.inWholeMilliseconds} laterDeadlineMs=${laterDeadline.inWholeMilliseconds}" +
            " phaseTurns=$phaseTurns redrawA=$redrawA redrawB=$redrawB" +
            " redrawTotal=$redrawTotal events=$events"
        log.verify(
            "$scenarioLabel a post-request turn arrives before the later deadline",
            arrived && beforeLaterDeadline && withinDeadline,
            detail,
        )
        log.verify(
            "$scenarioLabel exactly one RedrawRequested per correct WindowId after the request",
            exact,
            detail,
        )
        log.verify(
            "$scenarioLabel the post-request delivery is exactly one turn",
            phaseTurns == 1,
            detail,
        )
        println(
            "MEASURE $scenarioLabel post-request nowMs=${now.inWholeMilliseconds}" +
                " laterDeadlineMs=${laterDeadline.inWholeMilliseconds}" +
                " phaseTurns=$phaseTurns redrawA=$redrawA redrawB=$redrawB",
        )
        if (!arrived || !beforeLaterDeadline || !withinDeadline || !exact || phaseTurns != 1) {
            abort(host)
            return
        }
        val origin = host.now()
        measureOrigin = origin
        frameIndex = 1
        host.controlFlow = ControlFlow.WaitUntil(origin + FRAME_PACE * frameIndex)
        beginPhase(WaitUntilDeadlineWakePhase.MEASURE)
    }

    private fun advanceMeasure(host: ApplicationHost) {
        val origin = measureOrigin
        if (origin == null) {
            log.verify("$scenarioLabel measure phase has an origin", false)
            abort(host)
            return
        }
        val target = origin + FRAME_PACE * frameIndex
        val actual = host.now()
        // Characterization only: absolute targets from one origin, never now() + budget per frame.
        println(
            "MEASURE $scenarioLabel frame=$frameIndex targetMs=${target.inWholeMilliseconds}" +
                " actualMs=${actual.inWholeMilliseconds}" +
                " deltaNs=${(actual - target).inWholeNanoseconds} phaseTurns=$phaseTurns",
        )
        if (frameIndex >= WAITUNTIL_MEASURE_FRAMES) {
            done = true
            host.exit()
            return
        }
        frameIndex++
        host.controlFlow = ControlFlow.WaitUntil(origin + FRAME_PACE * frameIndex)
    }

    private fun abort(host: ApplicationHost) {
        done = true
        host.exit()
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
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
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
            log.verify(
                "performClose delivers CloseRequested without surface loss while the handle survives",
                lostEventCount() == 0 && window?.surface?.current != null,
                "events=$events",
            )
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
        val keyCode = computeCommandQKeyCode()
        if (keyCode == null) {
            log.verify("Command+Q finds a keycode translating to logical q/Q", false)
            log.finish()
        }
        postKeyEvent(
            application = NSApplication(NSApplication.sharedApplication()),
            type = NSEventType.NSEventTypeKeyDown,
            windowNumber = windowNumber,
            characters = "q",
            keyCode = keyCode,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
    }

    private fun advanceCommandClose(host: ApplicationHost) {
        val closeCount = closeRequestCount()
        val closeDelivered = closeCount > closeBaseline
        val withinDeadline = System.nanoTime() <= phaseDeadline
        if (closeDelivered && withinDeadline) {
            log.verify(
                "Command+Q delivers exactly one CloseRequested without process termination",
                closeCount == closeBaseline + 1,
                "closeCount=$closeCount closeBaseline=$closeBaseline events=$events",
            )
            closeBaseline = closeCount
            beginPhase(InputPhase.APPLICATION_TERMINATE, COMMAND_CLOSE_TIMEOUT_SECONDS)
            NSApplication(NSApplication.sharedApplication()).terminate(MemorySegment.NULL)
            return
        }
        if (!withinDeadline) {
            log.verify(
                "Command+Q delivers exactly one CloseRequested without process termination",
                false,
                "closeCount=$closeCount closeBaseline=$closeBaseline events=$events",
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
        verifyLogicalA()
        verifyEvent("left pointer button is pressed", hasLeftButton(ButtonState.PRESSED))
        verifyEvent("left pointer button is released", hasLeftButton(ButtonState.RELEASED))
        verifyEvent("pointer movement is delivered", events.any { it is WindowEvent.PointerMoved })
        verifyEvent("pointer entry is delivered", pointerEntryCount() > pointerEntryBaseline)
        verifyEvent("scroll is delivered", events.any { it is WindowEvent.Scroll })
        verifyEvent("Focused(true) is delivered", events.any { it == WindowEvent.Focused(true) })
    }

    private fun verifyLogicalA() {
        val keys = events.filterIsInstance<WindowEvent.Key>().filter {
            it.physical == PhysicalKey.Named(Scancode.A)
        }
        val press = keys.firstOrNull { it.state == ButtonState.PRESSED }
        val release = keys.firstOrNull { it.state == ButtonState.RELEASED }
        val sourceId = KeyboardInputSources.currentInputSource()?.id?.value
        val layout = KeyboardInputSources.currentKeyboardLayout()
        val layoutAvailable = layout != null
        layout?.close()
        val expected = when (sourceId) {
            "com.apple.keylayout.US" -> Key.Character('a')
            "com.apple.keylayout.French" -> Key.Character('q')
            else -> null
        }
        val logicalMatches = press != null && release != null && (!layoutAvailable || (
            press.logical != null && press.logical == release.logical &&
                (expected == null || press.logical == expected)
            ))
        log.verify(
            "logical A follows the current layout and is stable across release",
            logicalMatches,
            "available=$layoutAvailable source=$sourceId expected=$expected " +
                "press=${press?.logical} release=${release?.logical}",
        )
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

    private fun lostEventCount(): Int = events.count {
        (it as? WindowEvent.Surface)?.event is SurfaceEvent.Lost
    }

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

private fun computeCommandQKeyCode(): Short? {
    val source = KffiAppKitLogicalLayoutSource
    val layout = source.openCurrentLayout() ?: return null
    return try {
        val keyboardType = source.keyboardType()
        (0..0x7F).firstOrNull { code ->
            val result = layout.translate(
                AppKitLogicalTranslationRequest(
                    keyCode = code.toShort(),
                    modifierBits = 0x01u,
                    keyboardType = keyboardType,
                ),
            )
            result.status == 0 && (result.text == "q" || result.text == "Q")
        }?.toShort()
    } finally {
        layout.close()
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

private data class CursorAppearanceComparison(
    val imageSizeMatches: Boolean,
    val hotSpotMatches: Boolean,
    val tiffMatches: Boolean,
    val firstImageSize: String,
    val secondImageSize: String,
    val firstHotSpot: String,
    val secondHotSpot: String,
    val firstTiffLength: Long,
    val secondTiffLength: Long,
) {
    val matches: Boolean
        get() = imageSizeMatches && hotSpotMatches && tiffMatches

    override fun toString(): String =
        "imageSize=$firstImageSize/$secondImageSize hotSpot=$firstHotSpot/$secondHotSpot " +
            "tiffLength=$firstTiffLength/$secondTiffLength " +
            "imageSizeMatches=$imageSizeMatches hotSpotMatches=$hotSpotMatches tiffMatches=$tiffMatches"
}

private fun compareCursorAppearance(
    first: NSCursor,
    second: NSCursor,
): CursorAppearanceComparison = autoreleasePool {
    val firstImage = NSImage(first.image())
    val secondImage = NSImage(second.image())
    val firstSize = firstImage.size()
    val secondSize = secondImage.size()
    val firstHotSpot = first.hotSpot()
    val secondHotSpot = second.hotSpot()
    val firstTiff = firstImage.TIFFRepresentation()
    val secondTiff = secondImage.TIFFRepresentation()
    val firstData = NSData(firstTiff)
    val secondData = NSData(secondTiff)
    CursorAppearanceComparison(
        imageSizeMatches = firstSize.width == secondSize.width && firstSize.height == secondSize.height,
        hotSpotMatches = firstHotSpot.x == secondHotSpot.x && firstHotSpot.y == secondHotSpot.y,
        tiffMatches = firstTiff.address() != 0L && secondTiff.address() != 0L &&
            firstData.isEqualToData(secondTiff),
        firstImageSize = "${firstSize.width}x${firstSize.height}",
        secondImageSize = "${secondSize.width}x${secondSize.height}",
        firstHotSpot = "${firstHotSpot.x},${firstHotSpot.y}",
        secondHotSpot = "${secondHotSpot.x},${secondHotSpot.y}",
        firstTiffLength = if (firstTiff.address() == 0L) 0L else firstData.length(),
        secondTiffLength = if (secondTiff.address() == 0L) 0L else secondData.length(),
    )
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
    private var lostCount = 0
    private var initialHandle: NativeSurface? = null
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
        initialHandle = created.surface.current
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
        when ((event as? WindowEvent.Surface)?.event) {
            is SurfaceEvent.Created -> surfaceCreated = true
            SurfaceEvent.Lost -> lostCount++
            else -> Unit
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
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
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
            log.verify(
                "fullscreen transitions emit no surface Lost and keep the same layer handle",
                lostCount == 0 && window?.surface?.current == initialHandle && initialHandle != null,
                "lostCount=$lostCount current=${window?.surface?.current} initial=$initialHandle",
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
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
        val number = native?.windowNumber() ?: 0L
        val mapped = surfaceCreated && native?.isVisible() == true && number != 0L
        val withinDeadline = System.nanoTime() < deadline
        if (mapped && withinDeadline) {
            log.verify("input burst window maps before its deadline", true, "windowNumber=$number")
            finished = true
            runNativeBurst(host, native, number)
            return
        }
        if (!withinDeadline) {
            // A window first mapped after the deadline takes the failure path too: the PASS label
            // promises the mapping happened before the deadline, so it must compare against it.
            log.verify(
                "input burst window maps before its deadline",
                false,
                "created=$surfaceCreated visible=${native?.isVisible()} windowNumber=$number mapped=$mapped",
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
                "bounds=${bounds.size.width}x${bounds.size.height} scale=$scale",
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

private fun runPumpBurst(log: ScenarioLog) {
    val loop = AppKitEventLoop(
        CoreGraphicsPointerNative,
        NSEventMask.NSEventMaskLeftMouseDown + NSEventMask.NSEventMaskLeftMouseUp,
    )
    try {
        loop.runBlocking(PumpBurstApplication(log))
    } finally {
        loop.close()
    }
}

private enum class PumpBurstPhase {
    MAPPING,
    SETTLE,
    DRAINING,
    DONE,
}

/** Exercises the real NSApplication queue and the bounded AppKitEventPump dispatch loop. */
private class PumpBurstApplication(
    private val log: ScenarioLog,
) : Application {
    private var phase = PumpBurstPhase.MAPPING
    private var phaseDeadline = 0L
    private var settleTurns = 0
    private var burstIndex = 0
    private var posted = false
    private var surfaceCreated = false
    private var windowId: WindowId? = null
    private var windowNumber = 0L
    private val receivedStates = mutableListOf<ButtonState>()

    override fun onStart(host: ApplicationHost) {
        host.controlFlow = ControlFlow.Poll
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre pump burst scenario",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
            ),
        )
        val created = result.getOrNull()
        log.verify("pump burst window creation succeeds", created != null, result.toString())
        if (created == null) {
            phase = PumpBurstPhase.DONE
            host.exit()
            return
        }
        windowId = created.id
        beginPhase(PumpBurstPhase.MAPPING, PUMP_BURST_MAPPING_TIMEOUT_SECONDS)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (window != windowId) return
        when (event) {
            is WindowEvent.Surface -> {
                if (event.event is SurfaceEvent.Created) surfaceCreated = true
            }

            is WindowEvent.PointerButton -> {
                if (posted) receivedStates += event.state
            }

            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        when (phase) {
            PumpBurstPhase.MAPPING -> advanceMapping(host)
            PumpBurstPhase.SETTLE -> advanceSettle()
            PumpBurstPhase.DRAINING -> advanceDraining(host)
            PumpBurstPhase.DONE -> Unit
        }
    }

    private fun advanceMapping(host: ApplicationHost) {
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
        val number = native?.windowNumber() ?: 0L
        if (surfaceCreated && native?.isVisible() == true && number != 0L) {
            windowNumber = number
            log.verify("pump burst window maps before its deadline", true, "windowNumber=$number")
            settleTurns = 0
            beginPhase(PumpBurstPhase.SETTLE, PUMP_BURST_DRAIN_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "pump burst window maps before its deadline",
                false,
                "created=$surfaceCreated visible=${native?.isVisible()} windowNumber=$number",
            )
            phase = PumpBurstPhase.DONE
            host.exit()
        }
    }

    private fun advanceSettle() {
        settleTurns += 1
        if (settleTurns < PUMP_BURST_SETTLE_TURNS) return
        postCurrentBurst()
    }

    private fun postCurrentBurst() {
        val size = PUMP_BURST_SIZES[burstIndex]
        val application = NSApplication(NSApplication.sharedApplication())
        receivedStates.clear()
        posted = false
        for (index in 0 until size) {
            val down = index % 2 == 0
            postMouseEvent(
                application = application,
                type = if (down) {
                    NSEventType.NSEventTypeLeftMouseDown
                } else {
                    NSEventType.NSEventTypeLeftMouseUp
                },
                windowNumber = windowNumber,
                clickCount = 1L,
                pressure = if (down) 1.0f else 0.0f,
            )
        }
        // Posting only queues the events. Delivery starts on the following pump turn.
        posted = true
        beginPhase(PumpBurstPhase.DRAINING, PUMP_BURST_DRAIN_TIMEOUT_SECONDS)
    }

    private fun advanceDraining(host: ApplicationHost) {
        val expected = expectedPumpBurstStates(PUMP_BURST_SIZES[burstIndex])
        if (receivedStates.size >= expected.size) {
            val matches = receivedStates == expected
            log.verify(
                "pump burst ${expected.size} events arrive intact and in order",
                matches,
                "received=${receivedStates.size} expected=${expected.size}",
            )
            if (matches && burstIndex + 1 < PUMP_BURST_SIZES.size) {
                burstIndex += 1
                posted = false
                settleTurns = 0
                beginPhase(PumpBurstPhase.SETTLE, PUMP_BURST_DRAIN_TIMEOUT_SECONDS)
            } else {
                phase = PumpBurstPhase.DONE
                host.exit()
            }
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "pump burst ${expected.size} events arrive intact and in order",
                false,
                "received=${receivedStates.size} expected=${expected.size}",
            )
            phase = PumpBurstPhase.DONE
            host.exit()
        }
    }

    private fun beginPhase(next: PumpBurstPhase, timeoutSeconds: Long) {
        phase = next
        phaseDeadline = System.nanoTime() + timeoutSeconds * NANOS_PER_SECOND
    }
}

private val PUMP_BURST_SIZES = listOf(257, 512)
private const val PUMP_BURST_MAPPING_TIMEOUT_SECONDS = 5L
private const val PUMP_BURST_DRAIN_TIMEOUT_SECONDS = 10L
private const val PUMP_BURST_SETTLE_TURNS = 2

private fun expectedPumpBurstStates(size: Int): List<ButtonState> =
    List(size) { index ->
        if (index % 2 == 0) ButtonState.PRESSED else ButtonState.RELEASED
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
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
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
        nativeWindow = AppKitNativeWindowLookup.onlyKadreWindow()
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
    val defaultHandle = defaultWindow.surface.current
    log.verify(
        "default policy window exposes a layer handle at creation",
        defaultHandle != null,
        "current=$defaultHandle",
    )
    val defaultNative = AppKitNativeWindowLookup.onlyKadreWindow()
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
    log.verify(
        "default policy hide/show keeps the same surface handle (no loss while open)",
        defaultWindow.surface.current == defaultHandle && defaultHandle != null,
        "current=${defaultWindow.surface.current} handle=$defaultHandle",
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
    val optOutHandle = optOutWindow.surface.current
    log.verify(
        "opt-out policy window exposes a layer handle at creation",
        optOutHandle != null,
        "current=$optOutHandle",
    )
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
    log.verify(
        "opt-out policy hide/show keeps the same surface handle (no loss while open)",
        optOutWindow.surface.current == optOutHandle && optOutHandle != null,
        "current=${optOutWindow.surface.current} handle=$optOutHandle",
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

private fun runMultiWindow(log: ScenarioLog) {
    // Capture the previously frontmost application BEFORE runBlocking: ensureLaunched() inside
    // runBlocking activates this process, so capturing in onStart would already see ourselves.
    // Only the stable process identifier is retained; the autoreleased NSRunningApplication is
    // re-acquired by pid during restore instead of being held across the scenario.
    val previousFrontmostPid = frontmostApplicationPid()
    val pointerNative = MultiWindowPointerNative(MULTI_WINDOW_MARKER)
    val loop = AppKitToolkit(pointerNative).createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(MultiWindowApplication(log, previousFrontmostPid, pointerNative))
    } finally {
        loop.close()
    }
}

/** The process identifier of the currently frontmost application, or -1 when it cannot be read. */
private fun frontmostApplicationPid(): Int {
    val frontmost = NSWorkspace(NSWorkspace.sharedWorkspace()).frontmostApplication()
    if (frontmost == MemorySegment.NULL) return -1
    return NSRunningApplication(frontmost).processIdentifier()
}

private enum class MultiWindowPhase {
    REGISTRY,
    KEY_MOUSE_A,
    SCROLL_HOVER,
    SCROLL_FALLBACK,
    ACCEPTS_FIRST_MOUSE,
    FOCUS_CROSS,
    KEYBOARD_B,
    CURSOR_A_FIRST,
    CURSOR_B,
    CURSOR_A_SECOND,
    REDRAW,
    TERMINATE_FANOUT,
    CMD_Q_FANOUT,
    PERFORM_CLOSE,
    POINTER_LOCK_PREFLIGHT,
    POINTER_LOCK_B_OWNS,
    POINTER_LOCK_A_DENIED,
    POINTER_LOCK_B_MOTION,
    POINTER_LOCK_FOCUS_RELEASE,
    POINTER_LOCK_RELEASE_SENTINEL,
    POINTER_LOCK_A_RELOCK_MOTION,
    POINTER_LOCK_A_CLEANUP,
    POINTER_LOCK_RESTORE_FOCUS,
    CLOSE_ISOLATION,
    DONE,
}

/**
 * Two real windows — main A (activating) and debug B (shown without activation) — prove that
 * registry, input, focus, cursors, redraw and close are routed per [WindowId], not per application.
 *
 * Events are recorded as (WindowId, WindowEvent) pairs so a delivery under the wrong ID cannot
 * pass silently, and every post-action wait is a deadline-based phase paced by [pace].
 */
private class MultiWindowApplication(
    private val log: ScenarioLog,
    private val previousFrontmostPid: Int,
    private val pointerNative: MultiWindowPointerNative,
) : Application {
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private val rawMotionEvents = mutableListOf<DeviceEvent.RawPointerMotion>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nativeA: NSWindow? = null
    private var nativeB: NSWindow? = null
    private var createdA: SurfaceEvent.Created? = null
    private var createdB: SurfaceEvent.Created? = null

    private var phase = MultiWindowPhase.REGISTRY
    private var phaseDeadline = 0L
    private var baseline = 0
    private var actionTaken = false
    private var subStep = 0
    private var subDeadline = 0L
    private var focusCrossedAt = 0L
    private var closeBaseline = 0
    private var cmdQKeyId: WindowId? = null
    private var cmdQKeyCode: Short? = null
    private var performCloseKeyId: WindowId? = null
    private var pointerLockPermissionDenied = false
    private var pointerLockFallbackUsed = false

    private var displayOriginX = 0.0
    private var displayOriginY = 0.0
    private var displayWidth = 0.0
    private var displayHeight = 0.0
    private var centerACg: CGPoint? = null
    private var centerBCg: CGPoint? = null
    private var registryFronted = false
    private var fallbackCg: CGPoint? = null

    @Volatile
    private var originalCursorPosition: CGPoint? = null

    @Volatile
    private var originalCursor: MemorySegment? = null

    private var restoreExecuted = false

    init {
        log.onFinish(::restoreGlobalState)
    }

    override fun onStart(host: ApplicationHost) {
        originalCursorPosition = currentCursorPosition()
        originalCursor = NSCursor.currentCursor()
        readMainDisplayBounds()

        val resultA = host.createWindow(
            WindowAttributes(
                title = MULTI_WINDOW_MAIN_TITLE,
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdA = resultA.getOrNull()
        log.verify("multi-window main A creation succeeds", createdA != null, resultA.toString())
        if (createdA == null) {
            phase = MultiWindowPhase.DONE
            host.exit()
            return
        }
        windowA = createdA
        idA = createdA.id

        val nativeA = nativeWindowTitled(MULTI_WINDOW_MAIN_TITLE)
        log.verify("multi-window main A native window found before B creation", nativeA != null)
        if (nativeA == null) {
            phase = MultiWindowPhase.DONE
            host.exit()
            return
        }
        this.nativeA = nativeA

        val resultB = host.createWindow(
            WindowAttributes(
                title = MULTI_WINDOW_DEBUG_TITLE,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdB = resultB.getOrNull()
        log.verify("multi-window debug B creation succeeds", createdB != null, resultB.toString())
        if (createdB == null) {
            phase = MultiWindowPhase.DONE
            host.exit()
            return
        }
        windowB = createdB
        idB = createdB.id
        val nativeB = nativeWindowTitled(MULTI_WINDOW_DEBUG_TITLE)
        log.verify("multi-window debug B native window found after creation", nativeB != null)
        if (nativeB == null) {
            phase = MultiWindowPhase.DONE
            host.exit()
            return
        }
        this.nativeB = nativeB

        // setPosition addresses the native frame's top-left, so budget the actual frames
        // (including title bars) rather than the requested content sizes.
        val frameA = nativeA.frame()
        val frameB = nativeB.frame()
        val placement = try {
            placeMultiWindowFrames(
                display = LogicalBounds(
                    origin = LogicalPosition(displayOriginX, displayOriginY),
                    size = LogicalSize(displayWidth, displayHeight),
                ),
                frameSizeA = LogicalSize(frameA.size.width, frameA.size.height),
                frameSizeB = LogicalSize(frameB.size.width, frameB.size.height),
            )
        } catch (error: IllegalArgumentException) {
            log.verify(
                "multi-window geometry precondition fits actual native frames on the main display",
                false,
                error.message.orEmpty(),
            )
            abort(host)
            return
        }
        log.verify(
            "multi-window geometry precondition fits actual native frames on the main display",
            true,
            "displayOrigin=$displayOriginX,$displayOriginY " +
                "displaySize=${displayWidth}x$displayHeight " +
                "frameA=${frameA.numeric()} frameB=${frameB.numeric()} " +
                "positionA=${placement.positionA} positionB=${placement.positionB}",
        )
        val moveA = createdA.chrome?.setPosition(placement.positionA)
        val moveB = createdB.chrome?.setPosition(placement.positionB)
        log.verify(
            "multi-window main A positioning succeeds",
            moveA is RequestResult.Success,
            moveA.toString(),
        )
        log.verify(
            "multi-window debug B positioning succeeds",
            moveB is RequestResult.Success,
            moveB.toString(),
        )

        beginPhase(MultiWindowPhase.REGISTRY, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
        val created = (event as? WindowEvent.Surface)?.event as? SurfaceEvent.Created ?: return
        if (window == idA) createdA = created
        if (window == idB) createdB = created
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        if (event is DeviceEvent.RawPointerMotion) rawMotionEvents += event
    }

    override fun onExit(host: ApplicationHost) {
        pointerNative.closeObserving()
        restoreGlobalState()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == MultiWindowPhase.DONE) return
        pace(host)
        when (phase) {
            MultiWindowPhase.REGISTRY -> advanceRegistry(host)
            MultiWindowPhase.KEY_MOUSE_A -> advanceKeyMouseA(host)
            MultiWindowPhase.SCROLL_HOVER -> advanceScrollHover(host)
            MultiWindowPhase.SCROLL_FALLBACK -> advanceScrollFallback(host)
            MultiWindowPhase.ACCEPTS_FIRST_MOUSE -> advanceAcceptsFirstMouse(host)
            MultiWindowPhase.FOCUS_CROSS -> advanceFocusCross(host)
            MultiWindowPhase.KEYBOARD_B -> advanceKeyboardB(host)
            MultiWindowPhase.CURSOR_A_FIRST -> advanceCursorAFirst(host)
            MultiWindowPhase.CURSOR_B -> advanceCursor(
                host,
                MultiWindowPhase.CURSOR_A_SECOND,
                centerBCg,
                { NSCursor.pointingHandCursor().address() },
                "multi-window cursor over B reads back B's own icon",
            )
            MultiWindowPhase.CURSOR_A_SECOND -> advanceCursor(
                host,
                MultiWindowPhase.REDRAW,
                centerACg,
                { NSCursor.crosshairCursor().address() },
                "multi-window cursor back over A reads back A's own icon again",
            )
            MultiWindowPhase.REDRAW -> advanceRedraw(host)
            MultiWindowPhase.TERMINATE_FANOUT -> advanceTerminateFanout(host)
            MultiWindowPhase.CMD_Q_FANOUT -> advanceCmdQFanout(host)
            MultiWindowPhase.PERFORM_CLOSE -> advancePerformCloseControl(host)
            MultiWindowPhase.POINTER_LOCK_PREFLIGHT -> advancePointerLockPreflight(host)
            MultiWindowPhase.POINTER_LOCK_B_OWNS -> advancePointerLockBOwns(host)
            MultiWindowPhase.POINTER_LOCK_A_DENIED -> advancePointerLockADenied(host)
            MultiWindowPhase.POINTER_LOCK_B_MOTION -> advancePointerLockBMotion(host)
            MultiWindowPhase.POINTER_LOCK_FOCUS_RELEASE -> advancePointerLockFocusRelease(host)
            MultiWindowPhase.POINTER_LOCK_RELEASE_SENTINEL -> advancePointerLockReleaseSentinel(host)
            MultiWindowPhase.POINTER_LOCK_A_RELOCK_MOTION -> advancePointerLockARelockMotion(host)
            MultiWindowPhase.POINTER_LOCK_A_CLEANUP -> advancePointerLockACleanup(host)
            MultiWindowPhase.POINTER_LOCK_RESTORE_FOCUS -> advancePointerLockRestoreFocus(host)
            MultiWindowPhase.CLOSE_ISOLATION -> advanceCloseIsolation(host)
            MultiWindowPhase.DONE -> Unit
        }
    }

    private fun advanceRegistry(host: ApplicationHost) {
        if (nativeA == null) nativeA = nativeWindowTitled(MULTI_WINDOW_MAIN_TITLE)
        if (nativeB == null) nativeB = nativeWindowTitled(MULTI_WINDOW_DEBUG_TITLE)
        val a = nativeA
        val b = nativeB
        if (a == null || b == null || createdA == null || createdB == null ||
            !a.isVisible() || !b.isVisible() ||
            a.windowNumber() == 0L || b.windowNumber() == 0L
        ) {
            if (System.nanoTime() >= phaseDeadline) {
                log.verify(
                    "multi-window registry phase reaches a mapped visible pair",
                    false,
                    "createdA=${createdA != null} createdB=${createdB != null} " +
                        "nativeA=${a != null} nativeB=${b != null} " +
                        "visibleA=${a?.isVisible()} visibleB=${b?.isVisible()}",
                )
                abort(host)
            }
            return
        }
        val windowA = requireNotNull(windowA)
        val windowB = requireNotNull(windowB)
        val idA = requireNotNull(idA)
        val idB = requireNotNull(idB)
        // Environment control: another application's window can cover our centers until this app
        // is active and its windows are ordered front (observed with a remote-desktop window).
        // Front the pair once, then poll the hit-test so every later input phase starts from a
        // proven frontmost, non-overlapped layout instead of racing activation.
        if (!registryFronted) {
            registryFronted = true
            val app = NSApplication(NSApplication.sharedApplication())
            app.activateIgnoringOtherApps(true)
            a.orderFrontRegardless()
            b.orderFrontRegardless()
        }
        val centerAAppKit = contentCenterAppKit(a)
        val centerBAppKit = contentCenterAppKit(b)
        val hitA = NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(centerAAppKit, 0L)
        val hitB = NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(centerBAppKit, 0L)
        if (hitA != a.windowNumber() || hitB != b.windowNumber()) {
            // Foreground can be stolen between turns (other applications, user activity), so
            // retry activation and fronting on every mismatch turn instead of relying on the
            // one-shot block above: the control waits for a calm foreground rather than racing
            // a single activation. No assertion is weakened; the hit-test must still pass.
            NSRunningApplication(NSRunningApplication.currentApplication()).activateWithOptions(
                NSApplicationActivationOptions.NSApplicationActivateAllWindows,
            )
            a.orderFrontRegardless()
            b.orderFrontRegardless()
            if (System.nanoTime() >= phaseDeadline) {
                // The detail carries the whole native state so a failure is self-attributing:
                // a tab group shows up as shared frames, identical hit results and the new tab
                // being key, while a foreign window in front shows up as a foreign hit number.
                log.verify(
                    "multi-window content centers hit-test to their own windows",
                    false,
                    "hitA=$hitA numberA=${a.windowNumber()} hitB=$hitB numberB=${b.windowNumber()} " +
                        "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} " +
                        "tabA=${a.tabbingMode().rawValue} tabB=${b.tabbingMode().rawValue} " +
                        "frameA=${a.frame().numeric()} frameB=${b.frame().numeric()} " +
                        "appActive=${NSApplication(NSApplication.sharedApplication()).isActive()}",
                )
                abort(host)
            }
            return
        }
        log.verify("multi-window windows have distinct IDs", idA != idB, "idA=$idA idB=$idB")
        val registered = host.windows()
        log.verify(
            "multi-window host registry resolves both windows by identity",
            host.window(idA) === windowA && host.window(idB) === windowB &&
                registered.any { it === windowA } && registered.any { it === windowB },
            "registered=${registered.map { it.id }}",
        )
        val layerA = createdA?.layerAddress()
        val layerB = createdB?.layerAddress()
        val currentA = (windowA.surface.current as? NativeSurface.MetalLayer)?.layer?.raw
        val currentB = (windowB.surface.current as? NativeSurface.MetalLayer)?.layer?.raw
        val nativeLayerA = NSView(a.contentView()).layer().address()
        val nativeLayerB = NSView(b.contentView()).layer().address()
        log.verify(
            "multi-window Created arrives live under each correct ID with its current surface",
            layerA != null && layerA == currentA && layerB != null && layerB == currentB,
            "createdA=$layerA currentA=$currentA createdB=$layerB currentB=$currentB idA=$idA idB=$idB",
        )
        log.verify(
            "multi-window Created layer addresses match the native content-view layers",
            layerA == nativeLayerA && layerB == nativeLayerB,
            "createdA=$layerA nativeA=$nativeLayerA createdB=$layerB nativeB=$nativeLayerB",
        )
        log.verify(
            "multi-window layer addresses are distinct",
            layerA != null && layerB != null && layerA != layerB,
            "layerA=$layerA layerB=$layerB",
        )
        log.verify(
            "multi-window A is key while B is visible but not key",
            a.isKeyWindow() && b.isVisible() && !b.isKeyWindow(),
            "keyA=${a.isKeyWindow()} visibleB=${b.isVisible()} keyB=${b.isKeyWindow()}",
        )
        val disallowed = NSWindowTabbingMode.NSWindowTabbingModeDisallowed.rawValue
        log.verify(
            "multi-window production disallows tabbing on both windows",
            a.tabbingMode().rawValue == disallowed && b.tabbingMode().rawValue == disallowed,
            "tabbingA=${a.tabbingMode().rawValue} tabbingB=${b.tabbingMode().rawValue}",
        )
        val frameA = a.frame()
        val frameB = b.frame()
        log.verify(
            "multi-window native frames do not overlap",
            !framesOverlap(frameA, frameB),
            "frameA=${frameA.numeric()} frameB=${frameB.numeric()}",
        )
        log.verify(
            "multi-window content centers hit-test to their own windows",
            true,
            "hitA=$hitA numberA=${a.windowNumber()} hitB=$hitB numberB=${b.windowNumber()}",
        )
        val fallbackAppKit = outsideAppWindowsPoint(frameA, frameB)
        val hitFallback = fallbackAppKit?.let {
            NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(it, 0L)
        }
        log.verify(
            "multi-window fallback point hit-tests outside both own windows",
            fallbackAppKit != null &&
                hitFallback != a.windowNumber() && hitFallback != b.windowNumber(),
            "fallback=$fallbackAppKit hit=$hitFallback " +
                "numberA=${a.windowNumber()} numberB=${b.windowNumber()}",
        )
        if (fallbackAppKit == null) {
            abort(host)
            return
        }
        centerACg = appKitScreenToCg(centerAAppKit)
        centerBCg = appKitScreenToCg(centerBAppKit)
        fallbackCg = appKitScreenToCg(fallbackAppKit)
        beginPhase(MultiWindowPhase.KEY_MOUSE_A, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceKeyMouseA(host: ApplicationHost) {
        val a = nativeA
        val idA = idA
        val idB = idB
        if (a == null || idA == null || idB == null) {
            log.verify("multi-window key/mouse phase has a live A", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            val application = NSApplication(NSApplication.sharedApplication())
            val number = a.windowNumber()
            postKeyEvent(application, NSEventType.NSEventTypeKeyDown, number, "a", A_KEY_CODE)
            postKeyEvent(application, NSEventType.NSEventTypeKeyUp, number, "a", A_KEY_CODE)
            val view = NSView(a.contentView())
            val bounds = view.bounds()
            val centerInWindow = view.convertPoint_toView(
                NSPoint(
                    bounds.origin.x + bounds.size.width / 2.0,
                    bounds.origin.y + bounds.size.height / 2.0,
                ),
                MemorySegment.NULL,
            )
            postMouseEvent(
                application,
                NSEventType.NSEventTypeLeftMouseDown,
                number,
                clickCount = 1L,
                pressure = 1.0f,
                location = centerInWindow,
            )
            postMouseEvent(
                application,
                NSEventType.NSEventTypeLeftMouseUp,
                number,
                clickCount = 1L,
                pressure = 0.0f,
                location = centerInWindow,
            )
            return
        }
        val since = eventsSince(baseline)
        val keysA = since.filter { it.first == idA && it.second is WindowEvent.Key }
        val keysB = since.filter { it.first == idB && it.second is WindowEvent.Key }
        val buttonsA = since.filter { it.first == idA && it.second is WindowEvent.PointerButton }
        val buttonsB = since.filter { it.first == idB && it.second is WindowEvent.PointerButton }
        val keyDownA = keysA.any { isPhysicalKey(it.second, Scancode.A, ButtonState.PRESSED) }
        val keyUpA = keysA.any { isPhysicalKey(it.second, Scancode.A, ButtonState.RELEASED) }
        val buttonDownA = buttonsA.any { isLeftButton(it.second, ButtonState.PRESSED) }
        val buttonUpA = buttonsA.any { isLeftButton(it.second, ButtonState.RELEASED) }
        if (!(keyDownA && keyUpA && buttonDownA && buttonUpA) && System.nanoTime() < phaseDeadline) {
            return
        }
        log.verify(
            "multi-window posted key down/up arrive under A only",
            keyDownA && keyUpA && keysB.isEmpty(),
            "keysA=${keysA.map { it.second }} keysB=${keysB.map { it.second }} idA=$idA idB=$idB",
        )
        log.verify(
            "multi-window explicit-window mouse down/up arrive under A only",
            buttonDownA && buttonUpA && buttonsB.isEmpty(),
            "buttonsA=${buttonsA.map { it.second }} buttonsB=${buttonsB.map { it.second }}",
        )
        // Independent geometric oracle: the click landed at the content center, so the physical
        // position is half the drawable size; no production conversion code is shared here.
        val scale = a.backingScaleFactor().coerceAtLeast(1.0)
        val bounds = NSView(a.contentView()).bounds()
        val expected = PhysicalPosition(
            (bounds.size.width / 2.0 * scale).roundToInt(),
            (bounds.size.height / 2.0 * scale).roundToInt(),
        )
        val actual = buttonsA.map { it.second }.filterIsInstance<WindowEvent.PointerButton>()
            .firstOrNull { it.state == ButtonState.PRESSED }?.position
        log.verify(
            "multi-window mouse position derives from A's view geometry",
            actual == expected,
            "expected=$expected actual=$actual",
        )
        beginPhase(MultiWindowPhase.SCROLL_HOVER, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceScrollHover(host: ApplicationHost) {
        val idA = idA
        val idB = idB
        val centerB = centerBCg
        if (idA == null || idB == null || centerB == null) {
            log.verify("multi-window scroll-hover phase has live windows and geometry", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            postLocatedScrollWheelEvent(
                NSApplication(NSApplication.sharedApplication()),
                centerB,
                SCROLL_HOVER_DELTA_X,
                SCROLL_HOVER_DELTA_Y,
            )
            return
        }
        val since = eventsSince(baseline)
        val scrollsA = since.filter { it.first == idA && it.second is WindowEvent.Scroll }
        val scrollsB = since.filter { it.first == idB && it.second is WindowEvent.Scroll }
        if (scrollsA.isEmpty() && scrollsB.isEmpty() && System.nanoTime() < phaseDeadline) return
        val distinctiveB = scrollsB.any {
            isDistinctiveScroll(it.second, SCROLL_HOVER_DELTA_X, SCROLL_HOVER_DELTA_Y)
        }
        log.verify(
            "multi-window event-time hovered scroll routes to B while A stays key",
            distinctiveB && scrollsA.isEmpty() && nativeA?.isKeyWindow() == true,
            "scrollsUnderA=${scrollsA.map { it.second }} " +
                "scrollsUnderB=${scrollsB.map { it.second }} " +
                "keyA=${nativeA?.isKeyWindow()} idA=$idA idB=$idB",
        )
        val scaleB = nativeB?.backingScaleFactor()?.coerceAtLeast(1.0) ?: 1.0
        val expectedCenter = PhysicalPosition(
            (160.0 * scaleB).roundToInt(),
            (120.0 * scaleB).roundToInt(),
        )
        val hoverPosition = scrollsB.map { it.second }.filterIsInstance<WindowEvent.Scroll>()
            .firstOrNull { isDistinctiveScroll(it, SCROLL_HOVER_DELTA_X, SCROLL_HOVER_DELTA_Y) }
            ?.position
        log.verify(
            "multi-window hovered scroll position derives from B's view geometry",
            hoverPosition == expectedCenter,
            "expected=$expectedCenter actual=$hoverPosition",
        )
        beginPhase(MultiWindowPhase.SCROLL_FALLBACK, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceScrollFallback(host: ApplicationHost) {
        val idA = idA
        val idB = idB
        val fallback = fallbackCg
        if (idA == null || idB == null || fallback == null) {
            log.verify("multi-window scroll-fallback phase has live windows and geometry", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            postLocatedScrollWheelEvent(
                NSApplication(NSApplication.sharedApplication()),
                fallback,
                SCROLL_FALLBACK_DELTA_X,
                SCROLL_FALLBACK_DELTA_Y,
            )
            return
        }
        val since = eventsSince(baseline)
        val scrollsA = since.filter { it.first == idA && it.second is WindowEvent.Scroll }
        val scrollsB = since.filter { it.first == idB && it.second is WindowEvent.Scroll }
        if (scrollsA.isEmpty() && scrollsB.isEmpty() && System.nanoTime() < phaseDeadline) return
        val distinctiveA = scrollsA.any {
            isDistinctiveScroll(it.second, SCROLL_FALLBACK_DELTA_X, SCROLL_FALLBACK_DELTA_Y)
        }
        log.verify(
            "multi-window scroll outside every own window falls back to the key window A",
            distinctiveA && scrollsB.isEmpty(),
            "scrollsUnderA=${scrollsA.map { it.second }} " +
                "scrollsUnderB=${scrollsB.map { it.second }} " +
                "keyA=${nativeA?.isKeyWindow()} idA=$idA idB=$idB",
        )
        beginPhase(MultiWindowPhase.ACCEPTS_FIRST_MOUSE, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceAcceptsFirstMouse(host: ApplicationHost) {
        val b = nativeB
        val idB = idB
        if (b == null || idB == null) {
            log.verify("multi-window acceptsFirstMouse proof has a live B", false)
            abort(host)
            return
        }
        val accepts = autoreleasePool {
            val event = NSEvent.mouseEventWithType_location_modifierFlags_timestamp_windowNumber_context_eventNumber_clickCount_pressure(
                type = NSEventType.NSEventTypeLeftMouseDown,
                location = NSPoint(EVENT_X, EVENT_Y),
                flags = NO_MODIFIERS,
                time = 0.0,
                wNum = b.windowNumber(),
                unusedPassNil = MemorySegment.NULL,
                eNum = 0L,
                cNum = 1L,
                pressure = 1.0f,
            )
            check(event != MemorySegment.NULL) {
                "AppKit could not create the acceptsFirstMouse probe event"
            }
            val contentView = NSView(b.contentView())
            ObjCRuntime.msgSend(
                ValueLayout.JAVA_BOOLEAN,
                contentView.ptr,
                ObjCRuntime.sel("acceptsFirstMouse:"),
                NSEvent(event).ptr,
            ) as Boolean
        }
        log.verify(
            "multi-window B content view accepts the activating mouse natively",
            accepts,
            "acceptsFirstMouse=$accepts idB=$idB windowNumber=${b.windowNumber()}",
        )
        beginPhase(MultiWindowPhase.FOCUS_CROSS, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceFocusCross(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        val centerB = centerBCg
        if (a == null || b == null || idA == null || idB == null || centerB == null) {
            log.verify("multi-window focus-cross phase has live windows and geometry", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            postHidLeftClick(centerB)
            return
        }
        val since = eventsSince(baseline)
        val focusedA = since.any { it.first == idA && it.second == WindowEvent.Focused(false) }
        val focusedB = since.any { it.first == idB && it.second == WindowEvent.Focused(true) }
        val nativeCrossed = !a.isKeyWindow() && b.isKeyWindow()
        val focusCrossed = focusedA && focusedB && nativeCrossed
        if (!focusCrossed) {
            if (System.nanoTime() >= phaseDeadline) {
                // Not a valid behavior RED: the injection itself failed to move focus. Diagnose
                // coordinates and HID delivery before reading anything into click delivery.
                log.verify(
                    "multi-window activating click moves focus from A to B",
                    false,
                    "focusedA=$focusedA focusedB=$focusedB nativeCrossed=$nativeCrossed " +
                        "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} " +
                        "events=${since.map { it.second }}",
                )
                abort(host)
            }
            return
        }
        if (focusCrossedAt == 0L) {
            focusCrossedAt = System.nanoTime()
            return
        }
        val buttonsB = since.filter { it.first == idB && it.second is WindowEvent.PointerButton }
        val buttonArrived = buttonsB.any { isLeftButton(it.second, ButtonState.PRESSED) } &&
            buttonsB.any { isLeftButton(it.second, ButtonState.RELEASED) }
        val settleExpired = System.nanoTime() - focusCrossedAt >= FOCUS_CLICK_SETTLE_NANOS
        if (!buttonArrived && !settleExpired && System.nanoTime() < phaseDeadline) return
        log.verify(
            "multi-window activating click delivers Focused(false) under A",
            focusedA,
            "idA=$idA events=${since.map { it.second }}",
        )
        log.verify(
            "multi-window activating click delivers Focused(true) under B",
            focusedB,
            "idB=$idB",
        )
        log.verify(
            "multi-window native key state crosses to B",
            nativeCrossed,
            "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()}",
        )
        log.verify(
            "multi-window activating click is also delivered as PointerButton under B",
            buttonArrived,
            "buttonsUnderB=${buttonsB.map { it.second }} idA=$idA idB=$idB keyB=${b.isKeyWindow()}",
        )
        beginPhase(MultiWindowPhase.KEYBOARD_B, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceKeyboardB(host: ApplicationHost) {
        val b = nativeB
        val idA = idA
        val idB = idB
        if (b == null || idA == null || idB == null) {
            log.verify("multi-window keyboard-B phase has a live B", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            val application = NSApplication(NSApplication.sharedApplication())
            val number = b.windowNumber()
            postKeyEvent(application, NSEventType.NSEventTypeKeyDown, number, "b", B_KEY_CODE)
            postKeyEvent(application, NSEventType.NSEventTypeKeyUp, number, "b", B_KEY_CODE)
            return
        }
        val since = eventsSince(baseline)
        val keysA = since.filter { it.first == idA && it.second is WindowEvent.Key }
        val keysB = since.filter { it.first == idB && it.second is WindowEvent.Key }
        val downB = keysB.any { isPhysicalKey(it.second, Scancode.B, ButtonState.PRESSED) }
        val upB = keysB.any { isPhysicalKey(it.second, Scancode.B, ButtonState.RELEASED) }
        if (!(downB && upB) && System.nanoTime() < phaseDeadline) return
        log.verify(
            "multi-window keyboard input follows the focused window B",
            downB && upB && keysA.isEmpty(),
            "keysA=${keysA.map { it.second }} keysB=${keysB.map { it.second }} " +
                "idA=$idA idB=$idB keyB=${b.isKeyWindow()}",
        )
        beginPhase(MultiWindowPhase.CURSOR_A_FIRST, MULTI_WINDOW_CURSOR_TIMEOUT_SECONDS)
    }

    private fun advanceCursorAFirst(host: ApplicationHost) {
        if (subStep == 0) {
            subStep = 1
            val resultA = windowA?.cursor?.setIcon(CursorIcon.CROSSHAIR)
            val resultB = windowB?.cursor?.setIcon(CursorIcon.POINTER)
            log.verify(
                "multi-window per-window cursor icon requests succeed",
                resultA is RequestResult.Success && resultB is RequestResult.Success,
                "A=$resultA B=$resultB",
            )
        }
        advanceCursor(
            host,
            MultiWindowPhase.CURSOR_B,
            centerACg,
            { NSCursor.crosshairCursor().address() },
            "multi-window cursor over A reads back A's own icon",
        )
    }

    private fun advanceCursor(
        host: ApplicationHost,
        next: MultiWindowPhase,
        target: CGPoint?,
        expectedAddress: () -> Long,
        label: String,
    ) {
        if (target == null) {
            log.verify(label, false, "no cursor target was computed")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            // Pointer tracking and cursor-rect updates only flow to the key window in this
            // architecture (NSTrackingActiveInKeyWindow), so the sampled window is activated
            // natively before the warp; this is harness control, not click-driven focus proof.
            val window = if (target == centerACg) nativeA else nativeB
            window?.makeKeyAndOrderFront(MemorySegment.NULL)
            warpCursor(target)
            return
        }
        val current = NSCursor.currentCursor().address()
        val expected = expectedAddress()
        if (current == expected) {
            log.verify(label, true, "current=$current")
            beginPhase(next, MULTI_WINDOW_CURSOR_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            val currentCursor = NSCursor(MemorySegment.ofAddress(current))
            val expectedCursor = NSCursor(MemorySegment.ofAddress(expected))
            val expectedAgain = expectedAddress()
            val appearance = compareCursorAppearance(currentCursor, expectedCursor)
            val repeatedFactory = compareCursorAppearance(
                expectedCursor,
                NSCursor(MemorySegment.ofAddress(expectedAgain)),
            )
            val matchingSystemIcons = listOf(
                "arrow" to NSCursor.arrowCursor(),
                "crosshair" to NSCursor.crosshairCursor(),
                "pointingHand" to NSCursor.pointingHandCursor(),
                "IBeam" to NSCursor.IBeamCursor(),
                "operationNotAllowed" to NSCursor.operationNotAllowedCursor(),
                "openHand" to NSCursor.openHandCursor(),
                "closedHand" to NSCursor.closedHandCursor(),
            ).mapNotNull { (name, pointer) ->
                name.takeIf { compareCursorAppearance(currentCursor, NSCursor(pointer)).matches }
            }
            val mouse = NSEvent.mouseLocation()
            val hit = NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(mouse, 0L)
            log.verify(
                label,
                false,
                "current=$current expected=$expected expectedAgain=$expectedAgain " +
                    "sameAppearance=${appearance.matches} $appearance " +
                    "factorySameAddress=${expected == expectedAgain} " +
                    "factorySameAppearance=${repeatedFactory.matches} " +
                    "matchingSystemIcons=$matchingSystemIcons mouse=$mouse hit=$hit " +
                    "keyA=${nativeA?.isKeyWindow()} keyB=${nativeB?.isKeyWindow()} " +
                    "numberA=${nativeA?.windowNumber()} numberB=${nativeB?.windowNumber()}",
            )
            abort(host)
        }
    }

    private fun advanceRedraw(host: ApplicationHost) {
        val idA = idA
        val idB = idB
        if (idA == null || idB == null) {
            log.verify("multi-window redraw phase has live window IDs", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            // Re-activate B so the close-isolation phase closes the current key window, as briefed.
            nativeB?.makeKeyAndOrderFront(MemorySegment.NULL)
            windowA?.requestRedraw()
            windowA?.requestRedraw()
            windowB?.requestRedraw()
            return
        }
        val since = eventsSince(baseline)
        val redrawsA = since.count { it.first == idA && it.second == WindowEvent.RedrawRequested }
        val redrawsB = since.count { it.first == idB && it.second == WindowEvent.RedrawRequested }
        if (redrawsA >= 1 && redrawsB >= 1) {
            if (subDeadline == 0L) {
                // Let a few more turns pass: a repeated request must not produce a second event.
                subDeadline = System.nanoTime() + REDRAW_SETTLE_NANOS
                return
            }
            if (System.nanoTime() < subDeadline) return
            log.verify(
                "multi-window redraw requests coalesce to exactly one RedrawRequested per ID",
                redrawsA == 1 && redrawsB == 1,
                "redrawsA=$redrawsA redrawsB=$redrawsB idA=$idA idB=$idB",
            )
            beginPhase(MultiWindowPhase.TERMINATE_FANOUT, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "multi-window redraw requests coalesce to exactly one RedrawRequested per ID",
                false,
                "redrawsA=$redrawsA redrawsB=$redrawsB idA=$idA idB=$idB",
            )
            abort(host)
        }
    }

    /**
     * Task 2 control: the application terminate delegate already fans out to every open window via
     * `AppKitHost.requestCloseFromApplication`. Exactly one CloseRequested delta under EACH ID with
     * both windows alive. GREEN before and after the Cmd-Q fix; it pins the fan-out path the fix
     * reuses rather than adding a second one.
     */
    private fun advanceTerminateFanout(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        if (a == null || b == null || idA == null || idB == null) {
            log.verify("multi-window terminate-fanout phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            NSApplication(NSApplication.sharedApplication()).terminate(MemorySegment.NULL)
            return
        }
        val since = eventsSince(baseline)
        val closesA = since.count { it.first == idA && it.second == WindowEvent.CloseRequested }
        val closesB = since.count { it.first == idB && it.second == WindowEvent.CloseRequested }
        if ((closesA == 0 || closesB == 0) && System.nanoTime() < phaseDeadline) return
        log.verify(
            "multi-window NSApplication.terminate fans out exactly one CloseRequested under each ID",
            closesA == 1 && closesB == 1,
            "closesA=$closesA closesB=$closesB idA=$idA idB=$idB",
        )
        log.verify(
            "multi-window terminate fan-out keeps both windows open",
            host.window(idA) != null && host.window(idB) != null && a.isVisible() && b.isVisible(),
            "visibleA=${a.isVisible()} visibleB=${b.isVisible()}",
        )
        beginPhase(MultiWindowPhase.CMD_Q_FANOUT, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * Task 2 behavioral proof: keyboard Cmd-Q on the key window must request close on EVERY open
     * window through the single host callback, not only on the key window. The logical q/Q Key stays
     * enqueued first and only under the key window. Before the production fix the other window's
     * close delta is zero — the intended behavioral RED. A behavior failure is logged and the machine
     * continues so the remaining controls and characterizations still run in the same process; a
     * harness failure (no key window or no logical q/Q keycode) aborts instead, because that is not a
     * valid behavior RED.
     */
    private fun advanceCmdQFanout(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        if (a == null || b == null || idA == null || idB == null) {
            log.verify("multi-window Cmd-Q fan-out phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            val keyWindow = when {
                a.isKeyWindow() -> a
                b.isKeyWindow() -> b
                else -> null
            }
            if (keyWindow == null) {
                // Harness control, not an assertion: foreign activity can move focus between
                // turns, so re-front B and retry within the deadline instead of racing a single
                // key-state read. A key window must exist before the post for a valid proof.
                NSApplication(NSApplication.sharedApplication()).activateIgnoringOtherApps(true)
                b.makeKeyAndOrderFront(MemorySegment.NULL)
                if (System.nanoTime() >= phaseDeadline) {
                    log.verify(
                        "multi-window Cmd-Q fan-out phase finds a key window",
                        false,
                        "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()}",
                    )
                    abort(host)
                }
                return
            }
            val keyCode = computeCommandQKeyCode()
            if (keyCode == null) {
                log.verify("multi-window Cmd-Q finds a keycode translating to logical q/Q", false)
                abort(host)
                return
            }
            actionTaken = true
            cmdQKeyId = if (keyWindow === a) idA else idB
            cmdQKeyCode = keyCode
            baseline = events.size
            postKeyEvent(
                application = NSApplication(NSApplication.sharedApplication()),
                type = NSEventType.NSEventTypeKeyDown,
                windowNumber = keyWindow.windowNumber(),
                characters = "q",
                keyCode = keyCode,
                modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
            )
            return
        }
        val keyId = cmdQKeyId ?: return
        val otherId = if (keyId == idA) idB else idA
        val since = eventsSince(baseline)
        val closesKey = since.count { it.first == keyId && it.second == WindowEvent.CloseRequested }
        val closesOther = since.count { it.first == otherId && it.second == WindowEvent.CloseRequested }
        if (closesKey == 0 && closesOther == 0) {
            if (System.nanoTime() < phaseDeadline) return
        } else if (subDeadline == 0L) {
            // A correct fan-out enqueues both legs synchronously in the same dispatch turn; leave a
            // short settle so the proof is never judged mid-delivery, then evaluate. This also
            // bounds the intended RED's wait for the other-window close that never arrives pre-fix.
            subDeadline = System.nanoTime() + CLOSE_FANOUT_SETTLE_NANOS
            return
        } else if (System.nanoTime() < subDeadline) {
            return
        }
        val keysKey = since.filter { it.first == keyId && it.second is WindowEvent.Key }
        val keysOther = since.filter { it.first == otherId && it.second is WindowEvent.Key }
        val expectedPhysical = cmdQKeyCode?.let(::physicalKey)
        val keyQ = keysKey.any { event ->
            (event.second as? WindowEvent.Key)?.let { key ->
                key.physical == expectedPhysical && key.state == ButtonState.PRESSED &&
                    (key.logical == Key.Character('q') || key.logical == Key.Character('Q'))
            } == true
        }
        log.verify(
            "multi-window Cmd-Q enqueues the logical q/Q Key under the key window only",
            keyQ && keysOther.isEmpty(),
            "keysKey=${keysKey.map { it.second }} keysOther=${keysOther.map { it.second }} " +
                "keyId=$keyId otherId=$otherId expectedPhysical=$expectedPhysical",
        )
        log.verify(
            "multi-window Cmd-Q fans out exactly one CloseRequested under each open window",
            closesKey == 1 && closesOther == 1,
            "closesKey=$closesKey closesOther=$closesOther keyId=$keyId otherId=$otherId " +
                "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} events=${since.map { it.second }}",
        )
        log.verify(
            "multi-window Cmd-Q fan-out keeps both windows open",
            host.window(idA) != null && host.window(idB) != null &&
                a.isVisible() && b.isVisible(),
            "visibleA=${a.isVisible()} visibleB=${b.isVisible()}",
        )
        beginPhase(MultiWindowPhase.PERFORM_CLOSE, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * Task 2 control: `performClose`/`windowShouldClose:` stays per-window. Exactly one
     * CloseRequested under the target window's ID and zero under the other pins that the Cmd-Q
     * fan-out did not leak into the per-window close path. GREEN before and after the fix.
     */
    private fun advancePerformCloseControl(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        if (a == null || b == null || idA == null || idB == null) {
            log.verify("multi-window perform-close phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            // Harness control: the control closes the key window, and B is the designated key
            // window for every Task 2 phase (REDRAW fronts it). Re-front B when foreign activity
            // moved focus during the previous phase so the control never races a key-state read.
            if (!b.isKeyWindow()) {
                NSApplication(NSApplication.sharedApplication()).activateIgnoringOtherApps(true)
                b.makeKeyAndOrderFront(MemorySegment.NULL)
                if (System.nanoTime() >= phaseDeadline) {
                    log.verify(
                        "multi-window perform-close phase finds a key window",
                        false,
                        "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()}",
                    )
                    abort(host)
                }
                return
            }
            actionTaken = true
            performCloseKeyId = idB
            baseline = events.size
            b.performClose(MemorySegment.NULL)
            return
        }
        val keyId = performCloseKeyId ?: return
        val otherId = if (keyId == idA) idB else idA
        val since = eventsSince(baseline)
        val closesKey = since.count { it.first == keyId && it.second == WindowEvent.CloseRequested }
        val closesOther = since.count { it.first == otherId && it.second == WindowEvent.CloseRequested }
        if (closesKey == 0) {
            if (System.nanoTime() < phaseDeadline) return
        } else if (subDeadline == 0L) {
            // Let a few more turns pass: a fan-out leak would deliver under the other ID as well.
            subDeadline = System.nanoTime() + CLOSE_FANOUT_SETTLE_NANOS
            return
        } else if (System.nanoTime() < subDeadline) {
            return
        }
        log.verify(
            "multi-window performClose delivers exactly one CloseRequested under the target window only",
            closesKey == 1 && closesOther == 0,
            "closesKey=$closesKey closesOther=$closesOther keyId=$keyId otherId=$otherId",
        )
        log.verify(
            "multi-window performClose keeps both windows open",
            host.window(idA) != null && host.window(idB) != null &&
                a.isVisible() && b.isVisible(),
            "visibleA=${a.isVisible()} visibleB=${b.isVisible()}",
        )
        beginPhase(MultiWindowPhase.POINTER_LOCK_PREFLIGHT, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * Task 2 pointer-lock coexistence characterization; no production change is expected. The
     * preflight makes the permission state explicit: when Input Monitoring is denied, both windows
     * must fail with Platform and stay unlocked, and the granted phases are skipped with an explicit
     * label rather than silently passing.
     */
    private fun advancePointerLockPreflight(host: ApplicationHost) {
        val lockA = windowA?.pointerLock
        val lockB = windowB?.pointerLock
        if (lockA == null || lockB == null || idA == null || idB == null) {
            log.verify("multi-window pointer-lock preflight has both window locks", false)
            abort(host)
            return
        }
        if (CGListenOnlyEventTap.preflight() == EventTapPermissionState.Denied) {
            pointerLockPermissionDenied = true
            val deniedA = lockA.setLocked(true)
            val deniedB = lockB.setLocked(true)
            log.verify(
                "multi-window pointer-lock permission denial is explicit on both windows",
                deniedA is RequestResult.Failure && deniedA.error is RequestError.Platform &&
                    !lockA.isLocked &&
                    deniedB is RequestResult.Failure && deniedB.error is RequestError.Platform &&
                    !lockB.isLocked,
                "A=$deniedA B=$deniedB",
            )
            log.verify(
                "multi-window pointer-lock granted phases skipped: Input Monitoring permission denied",
                true,
            )
            beginPhase(
                MultiWindowPhase.POINTER_LOCK_RESTORE_FOCUS,
                MULTI_WINDOW_PHASE_TIMEOUT_SECONDS,
            )
            return
        }
        log.verify("multi-window pointer-lock preflight reports Input Monitoring granted", true)
        pointerNative.startObserving()
        beginPhase(MultiWindowPhase.POINTER_LOCK_B_OWNS, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advancePointerLockBOwns(host: ApplicationHost) {
        val lockB = windowB?.pointerLock
        val idB = idB
        if (lockB == null || idB == null) {
            log.verify("multi-window pointer-lock B-owns phase has a live B lock", false)
            abort(host)
            return
        }
        val locked = lockB.setLocked(true)
        log.verify(
            "multi-window pointer lock B acquires the lock while key",
            locked is RequestResult.Success && lockB.isLocked,
            "result=$locked isLocked=${lockB.isLocked} idB=$idB",
        )
        if (locked is RequestResult.Failure || !lockB.isLocked) {
            abort(host)
            return
        }
        beginPhase(MultiWindowPhase.POINTER_LOCK_A_DENIED, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    private fun advancePointerLockADenied(host: ApplicationHost) {
        val lockA = windowA?.pointerLock
        val lockB = windowB?.pointerLock
        if (lockA == null || lockB == null) {
            log.verify("multi-window pointer-lock A-denied phase has both window locks", false)
            abort(host)
            return
        }
        val second = lockA.setLocked(true)
        log.verify(
            "multi-window second window lock request reports Invalid while B owns the lock",
            second is RequestResult.Failure && second.error is RequestError.Invalid &&
                !lockA.isLocked && lockB.isLocked,
            "result=$second isLockedA=${lockA.isLocked} isLockedB=${lockB.isLocked}",
        )
        beginPhase(MultiWindowPhase.POINTER_LOCK_B_MOTION, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * Focus crossing to A must release B's lock through the focus-loss delegate path within the
     * deadline — never through an explicit unlock in this proof. When the HID click during the lock
     * does not move focus, the documented fallback makes A key natively, which travels the same
     * delegate path; the fallback is logged when used.
     */
    private fun advancePointerLockFocusRelease(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        val lockA = windowA?.pointerLock
        val lockB = windowB?.pointerLock
        val centerA = centerACg
        if (a == null || b == null || idA == null || idB == null || lockA == null || lockB == null ||
            centerA == null
        ) {
            log.verify(
                "multi-window pointer-lock focus-release phase has live windows and geometry",
                false,
            )
            abort(host)
            return
        }
        if (!actionTaken) {
            // Precondition for a valid proof: B is key and still owns the lock. Foreign focus
            // theft would already have released B through this same focus-loss delegate path,
            // which invalidates this run's proof rather than indicating a production defect; the
            // failure is logged honestly and the machine continues with the remaining phases.
            if (!b.isKeyWindow() || !lockB.isLocked) {
                log.verify(
                    "multi-window pointer-lock focus-release precondition: B key and owning the lock",
                    false,
                    "keyB=${b.isKeyWindow()} isLockedB=${lockB.isLocked} " +
                        "environmental focus theft before the proof invalidated this run",
                )
                beginPhase(MultiWindowPhase.POINTER_LOCK_A_CLEANUP, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
                return
            }
            actionTaken = true
            baseline = events.size
            postHidLeftClick(centerA)
            return
        }
        val since = eventsSince(baseline)
        val aKey = a.isKeyWindow()
        val bKey = b.isKeyWindow()
        val bLocked = lockB.isLocked
        val nativeCrossed = aKey && !bKey
        val released = !bLocked
        val focusedA = since.any { it.first == idA && it.second == WindowEvent.Focused(true) }
        val focusedB = since.any { it.first == idB && it.second == WindowEvent.Focused(false) }
        val success = nativeCrossed && released && focusedA && focusedB
        val observedAt = System.nanoTime()
        if (success && observedWithinDeadline(observedAt, phaseDeadline)) {
            log.verify(
                "multi-window focus cross to A releases B's pointer lock within the deadline",
                true,
                "fallbackUsed=$pointerLockFallbackUsed idA=$idA idB=$idB",
            )
            log.verify(
                "multi-window focus-loss release leaves both windows unlocked",
                !lockA.isLocked && !lockB.isLocked,
                "isLockedA=${lockA.isLocked} isLockedB=${lockB.isLocked}",
            )
            beginPhase(MultiWindowPhase.POINTER_LOCK_RELEASE_SENTINEL, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
            return
        }
        if (observedAt < phaseDeadline) return
        // Deadline reached. A success first observed only now is late and fails the proof; the
        // documented fallback applies only when no focus cross happened at all (injection flake).
        if (success) {
            log.verify(
                "multi-window focus cross to A releases B's pointer lock within the deadline",
                false,
                "late success observed after deadline observedAt=$observedAt phaseDeadline=$phaseDeadline " +
                    "nativeCrossed=$nativeCrossed released=$released focusedA=$focusedA focusedB=$focusedB",
            )
            abort(host)
            return
        }
        if (!pointerLockFallbackUsed && allowsPointerLockFallback(aKey, bKey, bLocked, focusedA, focusedB)) {
            pointerLockFallbackUsed = true
            log.verify(
                "multi-window pointer-lock HID click during lock did not cross focus; " +
                    "using the makeKeyAndOrderFront fallback (same delegate path)",
                true,
                "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} isLockedB=${lockB.isLocked}",
            )
            a.makeKeyAndOrderFront(MemorySegment.NULL)
            phaseDeadline = System.nanoTime() + MULTI_WINDOW_PHASE_TIMEOUT_SECONDS * NANOS_PER_SECOND
            return
        }
        log.verify(
            "multi-window focus cross to A releases B's pointer lock within the deadline",
            false,
            "nativeCrossed=$nativeCrossed released=$released focusedA=$focusedA focusedB=$focusedB " +
                "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} isLockedB=${lockB.isLocked} " +
                "events=${since.map { it.second }}",
        )
        abort(host)
    }

    /**
     * While the debug window B owns the lock, marked raw-motion injections must reach the
     * application with the expected summed deltas. The marker-filtering [MultiWindowPointerNative]
     * keeps the proof deterministic even if real hardware moves during the run.
     */
    private fun advancePointerLockBMotion(host: ApplicationHost) {
        val lockB = windowB?.pointerLock
        if (lockB == null) {
            log.verify("multi-window pointer-lock B-motion phase has a live B lock", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            if (!lockB.isLocked) {
                // Environmental focus theft already released B; the focus-release phase owns the
                // invalidation reporting, so this proof stops with an honest failure instead of
                // being skipped silently.
                log.verify(
                    "multi-window pointer-lock B-motion precondition: B still owns the lock",
                    false,
                    "isLockedB=${lockB.isLocked} environmental focus theft before the motion proof",
                )
                beginPhase(MultiWindowPhase.POINTER_LOCK_FOCUS_RELEASE, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
                return
            }
            actionTaken = true
            rawMotionEvents.clear()
            pointerNative.clearObservations()
            postMarkedRawMotion(7L, -3L)
            postMarkedRawMotion(-2L, 5L)
            return
        }
        val dx = rawMotionEvents.sumOf { it.dx }
        val dy = rawMotionEvents.sumOf { it.dy }
        val delivered = rawMotionEvents.isNotEmpty() &&
            abs(dx - 5.0) < 0.0001 && abs(dy - 2.0) < 0.0001
        val observedAt = System.nanoTime()
        if (delivered && observedWithinDeadline(observedAt, phaseDeadline)) {
            log.verify(
                "multi-window pointer lock B delivers marked raw motion with the expected sum",
                true,
                "events=${rawMotionEvents.size} dx=$dx dy=$dy raw=$rawMotionEvents",
            )
            beginPhase(MultiWindowPhase.POINTER_LOCK_FOCUS_RELEASE, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
            return
        }
        if (observedAt < phaseDeadline) return
        log.verify(
            "multi-window pointer lock B delivers marked raw motion with the expected sum",
            false,
            "timeout events=${rawMotionEvents.size} dx=$dx dy=$dy raw=$rawMotionEvents",
        )
        abort(host)
    }

    /**
     * After the focus-loss release, a marked sentinel must round-trip through the independent
     * observer tap while the application receives no [DeviceEvent.RawPointerMotion] across a
     * bounded settling window. The observer proof is required: an empty application queue alone
     * would not show the sentinel actually occurred.
     */
    private fun advancePointerLockReleaseSentinel(host: ApplicationHost) {
        if (!actionTaken) {
            actionTaken = true
            rawMotionEvents.clear()
            pointerNative.clearObservations()
            postMarkedRawMotion(100L, 100L)
            return
        }
        if (!pointerNative.hasObserved(100L, 100L)) {
            if (System.nanoTime() < phaseDeadline) return
            log.verify(
                "multi-window pointer-lock post-release sentinel reaches the independent observer",
                false,
                "timeout; the marked sentinel never round-tripped through the independent tap",
            )
            abort(host)
            return
        }
        if (subStep == 0) {
            subStep = 1
            subDeadline = System.nanoTime() + POINTER_MOTION_SETTLE_NANOS
            return
        }
        if (System.nanoTime() < subDeadline) return
        log.verify(
            "multi-window pointer-lock post-release sentinel reaches the independent observer",
            true,
        )
        log.verify(
            "multi-window pointer-lock post-release sentinel produces no application raw motion",
            rawMotionEvents.isEmpty(),
            "raw=$rawMotionEvents",
        )
        beginPhase(MultiWindowPhase.POINTER_LOCK_A_RELOCK_MOTION, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * After the other window A explicitly relocks, fresh marked injections must deliver fresh
     * sums. The exact totals prove no pre-relock leakage: the released sentinel (100,100) or the
     * B-era motion (5,2) would change them if any pending state had survived the release.
     */
    private fun advancePointerLockARelockMotion(host: ApplicationHost) {
        val lockA = windowA?.pointerLock
        if (lockA == null) {
            log.verify("multi-window pointer-lock A-relock-motion phase has a live A lock", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            val relocked = lockA.setLocked(true)
            log.verify(
                "multi-window pointer lock A explicitly relocks after the focus release",
                relocked is RequestResult.Success && lockA.isLocked,
                "result=$relocked isLocked=${lockA.isLocked}",
            )
            if (relocked is RequestResult.Failure || !lockA.isLocked) {
                abort(host)
                return
            }
            actionTaken = true
            rawMotionEvents.clear()
            pointerNative.clearObservations()
            postMarkedRawMotion(6L, -8L)
            postMarkedRawMotion(-1L, 3L)
            return
        }
        val dx = rawMotionEvents.sumOf { it.dx }
        val dy = rawMotionEvents.sumOf { it.dy }
        val delivered = rawMotionEvents.isNotEmpty() &&
            abs(dx - 5.0) < 0.0001 && abs(dy + 5.0) < 0.0001
        val observedAt = System.nanoTime()
        if (delivered && observedWithinDeadline(observedAt, phaseDeadline)) {
            log.verify(
                "multi-window pointer lock A delivers fresh marked raw motion after relock without leakage",
                true,
                "events=${rawMotionEvents.size} dx=$dx dy=$dy raw=$rawMotionEvents",
            )
            beginPhase(MultiWindowPhase.POINTER_LOCK_A_CLEANUP, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
            return
        }
        if (observedAt < phaseDeadline) return
        log.verify(
            "multi-window pointer lock A delivers fresh marked raw motion after relock without leakage",
            false,
            "timeout events=${rawMotionEvents.size} dx=$dx dy=$dy raw=$rawMotionEvents",
        )
        abort(host)
    }

    /** Posts a marked mouse-moved at the current cursor location with preset unaccelerated deltas. */
    private fun postMarkedRawMotion(dx: Long, dy: Long) {
        val location = appKitScreenToCg(NSEvent.mouseLocation())
        val source = CGEventSourceCreate(CGEventSourceStateID.kCGEventSourceStatePrivate)
        check(source != MemorySegment.NULL) { "CGEventSourceCreate returned null" }
        val event = try {
            CGEventCreateMouseEvent(
                source,
                CGEventType.kCGEventMouseMoved,
                location,
                CGMouseButton.kCGMouseButtonLeft,
            )
        } finally {
            CFRelease(source)
        }
        check(event != MemorySegment.NULL) { "CGEventCreateMouseEvent returned null" }
        try {
            CGEventSetIntegerValueField(event, CGEventField.kCGEventSourceUserData, MULTI_WINDOW_MARKER)
            CGEventSetIntegerValueField(event, CGEventField.kCGEventUnacceleratedPointerMovementX, dx)
            CGEventSetIntegerValueField(event, CGEventField.kCGEventUnacceleratedPointerMovementY, dy)
            CGEventPost(CGEventTapLocation.kCGHIDEventTap, event)
        } finally {
            CFRelease(event)
        }
    }

    private fun advancePointerLockACleanup(host: ApplicationHost) {
        val lockA = windowA?.pointerLock
        if (lockA == null) {
            log.verify("multi-window pointer-lock A-cleanup phase has a live A lock", false)
            abort(host)
            return
        }
        val locked = lockA.setLocked(true)
        val lockOk = locked is RequestResult.Success && lockA.isLocked
        val unlocked = lockA.setLocked(false)
        val unlockOk = unlocked is RequestResult.Success && !lockA.isLocked
        log.verify(
            "multi-window pointer lock A locks and unlocks for cleanup after the focus release",
            lockOk && unlockOk,
            "locked=$locked unlocked=$unlocked isLocked=${lockA.isLocked}",
        )
        if (!lockOk || !unlockOk) {
            abort(host)
            return
        }
        beginPhase(MultiWindowPhase.POINTER_LOCK_RESTORE_FOCUS, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
    }

    /**
     * Leaves focus on B so Task 1's CLOSE_ISOLATION still closes the current key window. Runs in
     * both permission branches; in the denied branch no lock was ever taken.
     */
    private fun advancePointerLockRestoreFocus(host: ApplicationHost) {
        val b = nativeB
        if (b == null) {
            log.verify("multi-window pointer-lock restore-focus phase has a live B", false)
            abort(host)
            return
        }
        if (b.isKeyWindow()) {
            log.verify(
                "multi-window focus restored to B for close isolation",
                true,
                "permissionDenied=$pointerLockPermissionDenied fallbackUsed=$pointerLockFallbackUsed",
            )
            beginPhase(MultiWindowPhase.CLOSE_ISOLATION, MULTI_WINDOW_PHASE_TIMEOUT_SECONDS)
            return
        }
        // Harness control, mirroring the REGISTRY phase: foreign activity can hold foreground, so
        // retry activation and fronting every turn instead of racing a single key-state read.
        NSApplication(NSApplication.sharedApplication()).activateIgnoringOtherApps(true)
        b.makeKeyAndOrderFront(MemorySegment.NULL)
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "multi-window focus restored to B for close isolation",
                false,
                "keyB=${b.isKeyWindow()} appActive=${NSApplication(NSApplication.sharedApplication()).isActive()}",
            )
            abort(host)
        }
    }

    private fun advanceCloseIsolation(host: ApplicationHost) {
        val a = nativeA
        val windowA = windowA
        val idA = idA
        val idB = idB
        if (a == null || windowA == null || idA == null || idB == null) {
            log.verify("multi-window close-isolation phase has a live A", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            // B is the current key window after FOCUS_CROSS; close it and prove A survives alone.
            windowB?.close()
            closeBaseline = events.size
            return
        }
        if (subStep == 0) {
            val registryCleared = host.window(idB) == null
            val registered = host.windows()
            val onlyA = registered.isNotEmpty() && registered.all { it === windowA }
            val aKey = a.isKeyWindow()
            if (!registryCleared || !onlyA) {
                if (System.nanoTime() >= phaseDeadline) {
                    log.verify(
                        "multi-window closing the key window B leaves only A registered",
                        false,
                        "registryCleared=$registryCleared onlyA=$onlyA " +
                            "registered=${registered.map { it.id }} idA=$idA idB=$idB",
                    )
                    abort(host)
                }
                return
            }
            log.verify("multi-window host registry drops the closed B", registryCleared, "idB=$idB")
            log.verify(
                "multi-window only A remains registered",
                onlyA,
                "registered=${registered.map { it.id }}",
            )
            // AppKit assigns no key window when the key window is closed programmatically on this
            // system (reproduced with raw NSWindows, no kadre code), so promotion is conditional:
            // pin that AppKit never promotes a wrong window, and record what it actually did.
            val appKeyPtr = NSApplication(NSApplication.sharedApplication()).keyWindow().address()
            log.verify(
                "multi-window AppKit promotes no wrong window after B closes",
                appKeyPtr == 0L || appKeyPtr == a.ptr.address(),
                "appKeyPtr=$appKeyPtr ptrA=${a.ptr.address()} keyA=$aKey",
            )
            subStep = 1
            baseline = events.size
            phaseDeadline = System.nanoTime() + MULTI_WINDOW_PHASE_TIMEOUT_SECONDS * NANOS_PER_SECOND
            windowA.requestRedraw()
            windowA.chrome?.title = MULTI_WINDOW_RENAMED_TITLE
            return
        }
        val since = eventsSince(baseline)
        val redrawA = since.any { it.first == idA && it.second == WindowEvent.RedrawRequested }
        val title = autoreleasePool { a.titleAsString() }
        val titleOk = title == MULTI_WINDOW_RENAMED_TITLE
        val visibleOk = a.isVisible()
        if ((!redrawA || !titleOk || !visibleOk) && System.nanoTime() < phaseDeadline) return
        log.verify("multi-window survivor A still requests redraw", redrawA, "idA=$idA")
        log.verify(
            "multi-window survivor A title round-trips natively",
            titleOk,
            "title=$title",
        )
        log.verify("multi-window survivor A stays natively visible", visibleOk, "visible=$visibleOk")
        val sinceCloseB = events.subList(closeBaseline, events.size).filter { it.first == idB }
        val lostB = sinceCloseB.count { (it.second as? WindowEvent.Surface)?.event is SurfaceEvent.Lost }
        log.verify(
            "multi-window closing B delivers exactly one terminal Lost and nothing after it",
            sinceCloseB.size == 1 && lostB == 1,
            "sinceClose=${sinceCloseB.map { it.second }} idB=$idB",
        )
        // The survivor remains key-eligible: native activation succeeds after B's close.
        a.makeKeyAndOrderFront(MemorySegment.NULL)
        log.verify(
            "multi-window survivor A accepts key status natively",
            a.isKeyWindow(),
            "keyA=${a.isKeyWindow()}",
        )
        phase = MultiWindowPhase.DONE
        host.exit()
    }

    private fun beginPhase(next: MultiWindowPhase, timeoutSeconds: Long) {
        phase = next
        actionTaken = false
        subStep = 0
        subDeadline = 0L
        focusCrossedAt = 0L
        phaseDeadline = System.nanoTime() + timeoutSeconds * NANOS_PER_SECOND
    }

    private fun abort(host: ApplicationHost) {
        phase = MultiWindowPhase.DONE
        host.exit()
    }

    private fun eventsSince(baseline: Int): List<Pair<WindowId, WindowEvent>> =
        if (baseline >= events.size) emptyList() else events.subList(baseline, events.size)

    private fun readMainDisplayBounds() {
        Arena.ofConfined().use { arena ->
            val bounds = CGDisplayBoundsTyped(arena, CGMainDisplayID())
            // Copy the values out: the struct view does not outlive the confined arena.
            displayOriginX = bounds.origin.x
            displayOriginY = bounds.origin.y
            displayWidth = bounds.size.width
            displayHeight = bounds.size.height
        }
    }

    /** AppKit bottom-left screen space to CoreGraphics top-left main-display space. */
    private fun appKitScreenToCg(point: NSPoint): CGPoint =
        CGPoint(point.x - displayOriginX, displayOriginY + displayHeight - point.y)

    private fun contentCenterAppKit(window: NSWindow): NSPoint = autoreleasePool {
        val view = NSView(window.contentView())
        val bounds = view.bounds()
        val centerInView = NSPoint(
            bounds.origin.x + bounds.size.width / 2.0,
            bounds.origin.y + bounds.size.height / 2.0,
        )
        val centerInWindow = view.convertPoint_toView(centerInView, MemorySegment.NULL)
        window.convertPointToScreen(centerInWindow)
    }

    /** A main-display point outside both own frames, away from the menu bar and the Dock. */
    private fun outsideAppWindowsPoint(frameA: NSRect, frameB: NSRect): NSPoint? {
        val candidates = listOf(
            NSPoint(15.0, displayHeight / 2.0),
            NSPoint(displayWidth - 15.0, displayHeight / 2.0),
            NSPoint(displayWidth / 2.0, displayHeight / 2.0),
        )
        return candidates.firstOrNull { point ->
            point.y > 40.0 && point.y < displayHeight - 40.0 &&
                !pointNearFrame(point, frameA) && !pointNearFrame(point, frameB)
        }
    }

    private fun pointNearFrame(point: NSPoint, frame: NSRect): Boolean {
        val margin = 20.0
        return point.x >= frame.origin.x - margin &&
            point.x <= frame.origin.x + frame.size.width + margin &&
            point.y >= frame.origin.y - margin &&
            point.y <= frame.origin.y + frame.size.height + margin
    }

    /**
     * Idempotent restore of the global state this scenario perturbs: the user's cursor image and
     * position, and the application that was frontmost before the scenario activated itself.
     * Registered on both onExit and log.onFinish; the guard makes the second invocation a no-op,
     * and because log.finish() always invokes the cleanup, the restore assertions below are
     * emitted exactly once per run — the scenario cannot pass without executing the restore.
     *
     * Both registration points run on the main thread, but the watchdog timeout path invokes
     * log.finish() from its own thread: that case is detected and reported, and the AppKit calls
     * are skipped rather than made off-main or allowed to crash the watchdog thread. Failures
     * are reported through the scenario log, never swallowed.
     */
    private fun restoreGlobalState() {
        if (restoreExecuted) return
        restoreExecuted = true
        if (!NSThread.isMainThread()) {
            log.verify(
                "multi-window restore executes on the main thread",
                false,
                "invoked off-main (watchdog timeout path); AppKit restore calls were skipped " +
                    "rather than made off-main",
            )
            return
        }
        bestEffortPointerUnlock()
        var cursorDetail = "cursor image and position restored"
        val cursorOk = try {
            restoreUserCursor()
        } catch (error: Throwable) {
            cursorDetail = "${error::class.simpleName}: ${error.message}"
            false
        }
        log.verify(
            "multi-window restore returns the user cursor",
            cursorOk,
            if (cursorOk) cursorDetail else cursorDetail.ifEmpty { "nothing was captured to restore" },
        )
        var appDetail = "previousPid=$previousFrontmostPid"
        val appOk = try {
            activatePreviousFrontmostApplication()
        } catch (error: Throwable) {
            appDetail = "previousPid=$previousFrontmostPid ${error::class.simpleName}: ${error.message}"
            false
        }
        log.verify(
            "multi-window restore re-activates the previously frontmost application",
            appOk,
            "$appDetail frontmostPidNow=${frontmostApplicationPid()}",
        )
    }

    /**
     * Best-effort pointer-lock release so the scenario never leaves the process pointer-
     * disassociated; the pointer-lock manager's own close remains the backstop. Runs only on the
     * main thread from [restoreGlobalState].
     */
    private fun bestEffortPointerUnlock() {
        for (lock in listOf(windowA?.pointerLock, windowB?.pointerLock)) {
            if (lock == null || !lock.isLocked) continue
            try {
                lock.setLocked(false)
            } catch (_: Throwable) {
                // Best-effort only; a failure here must not hide the scenario's actual result.
            }
        }
    }

    /**
     * Restores the user's cursor image and position. Throws on failure so the caller reports it;
     * returns false when onStart never captured anything, i.e. there was nothing to restore.
     */
    private fun restoreUserCursor(): Boolean {
        val position = synchronized(this) {
            originalCursorPosition?.also { originalCursorPosition = null }
        }
        val cursor = synchronized(this) {
            originalCursor?.also { originalCursor = null }
        }
        if (position == null && cursor == null) return false
        cursor?.let { NSCursor(it).`set`() }
        if (position != null) warpCursor(position)
        return true
    }

    /**
     * Re-activates the application that was frontmost before this scenario, re-acquired by its
     * process identifier so no autoreleased pointer is held across the scenario. Returns true
     * when there was no previous application to restore or the activation request was accepted.
     */
    private fun activatePreviousFrontmostApplication(): Boolean {
        if (previousFrontmostPid <= 0) return true
        val running = NSRunningApplication.runningApplicationWithProcessIdentifier(previousFrontmostPid)
        if (running == MemorySegment.NULL) return false
        return NSRunningApplication(running).activateWithOptions(
            NSApplicationActivationOptions.NSApplicationActivateAllWindows,
        )
    }
}

private val MULTI_WINDOW_POINTER_TYPES: Set<CGEventType> = setOf(
    CGEventType.kCGEventMouseMoved,
    CGEventType.kCGEventLeftMouseDragged,
    CGEventType.kCGEventRightMouseDragged,
    CGEventType.kCGEventOtherMouseDragged,
)
private val MULTI_WINDOW_POINTER_MASK: Long = MULTI_WINDOW_POINTER_TYPES.fold(0L) { mask, type ->
    mask or (1L shl type.value.toInt())
}

/**
 * Production pointer native with scenario-only marker filtering, mirroring the standalone pointer
 * scenario: the production adapter and manager stay under test, but only marked injections (and
 * tap lifecycle notifications) reach the manager, so the raw-motion proofs stay deterministic even
 * if real hardware moves during a run. A second listen-only tap acts as the independent observer
 * for the post-release sentinel round-trip proof.
 */
private class MultiWindowPointerNative(
    private val marker: Long,
) : AppKitPointerNative {
    private val observations = Collections.synchronizedList(mutableListOf<AppKitPointerNativeEvent>())
    private var observer: AppKitPointerTap? = null

    override fun permissionGranted(): Boolean = CoreGraphicsPointerNative.permissionGranted()

    override fun setAssociation(associated: Boolean): CGError =
        CoreGraphicsPointerNative.setAssociation(associated)

    override fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap = CoreGraphicsPointerNative.install(mask) { event ->
        if (event.sourceUserData == marker ||
            event.type == CGEventType.kCGEventTapDisabledByTimeout ||
            event.type == CGEventType.kCGEventTapDisabledByUserInput
        ) {
            handler(event)
        }
    }

    /** Keeps a second listen-only tap alive after the manager closes its own tap on release. */
    fun startObserving() {
        check(observer == null) { "the multi-window observer is already installed" }
        observer = CoreGraphicsPointerNative.install(MULTI_WINDOW_POINTER_MASK) { event ->
            if (event.sourceUserData == marker) observations += event
        }
    }

    fun closeObserving() {
        val current = observer ?: return
        observer = null
        current.close()
    }

    fun hasObserved(dx: Long, dy: Long): Boolean = synchronized(observations) {
        observations.any { it.sourceUserData == marker && it.dx == dx && it.dy == dy }
    }

    fun clearObservations() = synchronized(observations) {
        observations.clear()
    }
}

private fun runMultiWindowFullscreen(log: ScenarioLog) {
    // Capability guard only: the reported exclusive-fullscreen capability must match an
    // independent oracle (the JDK os.version major), not production's own NSProcessInfo reading.
    // No two-window exclusive session is attempted in this scenario.
    val osVersion = System.getProperty("os.version").orEmpty()
    val osMajor = osVersion.substringBefore('.').toLongOrNull() ?: -1L
    val oracle = osMajor >= 26L
    val reported = AppKitToolkit().supports(Capability.EXCLUSIVE_FULLSCREEN)
    log.verify(
        "multi-window-fullscreen exclusive capability matches the independent os.version oracle",
        reported == oracle,
        "reported=$reported os.version=$osVersion oracleMajor=$osMajor",
    )

    // Capture the previously frontmost application BEFORE runBlocking, as in the multi-window
    // scenario: ensureLaunched() inside runBlocking activates this process.
    val previousFrontmostPid = frontmostApplicationPid()
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(MultiWindowFullscreenApplication(log, previousFrontmostPid))
    } finally {
        loop.close()
    }
}

private enum class MultiWindowFullscreenPhase {
    MAPPING,
    ENTER,
    EXIT,
    B_INTERACTIVE,
    DONE,
}

/**
 * Task 2 multi-window fullscreen characterization: a borderless fullscreen transition on main A
 * must not disturb debug B's surface identity. This is a separate scenario because a fullscreen
 * Space takes over the screen; NO assertion is made about B's visibility or input while A owns the
 * Space. Surface-lifecycle REDs (dangling Created, ordering) belong to PR 5 and are reported, not
 * fixed here.
 */
private class MultiWindowFullscreenApplication(
    private val log: ScenarioLog,
    private val previousFrontmostPid: Int,
) : Application {
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var nativeA: NSWindow? = null
    private var nativeB: NSWindow? = null
    private var createdA: SurfaceEvent.Created? = null
    private var createdB: SurfaceEvent.Created? = null
    private var createdCountA = 0
    private var createdCountB = 0

    private var phase = MultiWindowFullscreenPhase.MAPPING
    private var phaseStartedAt = 0L
    private var phaseDeadline = 0L
    private var baseline = 0
    private var actionTaken = false

    private var displayWidth = 0.0
    private var displayHeight = 0.0
    private var mappingLayerA = 0L
    private var mappingLayerB = 0L
    private var fronted = false

    private val observations = mutableListOf<AutoCloseable>()
    private var enterNotifications = 0
    private var exitNotifications = 0
    private var enterObjectsMatchA = true
    private var exitObjectsMatchA = true

    @Volatile
    private var originalCursorPosition: CGPoint? = null

    @Volatile
    private var originalCursor: MemorySegment? = null

    private var restoreExecuted = false

    init {
        log.onFinish(::restoreGlobalState)
    }

    override fun onStart(host: ApplicationHost) {
        originalCursorPosition = currentCursorPosition()
        originalCursor = NSCursor.currentCursor()
        readMainDisplayBounds()

        val resultA = host.createWindow(
            WindowAttributes(
                title = MWFS_MAIN_TITLE,
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdA = resultA.getOrNull()
        log.verify(
            "multi-window-fullscreen main A creation succeeds",
            createdA != null,
            resultA.toString(),
        )
        if (createdA == null) {
            phase = MultiWindowFullscreenPhase.DONE
            host.exit()
            return
        }
        windowA = createdA
        idA = createdA.id
        val nativeA = nativeWindowTitled(MWFS_MAIN_TITLE)
        log.verify("multi-window-fullscreen main A native window found", nativeA != null)
        if (nativeA == null) {
            phase = MultiWindowFullscreenPhase.DONE
            host.exit()
            return
        }
        this.nativeA = nativeA

        val resultB = host.createWindow(
            WindowAttributes(
                title = MWFS_DEBUG_TITLE,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdB = resultB.getOrNull()
        log.verify(
            "multi-window-fullscreen debug B creation succeeds",
            createdB != null,
            resultB.toString(),
        )
        if (createdB == null) {
            phase = MultiWindowFullscreenPhase.DONE
            host.exit()
            return
        }
        windowB = createdB
        idB = createdB.id
        val nativeB = nativeWindowTitled(MWFS_DEBUG_TITLE)
        log.verify("multi-window-fullscreen debug B native window found", nativeB != null)
        if (nativeB == null) {
            phase = MultiWindowFullscreenPhase.DONE
            host.exit()
            return
        }
        this.nativeB = nativeB

        // Same placement contract as the multi-window scenario; MAPPING verifies the real frames.
        val margin = 40.0
        val rightX = margin + 640.0 + 60.0
        val positionB = if (rightX + 320.0 + margin <= displayWidth) {
            LogicalPosition(rightX, margin)
        } else {
            LogicalPosition(margin, margin + 480.0 + 120.0)
        }
        val moveA = createdA.chrome?.setPosition(LogicalPosition(margin, margin))
        val moveB = createdB.chrome?.setPosition(positionB)
        log.verify(
            "multi-window-fullscreen main A positioning succeeds",
            moveA is RequestResult.Success,
            moveA.toString(),
        )
        log.verify(
            "multi-window-fullscreen debug B positioning succeeds",
            moveB is RequestResult.Success,
            moveB.toString(),
        )

        // Verified object filter: only notifications whose object is native A are delivered, and
        // the handler re-checks the object identity so a misattributed notification cannot pass.
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        observations += center.observe(
            name = NSWindowDidEnterFullScreenNotification,
            objectFilter = nativeA.ptr,
        ) { notification ->
            if (notification.`object`().address() != nativeA.ptr.address()) {
                enterObjectsMatchA = false
            }
            enterNotifications++
        }
        observations += center.observe(
            name = NSWindowDidExitFullScreenNotification,
            objectFilter = nativeA.ptr,
        ) { notification ->
            if (notification.`object`().address() != nativeA.ptr.address()) {
                exitObjectsMatchA = false
            }
            exitNotifications++
        }

        beginPhase(MultiWindowFullscreenPhase.MAPPING, MWFS_MAPPING_TIMEOUT_SECONDS)
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
        val created = (event as? WindowEvent.Surface)?.event as? SurfaceEvent.Created ?: return
        if (window == idA) {
            createdA = created
            createdCountA++
        }
        if (window == idB) {
            createdB = created
            createdCountB++
        }
    }

    override fun onExit(host: ApplicationHost) {
        observations.forEach { observation -> observation.close() }
        observations.clear()
        restoreGlobalState()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == MultiWindowFullscreenPhase.DONE) return
        pace(host)
        when (phase) {
            MultiWindowFullscreenPhase.MAPPING -> advanceMapping(host)
            MultiWindowFullscreenPhase.ENTER -> advanceEnter(host)
            MultiWindowFullscreenPhase.EXIT -> advanceExit(host)
            MultiWindowFullscreenPhase.B_INTERACTIVE -> advanceBInteractive(host)
            MultiWindowFullscreenPhase.DONE -> Unit
        }
    }

    private fun advanceMapping(host: ApplicationHost) {
        if (nativeA == null) nativeA = nativeWindowTitled(MWFS_MAIN_TITLE)
        if (nativeB == null) nativeB = nativeWindowTitled(MWFS_DEBUG_TITLE)
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        if (a == null || b == null || idA == null || idB == null ||
            createdA == null || createdB == null ||
            !a.isVisible() || !b.isVisible() ||
            a.windowNumber() == 0L || b.windowNumber() == 0L
        ) {
            if (System.nanoTime() >= phaseDeadline) {
                log.verify(
                    "multi-window-fullscreen mapping reaches a live visible pair",
                    false,
                    "createdA=${createdA != null} createdB=${createdB != null} " +
                        "nativeA=${a != null} nativeB=${b != null} " +
                        "visibleA=${a?.isVisible()} visibleB=${b?.isVisible()}",
                )
                abort(host)
            }
            return
        }
        // Harness control, not an assertion: borderless fullscreen needs an active app with A key.
        if (!a.isKeyWindow()) {
            if (!fronted) {
                fronted = true
                NSApplication(NSApplication.sharedApplication()).activateIgnoringOtherApps(true)
            }
            a.orderFrontRegardless()
            b.orderFrontRegardless()
            if (System.nanoTime() >= phaseDeadline) {
                log.verify(
                    "multi-window-fullscreen A becomes key before entering fullscreen",
                    false,
                    "keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()} " +
                        "appActive=${NSApplication(NSApplication.sharedApplication()).isActive()}",
                )
                abort(host)
            }
            return
        }
        val layerA = createdA?.layerAddress()
        val layerB = createdB?.layerAddress()
        val nativeLayerA = NSView(a.contentView()).layer().address()
        val nativeLayerB = NSView(b.contentView()).layer().address()
        log.verify(
            "multi-window-fullscreen Created arrives live under each correct ID",
            layerA != null && layerB != null && createdCountA == 1 && createdCountB == 1,
            "layerA=$layerA layerB=$layerB createdCountA=$createdCountA createdCountB=$createdCountB " +
                "idA=$idA idB=$idB",
        )
        log.verify(
            "multi-window-fullscreen layer addresses are distinct and match the native layers",
            layerA != null && layerB != null && layerA != layerB &&
                layerA == nativeLayerA && layerB == nativeLayerB,
            "layerA=$layerA nativeA=$nativeLayerA layerB=$layerB nativeB=$nativeLayerB",
        )
        log.verify(
            "multi-window-fullscreen A is key while B is visible but not key",
            a.isKeyWindow() && b.isVisible() && !b.isKeyWindow(),
            "keyA=${a.isKeyWindow()} visibleB=${b.isVisible()} keyB=${b.isKeyWindow()}",
        )
        val frameA = a.frame()
        val frameB = b.frame()
        log.verify(
            "multi-window-fullscreen native frames do not overlap",
            !framesOverlap(frameA, frameB),
            "frameA=${frameA.numeric()} frameB=${frameB.numeric()}",
        )
        if (layerA == null || layerB == null) {
            abort(host)
            return
        }
        mappingLayerA = layerA
        mappingLayerB = layerB
        beginPhase(MultiWindowFullscreenPhase.ENTER, MWFS_FULLSCREEN_TIMEOUT_SECONDS)
    }

    private fun advanceEnter(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val chromeA = windowA?.chrome
        if (a == null || b == null || chromeA == null) {
            log.verify("multi-window-fullscreen enter phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            val result = chromeA.setFullscreen(FullscreenMode.Borderless)
            log.verify(
                "multi-window-fullscreen enter fullscreen request on A succeeds",
                result is RequestResult.Success,
                result.toString(),
            )
            if (result is RequestResult.Failure) abort(host)
            return
        }
        val maskEntered = a.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val transitioned = maskEntered && enterNotifications > 0
        val observedAt = System.nanoTime()
        if (transitioned && observedWithinDeadline(observedAt, phaseDeadline)) {
            log.verify(
                "multi-window-fullscreen enter mask and notification arrive within the deadline",
                enterObjectsMatchA,
                "maskEntered=$maskEntered enterNotifications=$enterNotifications " +
                    "objectsMatchA=$enterObjectsMatchA elapsed=${elapsedMillis()}ms",
            )
            verifySurfacesStable("enter")
            // Deliberately NO assertion about B's visibility or input while A owns the fullscreen Space.
            beginPhase(MultiWindowFullscreenPhase.EXIT, MWFS_FULLSCREEN_TIMEOUT_SECONDS)
            return
        }
        if (!transitioned && observedAt < phaseDeadline) return
        // Deadline reached without a timely transition: a success first observed only now is late
        // and fails the proof instead of passing.
        log.verify(
            "multi-window-fullscreen enter mask and notification arrive within the deadline",
            false,
            "maskEntered=$maskEntered enterNotifications=$enterNotifications transitioned=$transitioned " +
                "objectsMatchA=$enterObjectsMatchA observedAt=$observedAt phaseDeadline=$phaseDeadline " +
                "elapsed=${elapsedMillis()}ms",
        )
        abort(host)
    }

    private fun advanceExit(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val chromeA = windowA?.chrome
        if (a == null || b == null || chromeA == null) {
            log.verify("multi-window-fullscreen exit phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            val result = chromeA.setFullscreen(null)
            log.verify(
                "multi-window-fullscreen exit fullscreen request on A succeeds",
                result is RequestResult.Success,
                result.toString(),
            )
            if (result is RequestResult.Failure) abort(host)
            return
        }
        val maskCleared = !a.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val transitioned = maskCleared && exitNotifications > 0
        val observedAt = System.nanoTime()
        if (transitioned && observedWithinDeadline(observedAt, phaseDeadline)) {
            log.verify(
                "multi-window-fullscreen exit mask clearance and notification arrive within the deadline",
                exitObjectsMatchA,
                "maskCleared=$maskCleared exitNotifications=$exitNotifications " +
                    "objectsMatchA=$exitObjectsMatchA elapsed=${elapsedMillis()}ms",
            )
            verifySurfacesStable("exit")
            beginPhase(MultiWindowFullscreenPhase.B_INTERACTIVE, MWFS_INTERACTIVE_TIMEOUT_SECONDS)
            return
        }
        if (!transitioned && observedAt < phaseDeadline) return
        // Deadline reached without a timely transition: a success first observed only now is late
        // and fails the proof instead of passing.
        log.verify(
            "multi-window-fullscreen exit mask clearance and notification arrive within the deadline",
            false,
            "maskCleared=$maskCleared exitNotifications=$exitNotifications transitioned=$transitioned " +
                "objectsMatchA=$exitObjectsMatchA observedAt=$observedAt phaseDeadline=$phaseDeadline " +
                "elapsed=${elapsedMillis()}ms",
        )
        abort(host)
    }

    private fun advanceBInteractive(host: ApplicationHost) {
        val a = nativeA
        val b = nativeB
        val idA = idA
        val idB = idB
        if (a == null || b == null || idA == null || idB == null) {
            log.verify("multi-window-fullscreen B-interactive phase has live windows", false)
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            baseline = events.size
            log.verify(
                "multi-window-fullscreen B is visible again after A leaves the Space",
                b.isVisible(),
                "visibleB=${b.isVisible()} keyA=${a.isKeyWindow()} keyB=${b.isKeyWindow()}",
            )
            val view = NSView(b.contentView())
            val bounds = view.bounds()
            val centerInWindow = view.convertPoint_toView(
                NSPoint(
                    bounds.origin.x + bounds.size.width / 2.0,
                    bounds.origin.y + bounds.size.height / 2.0,
                ),
                MemorySegment.NULL,
            )
            val application = NSApplication(NSApplication.sharedApplication())
            val number = b.windowNumber()
            postMouseEvent(
                application,
                NSEventType.NSEventTypeLeftMouseDown,
                number,
                clickCount = 1L,
                pressure = 1.0f,
                location = centerInWindow,
            )
            postMouseEvent(
                application,
                NSEventType.NSEventTypeLeftMouseUp,
                number,
                clickCount = 1L,
                pressure = 0.0f,
                location = centerInWindow,
            )
            return
        }
        val since = eventsSince(baseline)
        val buttonsA = since.filter { it.first == idA && it.second is WindowEvent.PointerButton }
        val buttonsB = since.filter { it.first == idB && it.second is WindowEvent.PointerButton }
        val downB = buttonsB.any { isLeftButton(it.second, ButtonState.PRESSED) }
        val upB = buttonsB.any { isLeftButton(it.second, ButtonState.RELEASED) }
        if (!(downB && upB) && System.nanoTime() < phaseDeadline) return
        log.verify(
            "multi-window-fullscreen posted mouse down/up produce PRESSED+RELEASED under B only",
            downB && upB && buttonsA.isEmpty(),
            "buttonsA=${buttonsA.map { it.second }} buttonsB=${buttonsB.map { it.second }} " +
                "idA=$idA idB=$idB",
        )
        phase = MultiWindowFullscreenPhase.DONE
        host.exit()
    }

    /** A/B layer addresses and per-ID Created counts must survive the fullscreen round-trip. */
    private fun verifySurfacesStable(label: String) {
        val a = nativeA
        val b = nativeB
        if (a == null || b == null) {
            log.verify("multi-window-fullscreen $label keeps both layer addresses stable", false)
            return
        }
        val layerA = (windowA?.surface?.current as? NativeSurface.MetalLayer)?.layer?.raw
        val layerB = (windowB?.surface?.current as? NativeSurface.MetalLayer)?.layer?.raw
        val nativeLayerA = NSView(a.contentView()).layer().address()
        val nativeLayerB = NSView(b.contentView()).layer().address()
        log.verify(
            "multi-window-fullscreen $label keeps both layer addresses stable",
            layerA == mappingLayerA && layerB == mappingLayerB &&
                nativeLayerA == mappingLayerA && nativeLayerB == mappingLayerB,
            "layerA=$layerA nativeA=$nativeLayerA layerB=$layerB nativeB=$nativeLayerB " +
                "mappingA=$mappingLayerA mappingB=$mappingLayerB",
        )
        log.verify(
            "multi-window-fullscreen $label keeps exactly one Created per ID",
            createdCountA == 1 && createdCountB == 1,
            "createdCountA=$createdCountA createdCountB=$createdCountB",
        )
    }

    private fun beginPhase(next: MultiWindowFullscreenPhase, timeoutSeconds: Long) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + timeoutSeconds * NANOS_PER_SECOND
        actionTaken = false
        baseline = events.size
    }

    private fun abort(host: ApplicationHost) {
        phase = MultiWindowFullscreenPhase.DONE
        host.exit()
    }

    private fun eventsSince(baseline: Int): List<Pair<WindowId, WindowEvent>> =
        if (baseline >= events.size) emptyList() else events.subList(baseline, events.size)

    private fun elapsedMillis(): Long = (System.nanoTime() - phaseStartedAt) / NANOS_PER_MILLI

    private fun readMainDisplayBounds() {
        Arena.ofConfined().use { arena ->
            val bounds = CGDisplayBoundsTyped(arena, CGMainDisplayID())
            // Copy the values out: the struct view does not outlive the confined arena.
            displayWidth = bounds.size.width
            displayHeight = bounds.size.height
        }
    }

    /**
     * Idempotent restore of the global state this scenario perturbs, following the multi-window
     * scenario's pattern: the user's cursor image and position, and the application that was
     * frontmost before the scenario activated itself.
     */
    private fun restoreGlobalState() {
        if (restoreExecuted) return
        restoreExecuted = true
        if (!NSThread.isMainThread()) {
            log.verify(
                "multi-window-fullscreen restore executes on the main thread",
                false,
                "invoked off-main (watchdog timeout path); AppKit restore calls were skipped",
            )
            return
        }
        var cursorDetail = "cursor image and position restored"
        val cursorOk = try {
            restoreUserCursor()
        } catch (error: Throwable) {
            cursorDetail = "${error::class.simpleName}: ${error.message}"
            false
        }
        log.verify(
            "multi-window-fullscreen restore returns the user cursor",
            cursorOk,
            if (cursorOk) cursorDetail else cursorDetail.ifEmpty { "nothing was captured to restore" },
        )
        var appDetail = "previousPid=$previousFrontmostPid"
        val appOk = try {
            activatePreviousFrontmostApplication()
        } catch (error: Throwable) {
            appDetail = "previousPid=$previousFrontmostPid ${error::class.simpleName}: ${error.message}"
            false
        }
        log.verify(
            "multi-window-fullscreen restore re-activates the previously frontmost application",
            appOk,
            "$appDetail frontmostPidNow=${frontmostApplicationPid()}",
        )
    }

    private fun restoreUserCursor(): Boolean {
        val position = synchronized(this) {
            originalCursorPosition?.also { originalCursorPosition = null }
        }
        val cursor = synchronized(this) {
            originalCursor?.also { originalCursor = null }
        }
        if (position == null && cursor == null) return false
        cursor?.let { NSCursor(it).`set`() }
        if (position != null) warpCursor(position)
        return true
    }

    private fun activatePreviousFrontmostApplication(): Boolean {
        if (previousFrontmostPid <= 0) return true
        val running = NSRunningApplication.runningApplicationWithProcessIdentifier(previousFrontmostPid)
        if (running == MemorySegment.NULL) return false
        return NSRunningApplication(running).activateWithOptions(
            NSApplicationActivationOptions.NSApplicationActivateAllWindows,
        )
    }
}

private fun runTabbingPolicy(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(TabbingPolicyApplication(log))
    } finally {
        loop.close()
    }
}

/**
 * Dedicated tabbing-policy proof: production must hand every created window
 * [NSWindowTabbingMode.NSWindowTabbingModeDisallowed] before the window is ordered front, so game
 * and debug windows stay independent even when the user's global AppleWindowTabbingMode=always
 * preference would merge a newly shown window into an existing tab group (shared frame, tab bar,
 * new tab becomes key).
 *
 * The scenario never calls setTabbingMode itself: the mode assertions read back what production
 * set. They are gated only on our own pair being mapped — never on hit-tests, activation, frame
 * overlap or foreign windows — so the RED before the production fix and the GREEN after it are
 * deterministic. Frames and key state are recorded as detail diagnostics only.
 */
private class TabbingPolicyApplication(
    private val log: ScenarioLog,
) : Application {
    private var nativeA: NSWindow? = null
    private var nativeB: NSWindow? = null
    private var phaseDeadline = 0L
    private var done = false

    override fun onStart(host: ApplicationHost) {
        val resultA = host.createWindow(
            WindowAttributes(
                title = TABBING_POLICY_MAIN_TITLE,
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdA = resultA.getOrNull()
        log.verify("tabbing-policy main A creation succeeds", createdA != null, resultA.toString())
        if (createdA == null) {
            done = true
            host.exit()
            return
        }
        nativeA = nativeWindowTitled(TABBING_POLICY_MAIN_TITLE)
        log.verify("tabbing-policy main A native window found", nativeA != null)

        val resultB = host.createWindow(
            WindowAttributes(
                title = TABBING_POLICY_DEBUG_TITLE,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdB = resultB.getOrNull()
        log.verify("tabbing-policy debug B creation succeeds", createdB != null, resultB.toString())
        if (createdB == null) {
            done = true
            host.exit()
            return
        }
        nativeB = nativeWindowTitled(TABBING_POLICY_DEBUG_TITLE)
        log.verify("tabbing-policy debug B native window found", nativeB != null)

        phaseDeadline = System.nanoTime() + TABBING_POLICY_MAPPING_TIMEOUT_SECONDS * NANOS_PER_SECOND
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (done) return
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
        if (nativeA == null) nativeA = nativeWindowTitled(TABBING_POLICY_MAIN_TITLE)
        if (nativeB == null) nativeB = nativeWindowTitled(TABBING_POLICY_DEBUG_TITLE)
        val a = nativeA
        val b = nativeB
        if (a == null || b == null || !a.isVisible() || !b.isVisible() ||
            a.windowNumber() == 0L || b.windowNumber() == 0L
        ) {
            // Mapped-pair gate only: our own windows visible with real window numbers. No
            // hit-test, activation, frame-overlap or foreign-window condition is involved.
            if (System.nanoTime() >= phaseDeadline) {
                log.verify(
                    "tabbing-policy mapped pair reaches the mode assertions",
                    false,
                    "nativeA=${a != null} nativeB=${b != null} " +
                        "visibleA=${a?.isVisible()} visibleB=${b?.isVisible()} " +
                        "numberA=${a?.windowNumber()} numberB=${b?.windowNumber()}",
                )
                done = true
                host.exit()
            }
            return
        }
        val disallowed = NSWindowTabbingMode.NSWindowTabbingModeDisallowed.rawValue
        log.verify(
            "tabbing-policy production disallows tabbing on A",
            a.tabbingMode().rawValue == disallowed,
            "tabbingA=${a.tabbingMode().rawValue} expected=$disallowed " +
                "frameA=${a.frame().numeric()} keyA=${a.isKeyWindow()}",
        )
        log.verify(
            "tabbing-policy production disallows tabbing on B",
            b.tabbingMode().rawValue == disallowed,
            "tabbingB=${b.tabbingMode().rawValue} expected=$disallowed " +
                "frameB=${b.frame().numeric()} keyB=${b.isKeyWindow()}",
        )
        done = true
        host.exit()
    }
}

private const val SURFACE_LOSS_MAIN_TITLE = "kadre surface-loss scenario main"
private const val SURFACE_LOSS_DEBUG_TITLE = "kadre surface-loss scenario debug"
private const val SURFACE_LOSS_RESIDUAL_TITLE = "kadre surface-loss scenario residual"
private const val SURFACE_LOSS_RENAMED_TITLE = "kadre surface-loss scenario main renamed"
private const val SURFACE_LOSS_PHASE_TIMEOUT_SECONDS: Long = 5L
private const val SURFACE_LOSS_FULLSCREEN_TIMEOUT_SECONDS: Long = 10L
private const val SURFACE_LOSS_POST_RETURN_PUMPS = 6
private const val SURFACE_LOSS_POST_RETURN_PUMP_SECONDS = 0.05

private fun surfaceLossWindowAttributes(
    title: String,
    visible: Boolean,
    activateOnShow: Boolean = true,
): WindowAttributes = WindowAttributes(
    title = title,
    size = LogicalSize(320.0, 240.0),
    visible = visible,
    resizable = true,
    activateOnShow = activateOnShow,
)

private fun runSurfaceLoss(log: ScenarioLog) {
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val application = SurfaceLossApplication(log)
    try {
        loop.runBlocking(application)
    } finally {
        loop.close()
    }
    application.verifyFinalCleanup(log)
    // No callback may be dispatched once runBlocking has returned. The journal is snapshotted at
    // return, then a fresh pump gives any leaked dispatch path a bounded chance to fire; the
    // journal must not grow and onExit must not run twice.
    val journalAtReturn = application.journal.size
    val eventsAtReturn = application.eventCount
    val pump = AppKitEventPump()
    try {
        repeat(SURFACE_LOSS_POST_RETURN_PUMPS) {
            pump.pump(SURFACE_LOSS_POST_RETURN_PUMP_SECONDS, NSEventMask.NSEventMaskAny)
        }
    } finally {
        pump.close()
    }
    log.verify(
        "surface-loss no callback is dispatched after runBlocking returns",
        application.journal.size == journalAtReturn && application.eventCount == eventsAtReturn && application.exitCalls == 1,
        "journalAtReturn=$journalAtReturn journalNow=${application.journal.size} " +
            "eventsAtReturn=$eventsAtReturn eventsNow=${application.eventCount} " +
            "exitCalls=${application.exitCalls}",
    )
}

private enum class SurfaceLossPhase {
    AWAIT_CREATED,
    CLOSE_B,
    A_USABLE,
    CLOSE_REQUESTED,
    HIDE_SHOW,
    FULLSCREEN_ENTER,
    FULLSCREEN_EXIT,
    RESIDUAL_EXIT,
    DONE,
}

/**
 * Surface-loss contract proof. Two captured windows — main A and debug B — plus a residual
 * creation C:
 *
 * - Created A/B arrive exactly once; closing B twice yields exactly one Lost under B, after its
 *   Created, with `B.surface.current == null` read inside the Lost callback and no B event after
 *   it; A stays usable and loss-free while its handle survives.
 * - CloseRequested, hide/show and a borderless fullscreen round trip emit no Lost and keep the
 *   same CAMetalLayer handle while the window remains open.
 * - Final cleanup delivers the residual Created before the final Losts, all before onExit, which
 *   observes no open window and `current == null`.
 *
 * A missing Lost fails the phase at its deadline and the scenario continues, so every control
 * still runs.
 */
private class SurfaceLossApplication(
    private val log: ScenarioLog,
) : Application {
    val journal = mutableListOf<String>()

    /** Read-only count of delivered window events, backed by [events]. */
    val eventCount: Int get() = events.size

    var exitCalls = 0
        private set

    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var windowA: Window? = null
    private var windowB: Window? = null
    private var windowC: Window? = null
    private var idA: WindowId? = null
    private var idB: WindowId? = null
    private var idC: WindowId? = null
    private var nativeA: NSWindow? = null
    private var handleA: NativeSurface? = null

    private var phase = SurfaceLossPhase.AWAIT_CREATED
    private var phaseDeadline = 0L
    private var actionTaken = false
    private var closeBaseline = 0

    private var lostBCount = 0
    private var currentNullAtLostB: Boolean? = null
    private val closeBOutcomes = mutableListOf<Result<Unit>>()

    private var windowsAtExit: Int? = null
    private var currentNullAAtExit: Boolean? = null
    private var currentNullCAtExit: Boolean? = null

    private val observations = mutableListOf<AutoCloseable>()
    private var enterNotifications = 0
    private var exitNotifications = 0

    override fun onStart(host: ApplicationHost) {
        val resultA = host.createWindow(surfaceLossWindowAttributes(SURFACE_LOSS_MAIN_TITLE, visible = true))
        val createdA = resultA.getOrNull()
        log.verify("surface-loss main A creation succeeds", createdA != null, resultA.toString())
        if (createdA == null) {
            phase = SurfaceLossPhase.DONE
            host.exit()
            return
        }
        windowA = createdA
        idA = createdA.id
        handleA = createdA.surface.current
        nativeA = nativeWindowTitled(SURFACE_LOSS_MAIN_TITLE)
        log.verify("surface-loss main A native window found", nativeA != null)

        val resultB = host.createWindow(
            surfaceLossWindowAttributes(SURFACE_LOSS_DEBUG_TITLE, visible = true, activateOnShow = false),
        )
        val createdB = resultB.getOrNull()
        log.verify("surface-loss debug B creation succeeds", createdB != null, resultB.toString())
        if (createdB == null) {
            phase = SurfaceLossPhase.DONE
            host.exit()
            return
        }
        windowB = createdB
        idB = createdB.id

        beginPhase(SurfaceLossPhase.AWAIT_CREATED, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
        pace(host)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
        when ((event as? WindowEvent.Surface)?.event) {
            is SurfaceEvent.Created -> journal += "Created:${label(window)}"
            SurfaceEvent.Lost -> {
                journal += "Lost:${label(window)}"
                if (window == idB) {
                    lostBCount++
                    // Read inside the callback: the contract requires current == null here.
                    currentNullAtLostB = windowB?.surface?.current == null
                }
            }
            else -> Unit
        }
        when (event) {
            WindowEvent.CloseRequested -> journal += "CloseRequested:${label(window)}"
            WindowEvent.RedrawRequested -> journal += "Redraw:${label(window)}"
            else -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        journal += "onExit"
        exitCalls++
        windowsAtExit = host.windows().size
        currentNullAAtExit = windowA?.surface?.current == null
        currentNullCAtExit = windowC?.surface?.current == null
        observations.forEach { it.close() }
        observations.clear()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == SurfaceLossPhase.DONE) return
        pace(host)
        when (phase) {
            SurfaceLossPhase.AWAIT_CREATED -> advanceAwaitCreated(host)
            SurfaceLossPhase.CLOSE_B -> advanceCloseB(host)
            SurfaceLossPhase.A_USABLE -> advanceAUsable(host)
            SurfaceLossPhase.CLOSE_REQUESTED -> advanceCloseRequested(host)
            SurfaceLossPhase.HIDE_SHOW -> advanceHideShow(host)
            SurfaceLossPhase.FULLSCREEN_ENTER -> advanceFullscreenEnter(host)
            SurfaceLossPhase.FULLSCREEN_EXIT -> advanceFullscreenExit(host)
            SurfaceLossPhase.RESIDUAL_EXIT -> advanceResidualExit(host)
            SurfaceLossPhase.DONE -> Unit
        }
    }

    fun verifyFinalCleanup(log: ScenarioLog) {
        val a = idA
        val b = idB
        val c = idC
        if (a == null || b == null || c == null) {
            log.verify("surface-loss final checks have A/B/C ids", false, "idA=$a idB=$b idC=$c")
            return
        }
        log.verify(
            "surface-loss residual C created exactly once and A/C each lost exactly once",
            createdCount(c) == 1 && lostCount(a) == 1 && lostCount(c) == 1,
            "createdC=${createdCount(c)} lostA=${lostCount(a)} lostC=${lostCount(c)}",
        )
        log.verify(
            "surface-loss Created A and B occur exactly once in the whole run",
            createdCount(a) == 1 && createdCount(b) == 1,
            "createdA=${createdCount(a)} createdB=${createdCount(b)}",
        )
        val createdCIndex = journal.indexOf("Created:C")
        val lostAIndex = journal.indexOf("Lost:A")
        val lostCIndex = journal.indexOf("Lost:C")
        val exitIndex = journal.indexOf("onExit")
        log.verify(
            "surface-loss final cleanup delivers the residual Created C",
            createdCIndex >= 0,
            "journal=$journal",
        )
        log.verify(
            "surface-loss the residual Created precedes the final Losts (FIFO)",
            createdCIndex >= 0 && lostAIndex > createdCIndex && lostCIndex > createdCIndex,
            "journal=$journal",
        )
        log.verify(
            "surface-loss the final Losts are delivered before onExit",
            lostAIndex >= 0 && lostCIndex >= 0 && exitIndex >= 0 &&
                lostAIndex < exitIndex && lostCIndex < exitIndex,
            "journal=$journal",
        )
        log.verify(
            "surface-loss onExit observes no open window",
            windowsAtExit == 0,
            "windowsAtExit=$windowsAtExit",
        )
        log.verify(
            "surface-loss onExit observes current == null for A and C",
            currentNullAAtExit == true && currentNullCAtExit == true,
            "currentNullAAtExit=$currentNullAAtExit currentNullCAtExit=$currentNullCAtExit",
        )
        val lostBEventIndex = events.indexOfFirst {
            it.first == b && (it.second as? WindowEvent.Surface)?.event is SurfaceEvent.Lost
        }
        val bEventsAfterLost = if (lostBEventIndex >= 0) {
            events.subList(lostBEventIndex + 1, events.size).filter { it.first == b }
        } else {
            emptyList()
        }
        log.verify(
            "surface-loss exactly one Lost under B in the whole run and no B event after it",
            lostBCount == 1 && lostBEventIndex >= 0 && bEventsAfterLost.isEmpty(),
            "lostBCount=$lostBCount lostBEventIndex=$lostBEventIndex after=$bEventsAfterLost",
        )
    }

    private fun advanceAwaitCreated(host: ApplicationHost) {
        val a = idA
        val b = idB
        if (a == null || b == null) {
            log.verify("surface-loss created phase has A/B ids", false, "idA=$a idB=$b")
            abort(host)
            return
        }
        val observedAt = System.nanoTime()
        val createdA = createdCount(a)
        val createdB = createdCount(b)
        val arrived = createdA > 0 && createdB > 0
        if (!arrived && observedAt < phaseDeadline) return
        val withinDeadline = observedAt <= phaseDeadline
        log.verify(
            "surface-loss Created A/B arrive within the phase deadline",
            arrived && withinDeadline,
            "createdA=$createdA createdB=$createdB",
        )
        log.verify(
            "surface-loss Created A/B occur exactly once",
            createdA == 1 && createdB == 1,
            "createdA=$createdA createdB=$createdB events=$events",
        )
        if (!arrived || !withinDeadline || createdA != 1 || createdB != 1) {
            abort(host)
            return
        }
        log.verify(
            "surface-loss both windows expose a layer handle after Created",
            windowA?.surface?.current != null && windowB?.surface?.current != null,
            "currentA=${windowA?.surface?.current} currentB=${windowB?.surface?.current}",
        )
        beginPhase(SurfaceLossPhase.CLOSE_B, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceCloseB(host: ApplicationHost) {
        val b = idB
        val windowB = windowB
        if (b == null || windowB == null) {
            log.verify("surface-loss close phase has a live B", false, "idB=$b")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            // The second close must be a no-op: the isClosed guard keeps the loss unique.
            closeBOutcomes += runCatching { windowB.close() }
            closeBOutcomes += runCatching { windowB.close() }
            return
        }
        val observedAt = System.nanoTime()
        val lostB = lostCount(b)
        if (lostB == 0 && observedAt < phaseDeadline) return
        val withinDeadline = observedAt <= phaseDeadline
        log.verify(
            "surface-loss the second close of B is a no-op",
            closeBOutcomes.size == 2 && closeBOutcomes.all { it.isSuccess },
            "outcomes=$closeBOutcomes",
        )
        val createdBIndex = journal.indexOf("Created:B")
        val lostBIndex = journal.indexOf("Lost:B")
        log.verify(
            "surface-loss closing B delivers exactly one Lost after its Created within the deadline",
            lostB == 1 && withinDeadline && createdBIndex >= 0 && lostBIndex > createdBIndex,
            "lostB=$lostB withinDeadline=$withinDeadline journal=$journal",
        )
        log.verify(
            "surface-loss current == null is read inside the Lost B callback",
            lostBCount == 1 && currentNullAtLostB == true,
            "lostBCount=$lostBCount currentNullAtLostB=$currentNullAtLostB",
        )
        beginPhase(SurfaceLossPhase.A_USABLE, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceAUsable(host: ApplicationHost) {
        val a = idA
        val windowA = windowA
        if (a == null || windowA == null) {
            log.verify("surface-loss usable phase has a live A", false, "idA=$a")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            windowA.requestRedraw()
            windowA.chrome?.title = SURFACE_LOSS_RENAMED_TITLE
            return
        }
        val observedAt = System.nanoTime()
        val redrawA = events.any { it.first == a && it.second == WindowEvent.RedrawRequested }
        val title = nativeA?.let { autoreleasePool { it.titleAsString() } }
        val titleOk = title == SURFACE_LOSS_RENAMED_TITLE
        if ((!redrawA || !titleOk) && observedAt < phaseDeadline) return
        log.verify("surface-loss survivor A still requests redraw", redrawA, "idA=$a")
        log.verify("surface-loss survivor A title round-trips natively", titleOk, "title=$title")
        log.verify(
            "surface-loss survivor A remains registered and keeps its handle",
            host.window(a) === windowA && windowA.surface.current == handleA && handleA != null,
            "registered=${host.window(a) === windowA} current=${windowA.surface.current} handleA=$handleA",
        )
        log.verify(
            "surface-loss no Lost under A while it survives",
            lostCount(a) == 0,
            "events=$events",
        )
        beginPhase(SurfaceLossPhase.CLOSE_REQUESTED, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceCloseRequested(host: ApplicationHost) {
        val a = idA
        val windowA = windowA
        if (a == null || windowA == null) {
            log.verify("surface-loss close-requested phase has a live A", false, "idA=$a")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            closeBaseline = events.size
            windowA.requestClose()
            return
        }
        val observedAt = System.nanoTime()
        val closeDelivered = events.subList(closeBaseline, events.size).any {
            it.first == a && it.second == WindowEvent.CloseRequested
        }
        if (!closeDelivered && observedAt < phaseDeadline) return
        log.verify(
            "surface-loss CloseRequested is delivered for A within the deadline",
            closeDelivered && observedAt <= phaseDeadline,
            "events=$events",
        )
        log.verify(
            "surface-loss CloseRequested alone emits no Lost while A stays open",
            lostCount(a) == 0 && host.window(a) === windowA && windowA.surface.current == handleA,
            "lostA=${lostCount(a)} registered=${host.window(a) === windowA} " +
                "current=${windowA.surface.current}",
        )
        beginPhase(SurfaceLossPhase.HIDE_SHOW, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceHideShow(host: ApplicationHost) {
        val a = idA
        val windowA = windowA
        if (a == null || windowA == null) {
            log.verify("surface-loss hide/show phase has a live A", false, "idA=$a")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            windowA.chrome?.visible = false
            windowA.chrome?.visible = true
            return
        }
        // Evaluated on the turn after the hide/show so any emitted Lost would have been delivered.
        log.verify("surface-loss hide/show emits no Lost", lostCount(a) == 0, "events=$events")
        log.verify(
            "surface-loss hide/show keeps the same surface handle",
            windowA.surface.current == handleA && handleA != null,
            "current=${windowA.surface.current} handleA=$handleA",
        )
        log.verify(
            "surface-loss hide/show leaves A natively visible",
            nativeA?.isVisible() == true,
            "visible=${nativeA?.isVisible()}",
        )
        beginPhase(SurfaceLossPhase.FULLSCREEN_ENTER, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceFullscreenEnter(host: ApplicationHost) {
        val a = idA
        val windowA = windowA
        val native = nativeA
        if (a == null || windowA == null || native == null) {
            log.verify("surface-loss fullscreen-enter phase has a live A", false, "idA=$a")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
            observations += center.observe(name = NSWindowDidEnterFullScreenNotification) {
                enterNotifications++
            }
            observations += center.observe(name = NSWindowDidExitFullScreenNotification) {
                exitNotifications++
            }
            val result = windowA.chrome?.setFullscreen(FullscreenMode.Borderless)
            log.verify(
                "surface-loss fullscreen enter request is accepted",
                result is RequestResult.Success,
                result.toString(),
            )
            if (result !is RequestResult.Success) {
                abort(host)
                return
            }
            phaseDeadline = System.nanoTime() + SURFACE_LOSS_FULLSCREEN_TIMEOUT_SECONDS * NANOS_PER_SECOND
            return
        }
        val observedAt = System.nanoTime()
        val entered = native.fullScreenMask() && enterNotifications > 0
        if (!entered && observedAt < phaseDeadline) return
        log.verify(
            "surface-loss fullscreen enter completes within the deadline",
            entered && observedAt <= phaseDeadline,
            "mask=${native.styleMask().rawValue} enterNotifications=$enterNotifications",
        )
        log.verify("surface-loss fullscreen enter emits no Lost", lostCount(a) == 0, "events=$events")
        log.verify(
            "surface-loss fullscreen enter keeps the same CAMetalLayer handle",
            windowA.surface.current == handleA && handleA != null,
            "current=${windowA.surface.current} handleA=$handleA",
        )
        beginPhase(SurfaceLossPhase.FULLSCREEN_EXIT, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceFullscreenExit(host: ApplicationHost) {
        val a = idA
        val windowA = windowA
        val native = nativeA
        if (a == null || windowA == null || native == null) {
            log.verify("surface-loss fullscreen-exit phase has a live A", false, "idA=$a")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            val result = windowA.chrome?.setFullscreen(null)
            log.verify(
                "surface-loss fullscreen exit request is accepted",
                result is RequestResult.Success,
                result.toString(),
            )
            if (result !is RequestResult.Success) {
                abort(host)
                return
            }
            phaseDeadline = System.nanoTime() + SURFACE_LOSS_FULLSCREEN_TIMEOUT_SECONDS * NANOS_PER_SECOND
            return
        }
        val observedAt = System.nanoTime()
        val exited = !native.fullScreenMask() && exitNotifications > 0
        if (!exited && observedAt < phaseDeadline) return
        log.verify(
            "surface-loss fullscreen exit completes within the deadline",
            exited && observedAt <= phaseDeadline,
            "mask=${native.styleMask().rawValue} exitNotifications=$exitNotifications",
        )
        log.verify("surface-loss fullscreen exit emits no Lost", lostCount(a) == 0, "events=$events")
        log.verify(
            "surface-loss fullscreen exit keeps the same CAMetalLayer handle",
            windowA.surface.current == handleA && handleA != null,
            "current=${windowA.surface.current} handleA=$handleA",
        )
        observations.forEach { it.close() }
        observations.clear()
        beginPhase(SurfaceLossPhase.RESIDUAL_EXIT, SURFACE_LOSS_PHASE_TIMEOUT_SECONDS)
    }

    private fun advanceResidualExit(host: ApplicationHost) {
        if (actionTaken) return
        actionTaken = true
        // Created and exit in the same turn: the loop never drains the pending Created, so final
        // cleanup must deliver it (FIFO before the final Losts) instead of purging it.
        val result = host.createWindow(
            surfaceLossWindowAttributes(SURFACE_LOSS_RESIDUAL_TITLE, visible = false),
        )
        val created = result.getOrNull()
        log.verify("surface-loss residual C creation succeeds", created != null, result.toString())
        if (created == null) {
            abort(host)
            return
        }
        windowC = created
        idC = created.id
        phase = SurfaceLossPhase.DONE
        host.exit()
    }

    private fun beginPhase(next: SurfaceLossPhase, timeoutSeconds: Long) {
        phase = next
        actionTaken = false
        phaseDeadline = System.nanoTime() + timeoutSeconds * NANOS_PER_SECOND
    }

    private fun abort(host: ApplicationHost) {
        phase = SurfaceLossPhase.DONE
        host.exit()
    }

    private fun label(id: WindowId): String = when {
        id == idA -> "A"
        id == idB -> "B"
        id == idC -> "C"
        else -> "?"
    }

    private fun createdCount(id: WindowId): Int = events.count {
        it.first == id && (it.second as? WindowEvent.Surface)?.event is SurfaceEvent.Created
    }

    private fun lostCount(id: WindowId): Int = events.count {
        it.first == id && (it.second as? WindowEvent.Surface)?.event is SurfaceEvent.Lost
    }
}

private fun SurfaceEvent.Created.layerAddress(): Long? =
    (surface as? NativeSurface.MetalLayer)?.layer?.raw

private fun NSRect.numeric(): String =
    "origin=${origin.x},${origin.y} size=${size.width}x${size.height}"

/**
 * Deadline oracle for native scenario phases. A transition counts as "within the deadline" only
 * when first observed at or before [phaseDeadlineNanos]; a success first observed after the
 * deadline is late and must take the explicit failure path rather than pass. Callers capture
 * [observedAtNanos] at the moment they first observe the success condition.
 */
internal fun observedWithinDeadline(observedAtNanos: Long, phaseDeadlineNanos: Long): Boolean =
    observedAtNanos <= phaseDeadlineNanos

/**
 * Decides whether the pointer-lock focus-release phase may take the `makeKeyAndOrderFront`
 * fallback for the observed focus/lock state at the deadline.
 *
 * The fallback exists ONLY for a genuine injection failure where focus verifiably stayed on B:
 * A is not key, B is key, B still owns the lock, and neither focus event arrived. Any partial-
 * success, late-release, missing-event or foreign-focus state must fail instead of receiving a
 * fresh deadline.
 */
internal fun allowsPointerLockFallback(
    aKey: Boolean,
    bKey: Boolean,
    bLocked: Boolean,
    focusedA: Boolean,
    focusedB: Boolean,
): Boolean = !aKey && bKey && bLocked && !focusedA && !focusedB

private fun framesOverlap(a: NSRect, b: NSRect): Boolean =
    a.origin.x < b.origin.x + b.size.width &&
        b.origin.x < a.origin.x + a.size.width &&
        a.origin.y < b.origin.y + b.size.height &&
        b.origin.y < a.origin.y + a.size.height

private fun isPhysicalKey(event: WindowEvent, code: Scancode, state: ButtonState): Boolean =
    (event as? WindowEvent.Key)?.let { key ->
        key.physical == PhysicalKey.Named(code) && key.state == state
    } == true

private fun isLeftButton(event: WindowEvent, state: ButtonState): Boolean =
    (event as? WindowEvent.PointerButton)?.let { button ->
        button.button == MouseButton.LEFT && button.state == state
    } == true

private fun isDistinctiveScroll(event: WindowEvent, deltaX: Double, deltaY: Double): Boolean {
    val scroll = event as? WindowEvent.Scroll ?: return false
    val (x, y) = when (val delta = scroll.delta) {
        is ScrollDelta.Lines -> delta.x to delta.y
        is ScrollDelta.Pixels -> delta.x to delta.y
    }
    // The device-inversion flag owns the sign; the distinctive magnitudes identify our own event.
    return kotlin.math.abs(kotlin.math.abs(x) - kotlin.math.abs(deltaX)) < 0.5 &&
        kotlin.math.abs(kotlin.math.abs(y) - kotlin.math.abs(deltaY)) < 0.5
}

/**
 * Mirrors kffi's `postScrollWheelEvent` field-for-field, plus an event-time location so the
 * hovered-window hit-test is exercised without warping the real cursor.
 */
private fun postLocatedScrollWheelEvent(
    application: NSApplication,
    locationCg: CGPoint,
    deltaX: Double,
    deltaY: Double,
    targetWindowNumber: Long = 0L,
) {
    val wheel1 = deltaY.roundToInt()
    val wheel2 = deltaX.roundToInt()
    val cgEvent = CGEventCreateScrollWheelEvent2(
        MemorySegment.NULL,
        CGScrollEventUnit.kCGScrollEventUnitLine,
        2,
        wheel1,
        wheel2,
        0,
    )
    check(cgEvent != MemorySegment.NULL) { "CoreGraphics could not create a scroll-wheel event" }
    try {
        CGEventSetIntegerValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventScrollPhase,
            CGScrollPhase.kCGScrollPhaseEnded.value,
        )
        CGEventSetIntegerValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventMomentumPhase,
            CGMomentumScrollPhase.kCGMomentumScrollPhaseNone.value,
        )
        CGEventSetIntegerValueField(cgEvent, CGEventField.kCGScrollWheelEventIsContinuous, 0L)
        CGEventSetDoubleValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventFixedPtDeltaAxis1,
            deltaY,
        )
        CGEventSetDoubleValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventFixedPtDeltaAxis2,
            deltaX,
        )
        CGEventSetIntegerValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventPointDeltaAxis1,
            wheel1.toLong(),
        )
        CGEventSetIntegerValueField(
            cgEvent,
            CGEventField.kCGScrollWheelEventPointDeltaAxis2,
            wheel2.toLong(),
        )
        CGEventSetLocation(cgEvent, locationCg)
        if (targetWindowNumber != 0L) {
            CGEventSetIntegerValueField(
                cgEvent,
                CGEventField.kCGMouseEventWindowUnderMousePointer,
                targetWindowNumber,
            )
        }
        autoreleasePool {
            // kffi's typed NSEvent.eventWithCGEvent takes an internal _CGEventPointer, so the same
            // selector is sent directly through the public runtime.
            val nativeEvent = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                ObjCRuntime.getClass("NSEvent"),
                ObjCRuntime.sel("eventWithCGEvent:"),
                cgEvent,
            ) as MemorySegment
            check(nativeEvent != MemorySegment.NULL) {
                "AppKit could not convert the CoreGraphics scroll-wheel event"
            }
            application.postEvent_atStart(nativeEvent, false)
        }
    } finally {
        CFRelease(cgEvent)
    }
}

/** Follows the pointer-lock scenario's `postRawMotion` HID injection pattern. */
private fun postHidLeftClick(locationCg: CGPoint) {
    val source = CGEventSourceCreate(CGEventSourceStateID.kCGEventSourceStatePrivate)
    check(source != MemorySegment.NULL) { "CGEventSourceCreate returned null" }
    try {
        for (type in listOf(CGEventType.kCGEventLeftMouseDown, CGEventType.kCGEventLeftMouseUp)) {
            val event = CGEventCreateMouseEvent(
                source,
                type,
                locationCg,
                CGMouseButton.kCGMouseButtonLeft,
            )
            check(event != MemorySegment.NULL) { "CGEventCreateMouseEvent returned null" }
            try {
                CGEventSetIntegerValueField(
                    event,
                    CGEventField.kCGEventSourceUserData,
                    MULTI_WINDOW_MARKER,
                )
                CGEventPost(CGEventTapLocation.kCGHIDEventTap, event)
            } finally {
                CFRelease(event)
            }
        }
    } finally {
        CFRelease(source)
    }
}

private const val MULTI_WINDOW_MAIN_TITLE = "kadre multi-window scenario main"
private const val MULTI_WINDOW_DEBUG_TITLE = "kadre multi-window scenario debug"
private const val MULTI_WINDOW_RENAMED_TITLE = "kadre multi-window scenario main renamed"
private const val MULTI_WINDOW_MARKER: Long = 0x4B4D554C5449L
private const val MULTI_WINDOW_PHASE_TIMEOUT_SECONDS: Long = 5L
private const val TABBING_POLICY_MAIN_TITLE = "kadre tabbing-policy scenario main"
private const val TABBING_POLICY_DEBUG_TITLE = "kadre tabbing-policy scenario debug"
private const val TABBING_POLICY_MAPPING_TIMEOUT_SECONDS: Long = 5L
private const val MULTI_WINDOW_CURSOR_TIMEOUT_SECONDS: Long = 4L
private const val B_KEY_CODE: Short = 11
private const val SCROLL_HOVER_DELTA_X: Double = 3.0
private const val SCROLL_HOVER_DELTA_Y: Double = -7.0
private const val SCROLL_FALLBACK_DELTA_X: Double = 5.0
private const val SCROLL_FALLBACK_DELTA_Y: Double = 11.0
private const val FOCUS_CLICK_SETTLE_NANOS: Long = 1_500_000_000L
private const val POINTER_MOTION_SETTLE_NANOS: Long = 100_000_000L
private const val REDRAW_SETTLE_NANOS: Long = 300_000_000L
private const val CLOSE_FANOUT_SETTLE_NANOS: Long = 300_000_000L
private const val MWFS_MAIN_TITLE = "kadre multi-window-fullscreen scenario main"
private const val MWFS_DEBUG_TITLE = "kadre multi-window-fullscreen scenario debug"
private const val MWFS_MAPPING_TIMEOUT_SECONDS: Long = 5L
private const val MWFS_FULLSCREEN_TIMEOUT_SECONDS: Long = 10L
private const val MWFS_INTERACTIVE_TIMEOUT_SECONDS: Long = 5L



private const val BURST_EVENT_COUNT: Int = 256
private const val THREAD_JOIN_MILLIS: Long = 5_000L

private fun pace(host: ApplicationHost) {
    host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
}

private val NO_MODIFIERS = NSEventModifierFlags(0L)
private val FRAME_PACE = 16.milliseconds
private const val WAIT_SETTLE_DELAY_MILLIS: Long = 500L
private const val WAIT_SETTLE_FLOOR_MILLIS: Long = 400L
private val WAITUNTIL_DEADLINE_HORIZON = 600.milliseconds
private const val WAITUNTIL_MEASURE_FRAMES: Int = 5
private val PROGRAMMATIC_WAKE_HORIZON = 4.seconds
private val PROGRAMMATIC_EVENT_MASK = NSEventMask.NSEventMaskApplicationDefined
private const val PROGRAMMATIC_PHASE_DEADLINE_NANOS: Long = 2_000_000_000L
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
