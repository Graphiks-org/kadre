@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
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
import org.graphiks.kffi.objc.NSRunningApplication
import org.graphiks.kffi.objc.NSThread
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWorkspace
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.observe
import org.graphiks.kffi.objc.nextEventMatchingMask_untilDate_inMode_dequeue

/**
 * PR 7 integration: isolated native characterization of NORMAL last-window-closed behavior.
 *
 * Test-only and purely observational (controller ruling): it maps windows, closes them down to zero
 * while the production suspend/resume observers are active, then reopens/activates a window, and
 * reports — via MEASURE lines — occlusion values, application notifications, per-notification and
 * per-phase state snapshots (current pid, frontmost pid, isActive, application occlusion raw, and per
 * native window isVisible + window occlusionState raw), and whether any Application onSuspended /
 * onResumed callback was delivered. It does NOT assert a suspend/resume outcome and does not change
 * any mapping; the brief reserves that judgment for controller review. Only harness-validity and
 * cleanup-safety properties are asserted.
 *
 * Per the controller, the SDK documents NSApplicationOcclusionStateVisible = 1<<1 as "at least part of
 * any window owned by this application is visible" (clear = all parts of all windows completely
 * occluded, e.g. covered by another frontmost application), so isVisible=true can coexist with the
 * Visible bit clear. The snapshots exist to distinguish that documented coverage case from a genuine
 * oscillation while frontmost/active with demonstrably unoccluded windows.
 */
private const val PHASE_TIMEOUT_NANOS: Long = 5_000_000_000L
private const val SETTLE_NANOS: Long = 1_000_000_000L
private const val OCCLUSION_VISIBLE_BIT: Long = 2L // NSApplicationOcclusionStateVisible = 1 << 1
private const val WATCHDOG_TIMEOUT_SECONDS: Long = 90L
private const val GAME_WINDOW_TITLE = "kadre last-window-close scenario game"
private const val DEBUG_WINDOW_TITLE = "kadre last-window-close scenario debug"
private const val REOPEN_WINDOW_TITLE = "kadre last-window-close scenario reopened"
private const val POST_LOOP_DRAIN_TIMEOUT_NANOS: Long = 2_000_000_000L
private const val POST_LOOP_DRAIN_POLL_MILLIS: Long = 5L
private const val POST_LOOP_DRAIN_MAX_EVENTS: Int = 64
private val FRAME_PACE = 16.milliseconds

/** Runs the characterization on AppKit's required process first thread. */
fun main() {
    val log = LastWindowCloseScenarioLog()
    val application = LastWindowCloseScenarioApplication(log)
    val completed = AtomicBoolean(false)
    val watchdog = startWatchdog(log, application, completed)
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify("last-window-close scenario does not throw", false, error.toString())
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
    log: LastWindowCloseScenarioLog,
    application: LastWindowCloseScenarioApplication,
    completed: AtomicBoolean,
): Thread = Thread {
    try {
        Thread.sleep(WATCHDOG_TIMEOUT_SECONDS * 1_000L)
    } catch (_: InterruptedException) {
        return@Thread
    }
    if (!completed.get()) {
        application.printMeasurements()
        log.verify(
            "last-window-close scenario outer ${WATCHDOG_TIMEOUT_SECONDS}s failure deadline",
            false,
            "scenario is still running",
        )
        log.finish()
    }
}.apply {
    name = "appkit-last-window-close-watchdog"
    isDaemon = true
    start()
}

