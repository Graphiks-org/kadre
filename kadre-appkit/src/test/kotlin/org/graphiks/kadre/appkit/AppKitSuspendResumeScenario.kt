@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSApplicationDidBecomeActiveNotification
import org.graphiks.kffi.objc.NSApplicationDidChangeOcclusionStateNotification
import org.graphiks.kffi.objc.NSApplicationDidHideNotification
import org.graphiks.kffi.objc.NSApplicationDidResignActiveNotification
import org.graphiks.kffi.objc.NSApplicationDidUnhideNotification
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSDate_distantPast
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSNotification
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSThread
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.observe
import org.graphiks.kffi.objc.nextEventMatchingMask_untilDate_inMode_dequeue

/**
 * Native characterization of the application notifications behind suspend/resume delivery, now
 * wired in production (PR 7+). Test-only harness: per-phase callback edges are asserted exactly,
 * every notification and application callback record is asserted main-thread with no
 * <record-error> marker, and the long-wait phase asserts noncausal at-wake evidence (elapsed
 * <500ms, DidHide present in the immutable at-wake snapshot, exact [SUSPENDED]) without claiming
 * what ended the wait. Notification order, duplication and occlusion values remain MEASURE
 * evidence for controller review, not asserted.
 */
private const val PHASE_TIMEOUT_NANOS: Long = 5_000_000_000L
private const val SETTLE_NANOS: Long = 300_000_000L
private const val WATCHDOG_TIMEOUT_SECONDS: Long = 60L
private const val FOCUS_CROSS_STEPS: Int = 4
private const val GAME_WINDOW_TITLE = "kadre suspend-resume scenario game"
private const val DEBUG_WINDOW_TITLE = "kadre suspend-resume scenario debug"
private const val POST_LOOP_DRAIN_TIMEOUT_NANOS: Long = 2_000_000_000L
private const val POST_LOOP_DRAIN_POLL_MILLIS: Long = 5L
private const val POST_LOOP_DRAIN_MAX_EVENTS: Int = 64
private val FRAME_PACE = 16.milliseconds
private val LONG_WAIT = 2.seconds

/** Runs the characterization on AppKit's required process first thread. */
fun main() {
    val log = SuspendResumeScenarioLog()
    val application = SuspendResumeScenarioApplication(log)
    val completed = AtomicBoolean(false)
    val watchdog = startWatchdog(log, application, completed)
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify("suspend/resume scenario does not throw", false, error.toString())
        error.printStackTrace()
    } finally {
        try {
            loop.close()
        } catch (error: Throwable) {
            log.verify("event loop closes", false, error.toString())
        }
        completed.set(true)
        watchdog.interrupt()
    }
    application.restoreAfterLoop()
    application.printMeasurements()
    log.finish()
}

private fun startWatchdog(
    log: SuspendResumeScenarioLog,
    application: SuspendResumeScenarioApplication,
    completed: AtomicBoolean,
): Thread = Thread {
    try {
        Thread.sleep(WATCHDOG_TIMEOUT_SECONDS * 1_000L)
    } catch (_: InterruptedException) {
        return@Thread
    }
    if (!completed.get()) {
        // Preserve whatever characterization evidence exists before terminating the run.
        application.printMeasurements()
        log.verify(
            "suspend/resume scenario outer ${WATCHDOG_TIMEOUT_SECONDS}s failure deadline",
            false,
            "scenario is still running",
        )
        log.finish()
    }
}.apply {
    name = "appkit-suspend-resume-watchdog"
    isDaemon = true
    start()
}

private class SuspendResumeScenarioLog {
    private var failures = 0

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures++
        val status = if (ok) "PASS" else "FAIL"
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("$status  $label$suffix")
    }

    fun finish(): Nothing {
        println(if (failures == 0) "RESULT ok" else "RESULT fail ($failures assertion(s))")
        System.out.flush()
        exitProcess(if (failures == 0) 0 else 1)
    }
}

/** One delivered application notification, captured on the delivery thread. */
private data class NotificationRecord(
    val sequence: Int,
    val phase: String,
    val name: String,
    val mainThread: Boolean,
    val timestampNanos: Long,
    val occlusionState: Long,
)

