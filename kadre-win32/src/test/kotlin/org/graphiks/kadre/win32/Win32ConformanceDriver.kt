package org.graphiks.kadre.win32

import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/** Drives the public Win32 consumer contract with two owned windows in a fresh process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 conformance scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 conformance scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 conformance scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "poll-redraw" -> runConformance(ConformanceFlow.POLL)
            "wait-redraw" -> runConformance(ConformanceFlow.WAIT)
            "waituntil-redraw" -> runConformance(ConformanceFlow.WAIT_UNTIL)
            else -> throw IllegalArgumentException("unknown Win32 conformance scenario: $scenario")
        }
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  $scenario completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private enum class ConformanceFlow {
    POLL,
    WAIT,
    WAIT_UNTIL,
}

private fun runConformance(flow: ConformanceFlow) {
    val toolkit = Win32Toolkit()
    check(toolkit.platform == PlatformName.WINDOWS)
    check(Capability.entries.filter(toolkit::supports).toSet() == EXPECTED_CAPABILITIES) {
        "unexpected Win32 capabilities: ${Capability.entries.filter(toolkit::supports)}"
    }

    val loop = toolkit.createEventLoop(EventLoopConfig())
    val application = ConformanceApplication(loop, flow)
    try {
        loop.runBlocking(application)
    } finally {
        loop.close()
    }
    application.verifyTerminalState()
    println("PASS  ${flow.name} A/A/B redraw routing, close isolation and closed-window refusals")
}

private class ConformanceApplication(
    private val loop: EventLoop,
    private val flow: ConformanceFlow,
) : Application {
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    private var owner: Thread? = null
    private var hostRef: ApplicationHost? = null
    private var first: Window? = null
    private var second: Window? = null
    private var firstChrome: WindowChrome? = null
    private var firstCursor: CursorControl? = null
    private var firstPointerLock: PointerLock? = null
    private var stage = Stage.CREATED
    private var baseline = 0
    private var verifiedRedraw: Triple<Int, Int, Int>? = null
    private var deadline: Duration = Duration.ZERO
    private var initialDeadline: Duration = Duration.ZERO
    private var laterDeadline: Duration? = null
    private var watchdog: Thread? = null
    private var exitRan = false
    private var completed = false

    override fun onStart(host: ApplicationHost) {
        owner = Thread.currentThread()
        hostRef = host
        host.controlFlow = ControlFlow.Poll

        val nested = runCatching { loop.runBlocking(object : Application {}) }
        val nestedFailure = nested.exceptionOrNull()
        check(nestedFailure is IllegalStateException && "already running" in nestedFailure.message.orEmpty()) {
            "a nested run on the same event loop was not rejected: $nested"
        }

        val exclusive = host.createWindow(
            WindowAttributes(fullscreen = FullscreenMode.Exclusive()),
        )
        check(exclusive is RequestResult.Failure && exclusive.error is RequestError.Invalid) {
            "hidden exclusive creation must be refused as Invalid before native work: $exclusive"
        }
        check(host.windows().isEmpty()) { "rejected exclusive creation left a window behind" }

        val createdFirst = createOwnedWindow(host, "kadre-win32-conformance-first")
        val createdSecond = createOwnedWindow(host, "kadre-win32-conformance-second")
        first = createdFirst
        second = createdSecond
        firstChrome = checkNotNull(createdFirst.chrome)
        firstCursor = checkNotNull(createdFirst.cursor)
        firstPointerLock = checkNotNull(createdFirst.pointerLock)
        check(createdFirst.id != createdSecond.id) { "both windows share one WindowId" }
        check(createdFirst.hwnd() != createdSecond.hwnd()) { "both windows share one HWND" }
        check(host.windows().size == 2) { "the host does not list exactly two windows" }
        check(host.window(createdFirst.id) === createdFirst)
        check(host.window(createdSecond.id) === createdSecond)

        // A hidden runtime probe reaches the wired exclusive path but is refused by the
        // visible-window guard before any display-mode or presentation lease work.
        val hiddenProbe = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-conformance-hidden-probe",
                visible = false,
            ),
        )
        check(hiddenProbe is RequestResult.Success) { "hidden probe creation failed: $hiddenProbe" }
        val hiddenWindow = hiddenProbe.value
        val runtimeExclusive = hiddenWindow.chrome?.setFullscreen(FullscreenMode.Exclusive())
        check(
            runtimeExclusive is RequestResult.Failure &&
                runtimeExclusive.error is RequestError.Invalid,
        ) {
            "hidden runtime exclusive request must be refused as Invalid before native work: " +
                "$runtimeExclusive"
        }
        hiddenWindow.close()
        check(host.windows().size == 2) { "the closed hidden probe window is still listed" }

        deadline = host.now() + INITIAL_TIMEOUT
        initialDeadline = deadline
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        check(Thread.currentThread() === owner) { "window callback left the owner thread" }
        check(!exitRan) { "window callback arrived after onExit: $window $event" }
        events += window to event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        check(Thread.currentThread() === owner) { "loop callback left the owner thread" }
        check(!exitRan) { "loop callback arrived after onExit" }
        val now = host.now()
        if (stage != Stage.INITIAL_SETTLE && stage != Stage.REDRAW_SETTLE) {
            check(now <= deadline) {
                "${flow.name} watchdog expired at stage $stage: ${events.since(baseline)}"
            }
        }

        when (stage) {
            Stage.CREATED -> {
                val firstId = first?.id
                val secondId = second?.id
                if (firstId != null && secondId != null &&
                    events.count { it.first == firstId && it.second.isCreated() } == 1 &&
                    events.count { it.first == secondId && it.second.isCreated() } == 1
                ) {
                    stage = Stage.INITIAL_SETTLE
                    baseline = events.size
                    deadline = now + INITIAL_SETTLE
                }
            }

            Stage.INITIAL_SETTLE -> {
                check(now <= initialDeadline) {
                    "${flow.name} initial quiescence watchdog expired: ${events.since(baseline)}"
                }
                if (events.size != baseline) {
                    baseline = events.size
                    deadline = now + INITIAL_SETTLE
                    return
                }
                if (now < deadline) return
                baseline = events.size
                when (flow) {
                    ConformanceFlow.POLL -> host.controlFlow = ControlFlow.Poll
                    ConformanceFlow.WAIT -> host.controlFlow = ControlFlow.Wait
                    ConformanceFlow.WAIT_UNTIL -> {
                        val later = now + LATER_DEADLINE
                        laterDeadline = later
                        host.controlFlow = ControlFlow.WaitUntil(later)
                    }
                }
                deadline = now + REQUEST_TIMEOUT
                watchdog = Thread {
                    try {
                        Thread.sleep(REQUEST_TIMEOUT.inWholeMilliseconds)
                        loop.wakeUp()
                    } catch (_: InterruptedException) {
                        // The scenario finished before the fallback wake was needed.
                    }
                }.apply {
                    name = "win32-conformance-${flow.name}-watchdog"
                    isDaemon = true
                    start()
                }

                val createdFirst = checkNotNull(first)
                val createdSecond = checkNotNull(second)
                createdFirst.requestRedraw()
                createdFirst.requestRedraw()
                createdSecond.requestRedraw()
                stage = Stage.REDRAW
            }

            Stage.REDRAW -> {
                val counts = redrawCounts()
                check(counts.first <= 1 && counts.second <= 1 && counts.third <= 2) {
                    "A/A/B requests were not coalesced: $counts ${events.since(baseline)}"
                }
                if (counts.first == 1 && counts.second == 1 && counts.third == 2) {
                    laterDeadline?.let { later ->
                        check(now < later) {
                            "WaitUntil redraw arrived at $now, not before $later"
                        }
                    }
                    stage = Stage.REDRAW_SETTLE
                    host.controlFlow = ControlFlow.Poll
                    deadline = now + REDRAW_SETTLE
                }
            }

            Stage.REDRAW_SETTLE -> {
                val counts = redrawCounts()
                check(counts.first == 1 && counts.second == 1 && counts.third == 2) {
                    "a settled turn duplicated or cross-routed redraw: $counts ${events.since(baseline)}"
                }
                if (now >= deadline) {
                    verifiedRedraw = counts
                    cancelWatchdog()
                    stage = Stage.CLOSE_FIRST
                    deadline = now + CLOSE_TIMEOUT
                    checkNotNull(first).close()
                    checkNotNull(first).close()
                }
            }

            Stage.CLOSE_FIRST -> {
                val firstId = checkNotNull(first).id
                val secondId = checkNotNull(second).id
                if (events.any { it.first == firstId && it.second.isLost() }) {
                    check(checkNotNull(second).surface.current != null) {
                        "closing the first window invalidated the second surface"
                    }
                    check(events.none { it.first == secondId && it.second.isLost() }) {
                        "closing the first window emitted the second loss"
                    }
                    stage = Stage.CLOSE_SECOND
                    deadline = now + CLOSE_TIMEOUT
                    checkNotNull(second).close()
                    checkNotNull(second).close()
                }
            }

            Stage.CLOSE_SECOND -> {
                val secondId = checkNotNull(second).id
                if (events.any { it.first == secondId && it.second.isLost() }) {
                    check(verifiedRedraw == Triple(1, 1, 2)) {
                        "the redraw batch was not verified before close"
                    }
                    completed = true
                    stage = Stage.DONE
                    cancelWatchdog()
                    host.exit()
                }
            }

            Stage.DONE -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        check(Thread.currentThread() === owner) { "onExit left the owner thread" }
        exitRan = true
    }

    fun verifyTerminalState() {
        cancelWatchdog()
        check(completed && stage == Stage.DONE) { "scenario did not complete: $stage" }
        check(exitRan) { "onExit did not run" }
        check(hostRef?.windows()?.isEmpty() == true) { "the host still lists closed windows" }
        check(first?.surface?.current == null && second?.surface?.current == null) {
            "a closed window still exposes its surface"
        }
        check(verifiedRedraw == Triple(1, 1, 2)) {
            "the redraw batch was not verified before terminal delivery"
        }

        val closedRequests = listOf(
            firstChrome?.setPosition(LogicalPosition(10.0, 10.0)),
            firstChrome?.setFullscreen(null),
            firstCursor?.setVisible(true),
            firstPointerLock?.setLocked(true),
        )
        check(closedRequests.all { result ->
            result is RequestResult.Failure && result.error is RequestError.Invalid
        }) {
            "closed-window requests must report Invalid: $closedRequests"
        }
    }

    private fun redrawCounts(): Triple<Int, Int, Int> {
        val firstId = checkNotNull(first).id
        val secondId = checkNotNull(second).id
        val recent = events.since(baseline)
        val firstCount = recent.count { it.first == firstId && it.second == WindowEvent.RedrawRequested }
        val secondCount = recent.count { it.first == secondId && it.second == WindowEvent.RedrawRequested }
        val total = recent.count { it.second == WindowEvent.RedrawRequested }
        return Triple(firstCount, secondCount, total)
    }

    private fun cancelWatchdog() {
        watchdog?.interrupt()
        watchdog?.join(CLEANUP_JOIN_MILLIS)
        watchdog = null
    }

    private enum class Stage {
        CREATED,
        INITIAL_SETTLE,
        REDRAW,
        REDRAW_SETTLE,
        CLOSE_FIRST,
        CLOSE_SECOND,
        DONE,
    }
}

private fun createOwnedWindow(host: ApplicationHost, title: String): Window {
    val result = host.createWindow(
        WindowAttributes(
            title = title,
            size = LogicalSize(160.0, 120.0),
            visible = true,
        ),
    )
    return when (result) {
        is RequestResult.Success -> result.value
        is RequestResult.Failure -> error("visible window creation failed for $title: ${result.error}")
    }
}

private fun Window.hwnd(): Long = (surface.current as NativeSurface.Win32).hwnd.raw

private fun WindowEvent.isCreated(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Created

private fun WindowEvent.isLost(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Lost

private fun List<Pair<WindowId, WindowEvent>>.since(start: Int): List<Pair<WindowId, WindowEvent>> =
    if (start <= size) subList(start, size) else this

private val EXPECTED_CAPABILITIES = setOf(
    Capability.WINDOW_CHROME,
    Capability.WINDOW_POSITION,
    Capability.DECORATIONS,
    Capability.DISPLAY_TOPOLOGY,
    Capability.DISPLAY_HOTPLUG,
    Capability.KEYBOARD,
    Capability.POINTER,
    Capability.CURSOR_ICON,
    Capability.CURSOR_POSITION,
    Capability.POINTER_LOCK,
    Capability.GAMEPAD,
    Capability.EXCLUSIVE_FULLSCREEN,
)

private val INITIAL_TIMEOUT = 10.seconds
private val INITIAL_SETTLE = 200.milliseconds
private val REQUEST_TIMEOUT = 3.seconds
private val LATER_DEADLINE = 10.seconds
private val REDRAW_SETTLE = 150.milliseconds
private val CLOSE_TIMEOUT = 3.seconds
private const val CLEANUP_JOIN_MILLIS = 1_000L