private class LastWindowCloseScenarioLog {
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
private data class CloseNotificationRecord(
    val sequence: Int,
    val phase: String,
    val name: String,
    val mainThread: Boolean,
    val timestampNanos: Long,
    val occlusionState: Long,
)

/** One Application-level suspend/resume callback delivered on the loop thread. */
private data class CloseCallbackRecord(
    val edge: AppKitSuspendTransition,
    val phase: String,
    val timestampNanos: Long,
    val mainThread: Boolean,
)

private enum class ClosePhase(val label: String) {
    WAIT_MAP("wait-map"),
    CLOSE_WINDOWS("last-window-close"),
    CLOSE_SETTLE("last-window-close"),
    REOPEN("reopen"),
    REOPEN_SETTLE("reopen"),
    DONE("done"),
}

private class LastWindowCloseScenarioApplication(
    private val log: LastWindowCloseScenarioLog,
) : Application {
    /** Per-native-window observational state at a snapshot point. */
    private data class WindowState(val title: String, val isVisible: Boolean, val occlusionRaw: Long)

    /** Full observational state snapshot captured at a characterization point. */
    private data class StateSnapshot(
        val label: String,
        val timestampNanos: Long,
        val currentPid: Int,
        val frontmostPid: Int,
        val isActive: Boolean,
        val appOcclusionRaw: Long,
        val windows: List<WindowState>,
    )

    // Acquired lazily and first forced in onStart (a post-launch path), matching the suspend scenario:
    // calling sharedApplication() in a property initializer initializes AppKit before foreground
    // activation and makes activateWithOptions() fail.
    private val nsApplication: NSApplication by lazy { NSApplication(NSApplication.sharedApplication()) }
    private val observations = mutableListOf<AutoCloseable>()
    private val notifications = Collections.synchronizedList(mutableListOf<CloseNotificationRecord>())
    private val snapshots = Collections.synchronizedList(mutableListOf<StateSnapshot>())
    private val measurementLines = Collections.synchronizedList(mutableListOf<String>())
    private val callbackJournal = Collections.synchronizedList(mutableListOf<CloseCallbackRecord>())
    private val sequence = AtomicInteger(0)
    private val measurementsPrinted = AtomicBoolean(false)

    @Volatile
    private var phaseTag: String = "startup"

    private var launched = false
    private var initialHiddenState = false
    private var initialOcclusionState = -1L
    private var gameWindow: Window? = null
    private var debugWindow: Window? = null
    private var reopenedWindow: Window? = null
    private var nativeGame: NSWindow? = null
    private var nativeDebug: NSWindow? = null
    private var nativeReopened: NSWindow? = null

    private var phase = ClosePhase.WAIT_MAP
    private var phaseStartedAt = System.nanoTime()
    private var phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
    private var phaseActionAt = phaseStartedAt
    private var closeStep = 0
    private var reopenStep = 0
    private var settleStartedAt: Long? = null
    private var occlusionBeforeClose = -1L
    private var occlusionAfterClose = -1L
    private var journalSizeBeforeReopen = -1

    private var journalSizeAtExit = -1
    private var journalSnapshotAtExit: List<CloseCallbackRecord> = emptyList()

    override fun onStart(host: ApplicationHost) {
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
            phase = ClosePhase.DONE
            host.exit()
            return
        }
        beginPhase(ClosePhase.WAIT_MAP)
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

    /** Captures one notification on the delivery thread, plus a state snapshot; never throws. */
    private fun record(registeredName: String, notification: NSNotification) {
        val seq = sequence.incrementAndGet()
        try {
            val captured = autoreleasePool {
                CloseNotificationRecord(
                    sequence = seq,
                    phase = phaseTag,
                    name = ObjCRuntime.toJavaString(notification.name()).ifEmpty { registeredName },
                    mainThread = NSThread.isMainThread(),
                    timestampNanos = System.nanoTime(),
                    occlusionState = currentOcclusionState(),
                )
            }
            notifications += captured
        } catch (error: Throwable) {
            notifications += CloseNotificationRecord(
                sequence = seq,
                phase = phaseTag,
                name = "$registeredName<record-error: ${error.message}>",
                mainThread = false,
                timestampNanos = System.nanoTime(),
                occlusionState = -1L,
            )
        }
        // Observational state snapshot at each notification (controller-requested); never throws.
        captureSnapshot("notif#$seq")
    }

    override fun onSuspended(host: ApplicationHost) {
        recordCallback(AppKitSuspendTransition.SUSPENDED)
    }

    override fun onResumed(host: ApplicationHost) {
        recordCallback(AppKitSuspendTransition.RESUMED)
    }

    private fun recordCallback(edge: AppKitSuspendTransition) {
        callbackJournal += CloseCallbackRecord(
            edge = edge,
            phase = phaseTag,
            timestampNanos = System.nanoTime(),
            mainThread = NSThread.isMainThread(),
        )
    }

    override fun onExit(host: ApplicationHost) {
        phaseTag = "exit"
        restoreVisibilityBestEffort()
        val closeFailures = observations.count { observation ->
            runCatching { observation.close() }.isFailure
        }
        observations.clear()
        log.verify("cleanup closes every notification observer", closeFailures == 0, "failures=$closeFailures")
        journalSizeAtExit = callbackJournal.size
        journalSnapshotAtExit = synchronized(callbackJournal) { callbackJournal.toList() }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == ClosePhase.DONE) return
        when (phase) {
            ClosePhase.WAIT_MAP -> advanceWaitMap(host)
            ClosePhase.CLOSE_WINDOWS -> advanceCloseWindows(host)
            ClosePhase.CLOSE_SETTLE -> advanceCloseSettle(host)
            ClosePhase.REOPEN -> advanceReopen(host)
            ClosePhase.REOPEN_SETTLE -> advanceReopenSettle(host)
            ClosePhase.DONE -> Unit
        }
        if (phase != ClosePhase.DONE) pace(host)
    }