/** One window focus event delivered through the existing kadre window-event path. */
private data class FocusEventRecord(
    val sequence: Int,
    val phase: String,
    val window: WindowId,
    val focused: Boolean,
    val timestampNanos: Long,
)

/** One Application-level suspend/resume callback delivered on the loop thread after wiring. */
private data class CallbackRecord(
    val edge: AppKitSuspendTransition,
    val phase: String,
    val timestampNanos: Long,
    val mainThread: Boolean,
)

private enum class SuspendPhase(val label: String) {
    WAIT_MAP("wait-map"),
    FOCUS_CROSS("focus-cross"),
    FOCUS_SETTLE("focus-cross"),
    HIDE_1("hide-1"),
    HIDE_1_SETTLE("hide-1"),
    UNHIDE_1("unhide-1"),
    UNHIDE_1_SETTLE("unhide-1"),
    HIDE_2_LONG_WAIT("hide-2-long-wait"),
    HIDE_2_SETTLE("hide-2-long-wait"),
    UNHIDE_2("unhide-2"),
    UNHIDE_2_SETTLE("unhide-2"),
    HIDE_3_EXIT("hide-3-exit"),
    DONE("done"),
}

private class SuspendResumeScenarioApplication(
    private val log: SuspendResumeScenarioLog,
) : Application {
    // Acquired lazily and first forced in onStart, which runBlocking calls only after
    // AppKitApplication.ensureLaunched(). Calling sharedApplication() in a property initializer
    // initializes AppKit before the foreground activation, which makes activateWithOptions()
    // fail; every AppKit access in this scenario must happen on a post-launch path.
    private val nsApplication: NSApplication by lazy { NSApplication(NSApplication.sharedApplication()) }
    private val observations = mutableListOf<AutoCloseable>()
    private val notifications = Collections.synchronizedList(mutableListOf<NotificationRecord>())
    private val focusEvents = Collections.synchronizedList(mutableListOf<FocusEventRecord>())
    private val measurementLines = Collections.synchronizedList(mutableListOf<String>())
    private val sequence = AtomicInteger(0)
    private val measurementsPrinted = AtomicBoolean(false)

    @Volatile
    private var phaseTag: String = "startup"

    var gameWindow: Window? = null
        private set
    var debugWindow: Window? = null
        private set
    private var nativeGame: NSWindow? = null
    private var nativeDebug: NSWindow? = null

    private var phase = SuspendPhase.WAIT_MAP
    private var phaseStartedAt = System.nanoTime()
    private var phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
    private var phaseActionAt = phaseStartedAt
    private var occlusionAtAction = -1L
    private var actionTaken = false
    private var settleStartedAt: Long? = null
    private var crossStep = 0
    private val crossReadbacks = mutableListOf<String>()
    private var longWaitRequestedAt = 0L
    private var longWaitElapsedNanos = -1L
    private var longWaitNotificationCount = -1
    private var longWaitNotificationsAtWake: List<NotificationRecord> = emptyList()
    private var launched = false
    private var initialHiddenState = false
    private var initialOcclusionState = -1L
    private val callbackJournal = Collections.synchronizedList(mutableListOf<CallbackRecord>())
    private var exitEnteredAt = 0L
    private var journalSizeAtExit = -1
    private var journalSnapshotAtExit: List<CallbackRecord> = emptyList()

    override fun onStart(host: ApplicationHost) {
        // Force the lazy AppKit acquisition here: onStart runs after ensureLaunched(), so
        // sharedApplication() is first called on a post-launch path. Reading the initial state
        // also records a characterization baseline.
        launched = true
        initialHiddenState = nsApplication.isHidden()
        initialOcclusionState = currentOcclusionState()
        pace(host)
        registerObservers()
        val gameResult = host.createWindow(
            WindowAttributes(
                title = GAME_WINDOW_TITLE,
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        gameWindow = gameResult.getOrNull()
        log.verify("game window creation succeeds", gameWindow != null, gameResult.toString())
        val debugResult = host.createWindow(
            WindowAttributes(
                title = DEBUG_WINDOW_TITLE,
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        debugWindow = debugResult.getOrNull()
        log.verify("debug window creation succeeds", debugWindow != null, debugResult.toString())
        if (gameWindow == null || debugWindow == null) {
            phase = SuspendPhase.DONE
            host.exit()
            return
        }
        beginPhase(SuspendPhase.WAIT_MAP)
    }

    /** Registers one independent observer per application notification under characterization. */
    private fun registerObservers() {
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        val registrations = listOf(
            "NSApplicationDidHideNotification" to NSApplicationDidHideNotification,
            "NSApplicationDidUnhideNotification" to NSApplicationDidUnhideNotification,
            "NSApplicationDidResignActiveNotification" to NSApplicationDidResignActiveNotification,
            "NSApplicationDidBecomeActiveNotification" to NSApplicationDidBecomeActiveNotification,
            "NSApplicationDidChangeOcclusionStateNotification" to NSApplicationDidChangeOcclusionStateNotification,
        )
        for ((label, name) in registrations) {
            observations += center.observe(name = name) { notification -> record(label, notification) }
        }
        log.verify(
            "five independent application notification observers registered",
            observations.size == registrations.size,
            "registered=${observations.size}",
        )
    }

    /**
     * Captures one notification on the delivery thread: name, main-thread flag, timestamp and the
     * current application occlusion state. Never throws into the native callback.
     */
    private fun record(registeredName: String, notification: NSNotification) {
        try {
            val captured = autoreleasePool {
                NotificationRecord(
                    sequence = sequence.incrementAndGet(),
                    phase = phaseTag,
                    name = ObjCRuntime.toJavaString(notification.name()).ifEmpty { registeredName },
                    mainThread = NSThread.isMainThread(),
                    timestampNanos = System.nanoTime(),
                    occlusionState = currentOcclusionState(),
                )
            }
            notifications += captured
        } catch (error: Throwable) {
            notifications += NotificationRecord(
                sequence = sequence.incrementAndGet(),
                phase = phaseTag,
                name = "$registeredName<record-error: ${error.message}>",
                mainThread = false,
                timestampNanos = System.nanoTime(),
                occlusionState = -1L,
            )
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (event is WindowEvent.Focused) {
            focusEvents += FocusEventRecord(
                sequence = sequence.incrementAndGet(),
                phase = phaseTag,
                window = window,
                focused = event.focused,
                timestampNanos = System.nanoTime(),
            )
        }
    }

    override fun onSuspended(host: ApplicationHost) {
        recordCallback(AppKitSuspendTransition.SUSPENDED)
    }

    override fun onResumed(host: ApplicationHost) {
        recordCallback(AppKitSuspendTransition.RESUMED)
    }

    override fun onExit(host: ApplicationHost) {
        exitEnteredAt = System.nanoTime()
        phaseTag = "exit"
        restoreVisibilityBestEffort()
        val closeFailures = observations.count { observation ->
            runCatching { observation.close() }.isFailure
        }
        observations.clear()
        log.verify("cleanup closes every notification observer", closeFailures == 0, "failures=$closeFailures")
        verifySuspendedAtExit()
        journalSizeAtExit = callbackJournal.size
        journalSnapshotAtExit = synchronized(callbackJournal) { callbackJournal.toList() }
    }

    /** Records one Application-level suspend/resume callback on the loop thread. */
    private fun recordCallback(edge: AppKitSuspendTransition) {
        callbackJournal += CallbackRecord(
            edge = edge,
            phase = phaseTag,
            timestampNanos = System.nanoTime(),
            mainThread = NSThread.isMainThread(),
        )
    }

    /** Exact per-phase callback-edge assertion; an empty expectation means zero callbacks. */
    private fun verifyCallbackEdges(label: String, expected: List<AppKitSuspendTransition>) {
        val actual = synchronized(callbackJournal) {
            callbackJournal.filter { it.phase == label }.map { it.edge }
        }
        log.verify("callbacks[$label] == $expected", actual == expected, "actual=$actual")
    }

    /** Expected Application callback edges per characterization phase once production is wired. */
    private fun verifyPhaseCallbacks(label: String) {
        when (label) {
            "focus-cross" -> verifyCallbackEdges(label, emptyList())
            "hide-1" -> verifyCallbackEdges(label, listOf(AppKitSuspendTransition.SUSPENDED))
            "unhide-1" -> verifyCallbackEdges(label, listOf(AppKitSuspendTransition.RESUMED))
            "hide-2-long-wait" -> {
                verifyCallbackEdges(label, listOf(AppKitSuspendTransition.SUSPENDED))
                log.verify(
                    "long wait returned early within 500ms (noncausal timing; no cause claimed)",
                    longWaitElapsedNanos >= 0L && longWaitElapsedNanos < 500_000_000L,
                    "actualMillis=${formatMillis(longWaitElapsedNanos)}",
                )
                log.verify(
                    "long wait returned early with DidHide and SUSPENDED evidence present",
                    longWaitNotificationsAtWake.any { it.name == "NSApplicationDidHideNotification" },
                    "atWake=${longWaitNotificationsAtWake.map { it.name }} " +
                        "elapsedMillis=${formatMillis(longWaitElapsedNanos)}",
                )
            }
            "unhide-2" -> verifyCallbackEdges(label, listOf(AppKitSuspendTransition.RESUMED))
        }
    }

    /** Suspended-at-exit: the actual hide-3 SUSPENDED is last, delivered before onExit, no RESUMED after. */
    private fun verifySuspendedAtExit() {
        val journal = synchronized(callbackJournal) { callbackJournal.toList() }
        val hide3Index = journal.indexOfLast {
            it.phase == SuspendPhase.HIDE_3_EXIT.label && it.edge == AppKitSuspendTransition.SUSPENDED
        }
        val last = journal.lastOrNull()
        val noResumedAfter = hide3Index >= 0 &&
            journal.subList(hide3Index + 1, journal.size).none { it.edge == AppKitSuspendTransition.RESUMED }
        log.verify(
            "suspended-at-exit delivers actual SUSPENDED before onExit and no RESUMED",
            hide3Index >= 0 && last != null && last.edge == AppKitSuspendTransition.SUSPENDED &&
                last.timestampNanos <= exitEnteredAt && noResumedAfter,
            "hide3Index=$hide3Index last=${last?.edge} noResumedAfter=$noResumedAfter " +
                "lastAt=${last?.timestampNanos} exitEnteredAt=$exitEnteredAt",
        )
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == SuspendPhase.DONE) return
        // The long-wait action turn installs its own bounded deadline; the frame pace must not
        // overwrite it. Every other turn keeps the scenario pumping at frame pace.
        if (phase == SuspendPhase.HIDE_2_LONG_WAIT && !actionTaken) {
            advanceHideTwoLongWait(host)
            return
        }
        pace(host)
        when (phase) {
            SuspendPhase.WAIT_MAP -> advanceWaitMap(host)
            SuspendPhase.FOCUS_CROSS -> advanceFocusCross(host)
            SuspendPhase.FOCUS_SETTLE -> advanceSettle(host, SuspendPhase.HIDE_1)
            SuspendPhase.HIDE_1 ->
                advanceVisibilityAction(host, hide = true, activate = false, SuspendPhase.HIDE_1_SETTLE)
            SuspendPhase.HIDE_1_SETTLE -> advanceSettle(host, SuspendPhase.UNHIDE_1)
            SuspendPhase.UNHIDE_1 ->
                advanceVisibilityAction(host, hide = false, activate = false, SuspendPhase.UNHIDE_1_SETTLE)
            SuspendPhase.UNHIDE_1_SETTLE -> advanceSettle(host, SuspendPhase.HIDE_2_LONG_WAIT)
            SuspendPhase.HIDE_2_LONG_WAIT -> advanceHideTwoLongWait(host)
            SuspendPhase.HIDE_2_SETTLE -> advanceSettle(host, SuspendPhase.UNHIDE_2)
            SuspendPhase.UNHIDE_2 ->
                advanceVisibilityAction(host, hide = false, activate = true, SuspendPhase.UNHIDE_2_SETTLE)
            SuspendPhase.UNHIDE_2_SETTLE -> advanceSettle(host, SuspendPhase.HIDE_3_EXIT)
            SuspendPhase.HIDE_3_EXIT -> advanceHideThreeExit(host)
            SuspendPhase.DONE -> Unit
        }
    }

    private fun advanceWaitMap(host: ApplicationHost) {
        if (nativeGame == null) nativeGame = findNativeWindow(GAME_WINDOW_TITLE)
        if (nativeDebug == null) nativeDebug = findNativeWindow(DEBUG_WINDOW_TITLE)
        val game = nativeGame
        val debug = nativeDebug
        val mapped = game != null && debug != null &&
            game.isVisible() && debug.isVisible() &&
            game.windowNumber() != 0L && debug.windowNumber() != 0L
        if (mapped) {
            log.verify("both scenario windows map natively within the deadline", true)
            log.verify(
                "no suspend/resume callback before windows map",
                callbackJournal.isEmpty(),
                "journal=$callbackJournal",
            )
            beginPhase(SuspendPhase.FOCUS_CROSS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify(
                "both scenario windows map natively within the deadline",
                false,
                "game=$game debug=$debug",
            )
            abort(host)
        }
    }

    /**
     * Exercises the intra-app key-window focus cross, one crossing per turn with a same-turn
     * readback so foreign focus changes between turns cannot race the harness. The application
     * notifications this cross produces are recorded and reported, not asserted: whether an
     * intra-app focus cross may suspend is exactly what characterization must not prejudge.
     */
    private fun advanceFocusCross(host: ApplicationHost) {
        val game = nativeGame
        val debug = nativeDebug
        if (game == null || debug == null) {
            log.verify("intra-app focus cross has both native windows", false, "game=$game debug=$debug")
            abort(host)
            return
        }
        if (!actionTaken) {
            actionTaken = true
            phaseActionAt = System.nanoTime()
            occlusionAtAction = currentOcclusionState()
        }
        val targetDebug = crossStep % 2 == 0
        val target = if (targetDebug) debug else game
        target.makeKeyAndOrderFront(MemorySegment.NULL)
        val gameKey = game.isKeyWindow()
        val debugKey = debug.isKeyWindow()
        crossReadbacks +=
            "step=$crossStep target=${if (targetDebug) "debug" else "game"} gameKey=$gameKey debugKey=$debugKey"
        val moved = if (targetDebug) debugKey && !gameKey else gameKey && !debugKey
        if (!moved) {
            if (System.nanoTime() >= phaseDeadline) {
                log.verify(
                    "intra-app focus cross moves the key window",
                    false,
                    crossReadbacks.joinToString(),
                )
                abort(host)
            }
            return
        }
        crossStep++
        if (crossStep >= FOCUS_CROSS_STEPS) {
            log.verify(
                "intra-app focus cross moves the key window",
                true,
                crossReadbacks.joinToString(),
            )
            beginPhase(SuspendPhase.FOCUS_SETTLE)
        }
    }

    /** Drives one hide or unhide action and waits for the visibility transition within the deadline. */
    private fun advanceVisibilityAction(
        host: ApplicationHost,
        hide: Boolean,
        activate: Boolean,
        settle: SuspendPhase,
    ) {
        if (!actionTaken) {
            actionTaken = true
            phaseActionAt = System.nanoTime()
            occlusionAtAction = currentOcclusionState()
            if (hide) {
                nsApplication.hide(MemorySegment.NULL)
            } else {
                nsApplication.unhide(MemorySegment.NULL)
            }
            if (activate) nsApplication.activateIgnoringOtherApps(true)
            return
        }
        val hidden = nsApplication.isHidden()
        val transitioned = if (hide) hidden else !hidden
        if (transitioned) {
            log.verify("${phase.label} drives the application visibility transition", true, "isHidden=$hidden")
            beginPhase(settle)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify("${phase.label} drives the application visibility transition", false, "isHidden=$hidden")
            abort(host)
        }
    }

    /**
     * Second hide cycle under one long but bounded [ControlFlow.WaitUntil]. Production suspend
     * delivery and its wake are wired (PR 7+), so the pump may return early on a native event, on
     * the production wake, or at the deadline; this scenario asserts only noncausal at-wake
     * evidence — elapsed time, the DidHide notification present in the at-wake snapshot, and the
     * exact SUSPENDED callback — never which of those ended the wait. The wait is bounded by
     * [LONG_WAIT] and backed by the outer watchdog, so it cannot hang the run.
     */
    private fun advanceHideTwoLongWait(host: ApplicationHost) {
        if (!actionTaken) {
            actionTaken = true
            phaseActionAt = System.nanoTime()
            occlusionAtAction = currentOcclusionState()
            nsApplication.hide(MemorySegment.NULL)
            longWaitRequestedAt = System.nanoTime()
            host.controlFlow = ControlFlow.WaitUntil(host.now() + LONG_WAIT)
            return
        }
        // The pump returned: a native event, the production wake or the deadline may have ended the
        // wait; only the co-occurring evidence is snapshotted immutably, never a cause.
        longWaitElapsedNanos = System.nanoTime() - longWaitRequestedAt
        longWaitNotificationsAtWake = synchronized(notifications) {
            notifications.filter { it.phase == phase.label }.toList()
        }
        longWaitNotificationCount = longWaitNotificationsAtWake.size
        val hidden = nsApplication.isHidden()
        log.verify(
            "${phase.label} drives the application visibility transition",
            hidden,
            "isHidden=$hidden",
        )
        if (!hidden) {
            abort(host)
            return
        }
        beginPhase(SuspendPhase.HIDE_2_SETTLE)
    }

    /**
     * Terminal characterization (controller ruling: option a). Hide, wait through normal loop steps
     * until the actual application onSuspended has been delivered, and only then exit while the
     * application remains suspended. DidHide is asynchronous (~16 ms), so hide()+exit() in one turn
     * cannot prove this property.
     */
    private fun advanceHideThreeExit(host: ApplicationHost) {
        if (!actionTaken) {
            actionTaken = true
            phaseActionAt = System.nanoTime()
            nsApplication.hide(MemorySegment.NULL)
            return
        }
        val delivered = synchronized(callbackJournal) {
            callbackJournal.any {
                it.phase == phase.label && it.edge == AppKitSuspendTransition.SUSPENDED
            }
        }
        if (delivered) {
            host.exit()  // exit while the application remains suspended
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify("hide-3-exit delivers onSuspended before exit", false, "journal=$callbackJournal")
            host.exit()
        }
    }

    /** Collects late notifications for one settle window, then reports the phase's MEASURE lines. */
    private fun advanceSettle(host: ApplicationHost, next: SuspendPhase) {
        val startedAt = settleStartedAt
        if (startedAt == null) {
            settleStartedAt = System.nanoTime()
            return
        }
        if (System.nanoTime() - startedAt < SETTLE_NANOS) return
        emitPhaseMeasurements(phase.label)
        verifyPhaseCallbacks(phase.label)
        if (next == SuspendPhase.DONE) {
            phase = SuspendPhase.DONE
            phaseTag = SuspendPhase.DONE.label
            host.exit()
        } else {
            beginPhase(next)
        }
    }

    /** Accumulates the complete MEASURE lines for one characterization phase. */
    private fun emitPhaseMeasurements(label: String) {
        val records = synchronized(notifications) { notifications.filter { it.phase == label } }
        val focus = synchronized(focusEvents) { focusEvents.filter { it.phase == label } }
        val occlusionAtSettle = currentOcclusionState()
        measurementLines += "MEASURE $label order=[${records.joinToString { "${it.sequence}:${it.name}" }}]"
        measurementLines += "MEASURE $label detail=[${records.joinToString { formatRecord(it) }}]"
        measurementLines += "MEASURE $label duplication=[${records.groupingBy { it.name }.eachCount().entries.joinToString { "${it.key}=${it.value}" }}]"
        measurementLines += "MEASURE $label occlusion action=$occlusionAtAction settle=$occlusionAtSettle perNotification=[${records.joinToString { it.occlusionState.toString() }}]"
        measurementLines += "MEASURE $label mainThread perNotification=[${records.joinToString { it.mainThread.toString() }}] distinct=${records.map { it.mainThread }.distinct()}"
        measurementLines += "MEASURE $label focusEvents=[${focus.joinToString { "${it.sequence}:${it.window.raw}:focused=${it.focused}" }}]"
        if (label == SuspendPhase.HIDE_2_LONG_WAIT.label) {
            measurementLines += "MEASURE $label wait requestedMillis=${LONG_WAIT.inWholeMilliseconds} " +
                "actualMillis=${formatMillis(longWaitElapsedNanos)} notificationsPresentAtWake=$longWaitNotificationCount"
        }
    }

    private fun formatRecord(record: NotificationRecord): String {
        val lateMillis = (record.timestampNanos - phaseActionAt) / 1_000_000.0
        return "${record.sequence}:${record.name}:main=${record.mainThread}:occ=${record.occlusionState}:" +
            "lateMs=${String.format(java.util.Locale.ROOT, "%.3f", lateMillis)}"
    }

    private fun formatMillis(nanos: Long): String =
        String.format(java.util.Locale.ROOT, "%.3f", nanos / 1_000_000.0)

    private fun beginPhase(next: SuspendPhase) {
        phase = next
        phaseTag = next.label
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
        actionTaken = false
        settleStartedAt = null
        crossStep = 0
    }

    private fun abort(host: ApplicationHost) {
        phase = SuspendPhase.DONE
        phaseTag = SuspendPhase.DONE.label
        host.exit()
    }

    private fun currentOcclusionState(): Long =
        runCatching { nsApplication.occlusionState().rawValue }.getOrDefault(-1L)

    /** Finds a live native window by title: a closed window can linger in `NSApplication.windows()`. */
    private fun findNativeWindow(title: String): NSWindow? {
        val windows = NSArray(nsApplication.windows())
        for (index in 0L until windows.count()) {
            val window = NSWindow(windows.objectAtIndex(index))
            if (autoreleasePool { window.titleAsString() } == title) return window
        }
        return null
    }

    /** Best-effort restoration of application visibility and frontmost state; never throws. */
    private fun restoreVisibilityBestEffort() {
        if (!launched) return
        val restored = runCatching {
            if (nsApplication.isHidden()) nsApplication.unhide(MemorySegment.NULL)
            nsApplication.activateIgnoringOtherApps(true)
        }
        if (restored.isFailure) {
            println("WARN  visibility restore failed: ${restored.exceptionOrNull()?.message}")
        }
    }

    /** Post-loop safety net: restore visibility/frontmost state and close any window still open. */
    fun restoreAfterLoop() {
        phaseTag = "cleanup"
        // Strict, byte-for-byte no-callback proof against the snapshot taken in onExit (the last
        // in-loop point). restoreAfterLoop runs after loop.close(), so this also covers loop.close().
        val journalAtCleanupStart = synchronized(callbackJournal) { callbackJournal.toList() }
        log.verify(
            "no application callback after runBlocking returns",
            journalSizeAtExit >= 0 &&
                journalAtCleanupStart.size == journalSizeAtExit &&
                journalAtCleanupStart == journalSnapshotAtExit,
            "atExit=$journalSizeAtExit now=${journalAtCleanupStart.size}",
        )
        // Only touch AppKit when launch completed; otherwise nsApplication was never acquired and
        // there is no application state to restore.
        if (launched) {
            restoreVisibilityBestEffort()
            // Snapshot immediately before the post-loop spin so we can prove the spin itself
            // delivers no Application suspend/resume callback (controller requirement).
            val journalBeforeSpin = synchronized(callbackJournal) { callbackJournal.toList() }
            val drain = runCatching { drainPostLoopRunLoop() }
            if (drain.isFailure) {
                println("WARN  post-loop drain failed: ${drain.exceptionOrNull()?.message}")
            }
            val journalAfterSpin = synchronized(callbackJournal) { callbackJournal.toList() }
            log.verify(
                "post-loop drain delivers no application callback",
                journalAfterSpin == journalBeforeSpin,
                "before=${journalBeforeSpin.size} after=${journalAfterSpin.size}",
            )
            val hidden = runCatching { nsApplication.isHidden() }
            log.verify(
                "cleanup leaves the application visible",
                hidden.getOrDefault(true) == false,
                hidden.toString(),
            )
        }
        val windowCloseFailures = listOfNotNull(gameWindow, debugWindow).count { window ->
            runCatching { window.close() }.isFailure
        }
        if (windowCloseFailures > 0) {
            println("WARN  cleanup window close failures=$windowCloseFailures")
        }
        // Final byte-for-byte proof after the entire post-loop teardown (loop.close() already done,
        // spin + visibility restore + window close done): still identical to the onExit snapshot.
        val journalAtCleanupEnd = synchronized(callbackJournal) { callbackJournal.toList() }
        log.verify(
            "no application callback after cleanup completes",
            journalAtCleanupEnd == journalSnapshotAtExit,
            "atExit=${journalSnapshotAtExit.size} now=${journalAtCleanupEnd.size}",
        )
    }

    /**
     * Bounded post-loop drain (controller-approved cleanup option i; test-harness only). Option (a)
     * intentionally exits while the application is hidden, and unhide is a run-loop transaction, so
     * once the event loop has stopped nothing commits the pending unhide unless the run loop is spun
     * here. Each iteration drains pending events without blocking, turns the run loop once, and sleeps
     * briefly, repeating until the application is visible or the explicit deadline expires. Production
     * observers are already closed, so this cannot deliver an Application suspend/resume callback.
     */
    private fun drainPostLoopRunLoop() {
        val deadline = System.nanoTime() + POST_LOOP_DRAIN_TIMEOUT_NANOS
        var hidden = nsApplication.isHidden()
        while (hidden && System.nanoTime() < deadline) {
            var drained = 0
            while (drained < POST_LOOP_DRAIN_MAX_EVENTS) {
                val event = nsApplication.nextEventMatchingMask_untilDate_inMode_dequeue(
                    NSEventMask.NSEventMaskAny,
                    NSDate_distantPast(),
                    NSDefaultRunLoopMode,
                    true,
                )
                if (event == MemorySegment.NULL) break
                drained++
            }
            AppKitRuntime.turnRunLoop()
            Thread.sleep(POST_LOOP_DRAIN_POLL_MILLIS)
            hidden = nsApplication.isHidden()
        }
    }

    /**
     * Prints every accumulated MEASURE line exactly once, after all characterization phases and
     * cleanup have completed, followed by the complete ordered evidence for controller review.
     */
    fun printMeasurements() {
        if (!measurementsPrinted.compareAndSet(false, true)) return
        val lines = synchronized(measurementLines) { measurementLines.toList() }
        val allNotifications = synchronized(notifications) { notifications.toList() }
        val allFocus = synchronized(focusEvents) { focusEvents.toList() }
        lines.forEach(::println)
        if (launched) {
            println("MEASURE startup initialHidden=$initialHiddenState initialOcclusion=$initialOcclusionState")
        }
        val startup = allNotifications.filter { it.phase == "startup" }
        println("MEASURE startup notifications=[${startup.joinToString { "${it.sequence}:${it.name}:main=${it.mainThread}:occ=${it.occlusionState}" }}]")
        val cleanup = allNotifications.filter { it.phase == "exit" || it.phase == "cleanup" }
        println("MEASURE cleanup notifications=[${cleanup.joinToString { "${it.sequence}:${it.name}:main=${it.mainThread}:occ=${it.occlusionState}" }}]")
        val journal = synchronized(callbackJournal) { callbackJournal.toList() }
        println("MEASURE callbacks total=${journal.size} order=[${journal.joinToString { "${it.edge}:${it.phase}:main=${it.mainThread}:t=${it.timestampNanos}" }}]")
        println("MEASURE callbackJournalAtExitSize=$journalSizeAtExit currentSize=${journal.size}")
        println("MEASURE summary notificationsTotal=${allNotifications.size} focusEventsTotal=${allFocus.size}")
        println("MEASURE summary notificationOrder=[${allNotifications.joinToString { "${it.sequence}:${it.phase}:${it.name}:main=${it.mainThread}:occ=${it.occlusionState}:t=${it.timestampNanos}" }}]")
        println("MEASURE summary focusOrder=[${allFocus.joinToString { "${it.sequence}:${it.phase}:${it.window.raw}:focused=${it.focused}:t=${it.timestampNanos}" }}]")
        // F3 global final-snapshot assertions: no <record-error> marker, and every notification
        // (startup/exit/cleanup included) and every application callback record is main-thread.
        // Empty startup/cleanup groups are allowed; nothing here asserts counts or order.
        log.verify(
            "no notification record contains a <record-error: marker",
            allNotifications.none { "<record-error:" in it.name },
            "offenders=${allNotifications.filter { "<record-error:" in it.name }.map { it.name }}",
        )
        log.verify(
            "every notification record is main-thread (startup/exit/cleanup included)",
            allNotifications.all { it.mainThread },
            "offenders=${allNotifications.filter { !it.mainThread }.map { "${it.sequence}:${it.phase}:${it.name}" }}",
        )
        log.verify(
            "every application suspend/resume callback record is main-thread",
            journal.all { it.mainThread },
            "offenders=${journal.filter { !it.mainThread }.map { "${it.edge}:${it.phase}" }}",
        )
        System.out.flush()
    }
}

private fun pace(host: ApplicationHost) {
    host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
}