    /** Waits for both native windows to map, then moves to the window-close characterization. */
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
            captureSnapshot("baseline-mapped")
            beginPhase(ClosePhase.CLOSE_WINDOWS)
            return
        }
        if (System.nanoTime() >= phaseDeadline) {
            log.verify("both scenario windows map natively within the deadline", false, "game=$game debug=$debug")
            abort(host)
        }
    }

    /**
     * Closes the windows down to zero while the production observers are active. The first close
     * leaves one window open; the second close is the LAST window close. State snapshots are captured
     * before and after so the report shows the application/window occlusion and frontmost state around
     * the transition. The suspend outcome itself is reported, not asserted.
     */
    private fun advanceCloseWindows(host: ApplicationHost) {
        when (closeStep) {
            0 -> {
                phaseActionAt = System.nanoTime()
                captureSnapshot("before-close")
                occlusionBeforeClose = currentOcclusionState()
                gameWindow?.close()
                closeStep = 1
            }
            1 -> {
                debugWindow?.close()
                closeStep = 2
            }
            else -> {
                captureSnapshot("after-close")
                occlusionAfterClose = currentOcclusionState()
                beginPhase(ClosePhase.CLOSE_SETTLE)
            }
        }
    }

    /** Lets late notifications arrive over a 1 s settle, verifies the windows closed, then reopens. */
    private fun advanceCloseSettle(host: ApplicationHost) {
        val startedAt = settleStartedAt
        if (startedAt == null) {
            settleStartedAt = System.nanoTime()
            return
        }
        if (System.nanoTime() - startedAt < SETTLE_NANOS) return
        captureSnapshot("close-settle")
        val occlusionAtCloseSettle = currentOcclusionState()
        log.verify(
            "windowless settle leaves the Visible bit clear",
            (occlusionAtCloseSettle and OCCLUSION_VISIBLE_BIT) == 0L,
            "appOcc=$occlusionAtCloseSettle",
        )
        val suspendedAfterClose = synchronized(callbackJournal) {
            callbackJournal.count { it.edge == AppKitSuspendTransition.SUSPENDED }
        }
        log.verify(
            "windowless settle delivered exactly one SUSPENDED",
            suspendedAfterClose == 1,
            "suspended=$suspendedAfterClose",
        )
        val gameGone = nativeGame?.isVisible() == false
        val debugGone = nativeDebug?.isVisible() == false
        log.verify("both scenario windows close natively", gameGone && debugGone, "gameGone=$gameGone debugGone=$debugGone")
        emitCloseMeasurements()
        journalSizeBeforeReopen = callbackJournal.size
        beginPhase(ClosePhase.REOPEN)
    }

    /**
     * Reopen/activation phase (controller-requested): create and map a fresh window and explicitly
     * activate the test application, to distinguish a windowless/coverage suspend from a stuck state
     * and to test whether a real RESUMED edge balances the earlier SUSPENDED. Observational only.
     */
    private fun advanceReopen(host: ApplicationHost) {
        when (reopenStep) {
            0 -> {
                captureSnapshot("reopen-before-create")
                val result = host.createWindow(
                    WindowAttributes(
                        title = REOPEN_WINDOW_TITLE,
                        size = LogicalSize(480.0, 360.0),
                        visible = true,
                        resizable = true,
                        activateOnShow = true,
                    ),
                )
                reopenedWindow = result.getOrNull()
                log.verify("reopen window creation succeeds", reopenedWindow != null, result.toString())
                if (reopenedWindow == null) {
                    abort(host)
                    return
                }
                reopenStep = 1
            }
            1 -> {
                if (nativeReopened == null) nativeReopened = findNativeWindow(REOPEN_WINDOW_TITLE)
                val reopened = nativeReopened
                val mapped = reopened != null && reopened.isVisible() && reopened.windowNumber() != 0L
                if (mapped) {
                    captureSnapshot("reopen-mapped")
                    // Explicitly activate the test application so coverage by another frontmost app
                    // is removed before judging whether the Visible bit and a RESUMED edge follow.
                    nsApplication.activateIgnoringOtherApps(true)
                    captureSnapshot("reopen-activated")
                    beginPhase(ClosePhase.REOPEN_SETTLE)
                    return
                }
                if (System.nanoTime() >= phaseDeadline) {
                    log.verify("reopen window maps natively within the deadline", false, "reopened=$reopened")
                    abort(host)
                }
            }
        }
    }

    /** Lets the reopen settle for 1 s, captures final state, reports MEASURE, then exits visible. */
    private fun advanceReopenSettle(host: ApplicationHost) {
        val startedAt = settleStartedAt
        if (startedAt == null) {
            settleStartedAt = System.nanoTime()
            return
        }
        if (System.nanoTime() - startedAt < SETTLE_NANOS) return
        captureSnapshot("reopen-settle")
        val occlusionAtReopenSettle = currentOcclusionState()
        log.verify(
            "reopen settle restores the Visible bit",
            (occlusionAtReopenSettle and OCCLUSION_VISIBLE_BIT) != 0L,
            "appOcc=$occlusionAtReopenSettle",
        )
        val journalAfterReopen = synchronized(callbackJournal) { callbackJournal.toList() }
        val suspendedAfterReopen = journalAfterReopen.count { it.edge == AppKitSuspendTransition.SUSPENDED }
        val resumedAfterReopen = journalAfterReopen.count { it.edge == AppKitSuspendTransition.RESUMED }
        log.verify(
            "reopen delivered exactly one balancing RESUMED",
            resumedAfterReopen == 1 && suspendedAfterReopen == 1,
            "resumed=$resumedAfterReopen suspended=$suspendedAfterReopen total=${journalAfterReopen.size}",
        )
        val reopenedVisible = nativeReopened?.isVisible() == true
        log.verify("reopen window is visible after settle", reopenedVisible, "reopenedVisible=$reopenedVisible")
        emitReopenMeasurements()
        phase = ClosePhase.DONE
        phaseTag = ClosePhase.DONE.label
        host.exit()
    }

    /** Accumulates the MEASURE lines for the window-close characterization. */
    private fun emitCloseMeasurements() {
        val label = ClosePhase.CLOSE_WINDOWS.label
        val records = synchronized(notifications) { notifications.filter { it.phase == label } }
        val occlusionAtSettle = currentOcclusionState()
        measurementLines += "MEASURE $label order=[${records.joinToString { "${it.sequence}:${it.name}" }}]"
        measurementLines += "MEASURE $label detail=[${records.joinToString { formatRecord(it) }}]"
        measurementLines += "MEASURE $label duplication=[${records.groupingBy { it.name }.eachCount().entries.joinToString { "${it.key}=${it.value}" }}]"
        measurementLines += "MEASURE $label occlusion beforeClose=$occlusionBeforeClose afterClose=$occlusionAfterClose settle=$occlusionAtSettle perNotification=[${records.joinToString { it.occlusionState.toString() }}]"
        measurementLines += "MEASURE $label mainThread perNotification=[${records.joinToString { it.mainThread.toString() }}] distinct=${records.map { it.mainThread }.distinct()}"
        val journal = synchronized(callbackJournal) { callbackJournal.toList() }
        measurementLines += "MEASURE $label callbacks total=${journal.size} order=[${journal.joinToString { "${it.edge}:${it.phase}:main=${it.mainThread}" }}]"
    }

    /** Accumulates the MEASURE lines for the reopen/activation characterization. */
    private fun emitReopenMeasurements() {
        val label = ClosePhase.REOPEN.label
        val records = synchronized(notifications) { notifications.filter { it.phase == label } }
        val journal = synchronized(callbackJournal) { callbackJournal.toList() }
        val reopenEdges = journal.drop(journalSizeBeforeReopen.coerceAtLeast(0))
        val occlusionAtSettle = currentOcclusionState()
        measurementLines += "MEASURE $label order=[${records.joinToString { "${it.sequence}:${it.name}" }}]"
        measurementLines += "MEASURE $label detail=[${records.joinToString { formatRecord(it) }}]"
        measurementLines += "MEASURE $label occlusion settle=$occlusionAtSettle perNotification=[${records.joinToString { it.occlusionState.toString() }}]"
        measurementLines += "MEASURE $label callbacksSinceReopen total=${reopenEdges.size} order=[${reopenEdges.joinToString { "${it.edge}:${it.phase}:main=${it.mainThread}" }}]"
        measurementLines += "MEASURE $label callbacks total=${journal.size} order=[${journal.joinToString { "${it.edge}:${it.phase}:main=${it.mainThread}" }}]"
    }

    private fun formatRecord(record: CloseNotificationRecord): String {
        val lateMillis = (record.timestampNanos - phaseActionAt) / 1_000_000.0
        return "${record.sequence}:${record.name}:main=${record.mainThread}:occ=${record.occlusionState}:" +
            "lateMs=${String.format(java.util.Locale.ROOT, "%.3f", lateMillis)}"
    }

    private fun beginPhase(next: ClosePhase) {
        phase = next
        phaseTag = next.label
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
        settleStartedAt = null
    }

    private fun abort(host: ApplicationHost) {
        phase = ClosePhase.DONE
        phaseTag = ClosePhase.DONE.label
        host.exit()
    }

    private fun currentOcclusionState(): Long =
        runCatching { nsApplication.occlusionState().rawValue }.getOrDefault(-1L)

    /** The process identifier of the currently frontmost application, or -1 when it cannot be read. */
    private fun frontmostApplicationPid(): Int {
        val frontmost = runCatching { NSWorkspace(NSWorkspace.sharedWorkspace()).frontmostApplication() }
            .getOrDefault(MemorySegment.NULL)
        if (frontmost == MemorySegment.NULL) return -1
        return runCatching { NSRunningApplication(frontmost).processIdentifier() }.getOrDefault(-1)
    }

    /** Enumerates every native window with its isVisible flag and window occlusionState raw value. */
    private fun enumerateNativeWindows(): List<WindowState> {
        val result = mutableListOf<WindowState>()
        val windows = NSArray(nsApplication.windows())
        for (index in 0L until windows.count()) {
            val window = NSWindow(windows.objectAtIndex(index))
            val title = autoreleasePool { window.titleAsString() }
            val visible = runCatching { window.isVisible() }.getOrDefault(false)
            val occlusionRaw = runCatching { window.occlusionState().rawValue }.getOrDefault(-1L)
            result += WindowState(title, visible, occlusionRaw)
        }
        return result
    }

    /** Captures a full observational state snapshot; never throws (safe inside native callbacks). */
    private fun captureSnapshot(label: String) {
        val snapshot = runCatching {
            StateSnapshot(
                label = label,
                timestampNanos = System.nanoTime(),
                currentPid = NSRunningApplication(NSRunningApplication.currentApplication()).processIdentifier(),
                frontmostPid = frontmostApplicationPid(),
                isActive = nsApplication.isActive(),
                appOcclusionRaw = nsApplication.occlusionState().rawValue,
                windows = enumerateNativeWindows(),
            )
        }.getOrNull()
        if (snapshot != null) {
            snapshots += snapshot
        } else {
            println("WARN  state snapshot failed at $label")
        }
    }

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
        val journalAtCleanupStart = synchronized(callbackJournal) { callbackJournal.toList() }
        log.verify(
            "no application callback after runBlocking returns",
            journalSizeAtExit >= 0 &&
                journalAtCleanupStart.size == journalSizeAtExit &&
                journalAtCleanupStart == journalSnapshotAtExit,
            "atExit=$journalSizeAtExit now=${journalAtCleanupStart.size}",
        )
        if (launched) {
            restoreVisibilityBestEffort()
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
        val windowCloseFailures = listOfNotNull(gameWindow, debugWindow, reopenedWindow).count { window ->
            runCatching { window.close() }.isFailure
        }
        if (windowCloseFailures > 0) {
            println("WARN  cleanup window close failures=$windowCloseFailures")
        }
        val journalAtCleanupEnd = synchronized(callbackJournal) { callbackJournal.toList() }
        log.verify(
            "no application callback after cleanup completes",
            journalAtCleanupEnd == journalSnapshotAtExit,
            "atExit=${journalSnapshotAtExit.size} now=${journalAtCleanupEnd.size}",
        )
    }

    /**
     * Bounded post-loop drain (same controller-approved cleanup option i as the suspend scenario):
     * spins the run loop so a pending async unhide commits once the event loop has stopped.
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

    /** Prints every accumulated MEASURE line exactly once, after cleanup, for controller review. */
    fun printMeasurements() {
        if (!measurementsPrinted.compareAndSet(false, true)) return
        val lines = synchronized(measurementLines) { measurementLines.toList() }
        val allNotifications = synchronized(notifications) { notifications.toList() }
        val allSnapshots = synchronized(snapshots) { snapshots.toList() }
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
        for (snapshot in allSnapshots) {
            val frontmost = snapshot.frontmostPid == snapshot.currentPid && snapshot.currentPid != -1
            val windows = snapshot.windows.joinToString {
                "'${it.title}':visible=${it.isVisible}:wocc=${it.occlusionRaw}"
            }
            println(
                "MEASURE snapshot label=${snapshot.label} currentPid=${snapshot.currentPid} " +
                    "frontmostPid=${snapshot.frontmostPid} isFrontmost=$frontmost isActive=${snapshot.isActive} " +
                    "appOcc=${snapshot.appOcclusionRaw} windows=[$windows]",
            )
        }
        println("MEASURE summary notificationsTotal=${allNotifications.size} snapshotsTotal=${allSnapshots.size}")
        println("MEASURE summary notificationOrder=[${allNotifications.joinToString { "${it.sequence}:${it.phase}:${it.name}:main=${it.mainThread}:occ=${it.occlusionState}:t=${it.timestampNanos}" }}]")
        System.out.flush()
    }
}

private fun pace(host: ApplicationHost) {
    host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
}
