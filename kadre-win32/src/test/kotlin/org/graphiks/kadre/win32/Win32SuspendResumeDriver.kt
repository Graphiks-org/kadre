package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.IsWindowVisible
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.generated.SetWindowPos
import org.graphiks.kffi.win32.managed.Win32WindowCloaking

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Runs one owned-HWND suspend/resume scenario with simulated cloaking in a fresh process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 suspend/resume scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 suspend/resume scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 suspend/resume scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "initial-hidden" -> verifyInitialHidden()
            "startup-visible" -> verifyStartupVisible()
            "multiple-windows" -> verifyMultipleWindows()
            "final-drain" -> verifyFinalDrain()
            "external-visibility" -> verifyExternalVisibility()
            "close-between-edges" -> verifyCloseBetweenEdges()
            "failure-with-pending-edge" -> verifyFailureWithPendingEdge()
            "normal-dispatch-failure" -> verifyNormalDispatchFailure()
            "normal-shared-failure" -> verifyNormalDispatchFailure(sharedInstance = true)
            "terminal-batch-failures" -> verifyTerminalBatchFailures()
            "shared-final-failure" -> verifySharedFinalFailure()
            "native-readback" -> verifyNativeReadback()
            else -> throw IllegalArgumentException("unknown Win32 suspend/resume scenario: $scenario")
        }
        null
    } catch (error: Throwable) {
        error
    }
    verify("$scenario completed", failure == null, failure?.toString() ?: "null")
    failure?.printStackTrace()
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun verifyInitialHidden() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0

    runSuspendLoop(fixture, object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Poll
            callbacks += "start"
            window = createOwnedWindow(host, "kadre-win32-suspend-initial", visible = false)
        }

        override fun onSuspended(host: ApplicationHost) {
            callbacks += "suspended"
        }

        override fun onResumed(host: ApplicationHost) {
            callbacks += "resumed"
        }

        override fun onAboutToWait(host: ApplicationHost) {
            check(++turns < 1_000) { "initial-hidden watchdog: $callbacks" }
            when (stage) {
                0 -> awaitCallbacks(callbacks, listOf("start", "suspended")) {
                    stage = 1
                    window.chrome.visible = true
                }
                1 -> awaitCallbacks(callbacks, listOf("start", "suspended", "resumed")) {
                    stage = 2
                    host.exit()
                }
            }
        }

        override fun onExit(host: ApplicationHost) {
            callbacks += "exit"
        }
    })

    check(stage == 2) { "initial-hidden did not finish: $callbacks" }
    check(callbacks == listOf("start", "suspended", "resumed", "exit")) {
        "unexpected initial-hidden callbacks: $callbacks"
    }
    println("PASS  initial hidden baseline suspends once and showing resumes")
}

private fun verifyStartupVisible() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    var stage = 0
    var turns = 0

    runSuspendLoop(fixture, object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Poll
            callbacks += "start"
            val window = createOwnedWindow(host, "kadre-win32-suspend-startup", visible = false)
            window.chrome.visible = true
        }

        override fun onSuspended(host: ApplicationHost) {
            callbacks += "suspended"
        }

        override fun onResumed(host: ApplicationHost) {
            callbacks += "resumed"
        }

        override fun onAboutToWait(host: ApplicationHost) {
            check(++turns < 1_000) { "startup-visible watchdog: $callbacks" }
            if (stage == 0) {
                awaitCallbacks(callbacks, listOf("start")) {
                    stage = 1
                    host.exit()
                }
            }
        }

        override fun onExit(host: ApplicationHost) {
            callbacks += "exit"
        }
    })

    check(stage == 1) { "startup-visible did not finish: $callbacks" }
    check(callbacks == listOf("start", "exit")) {
        "startup fabricated a suspend/resume pair: $callbacks"
    }
    println("PASS  post-onStart baseline does not fabricate a startup suspend/resume pair")
}

private fun verifyMultipleWindows() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    lateinit var first: Win32Window
    lateinit var second: Win32Window
    var stage = 0
    var turns = 0
    val start = listOf("start")
    val suspended = start + "suspended"
    val resumed = suspended + "resumed"
    val cloaked = resumed + "suspended"
    val uncloaked = cloaked + "resumed"

    runSuspendLoop(fixture, object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Poll
            callbacks += "start"
            first = createOwnedWindow(host, "kadre-win32-suspend-first", visible = true)
            second = createOwnedWindow(host, "kadre-win32-suspend-second", visible = true)
        }

        override fun onSuspended(host: ApplicationHost) {
            callbacks += "suspended"
        }

        override fun onResumed(host: ApplicationHost) {
            callbacks += "resumed"
        }

        override fun onAboutToWait(host: ApplicationHost) {
            check(++turns < 2_000) { "multiple-windows watchdog: $callbacks" }
            when (stage) {
                0 -> awaitCallbacks(callbacks, start) {
                    stage = 1
                    first.chrome.visible = false
                }
                1 -> awaitCallbacks(callbacks, start) {
                    stage = 2
                    second.chrome.visible = false
                }
                2 -> awaitCallbacks(callbacks, suspended) {
                    stage = 3
                    first.chrome.visible = true
                }
                3 -> awaitCallbacks(callbacks, resumed) {
                    stage = 4
                    fixture.setSimulatedCloak(first, cloaked = true)
                }
                4 -> awaitCallbacks(callbacks, cloaked) {
                    stage = 5
                    fixture.setSimulatedCloak(first, cloaked = false)
                }
                5 -> awaitCallbacks(callbacks, uncloaked) {
                    stage = 6
                    postMessage(first, WM_POWERBROADCAST, PBT_APMSUSPEND)
                }
                6 -> awaitCallbacks(callbacks, uncloaked) {
                    stage = 7
                    postMessage(first, WM_KILLFOCUS, 0L)
                    postMessage(first, WM_SETFOCUS, 0L)
                }
                7 -> awaitCallbacks(callbacks, uncloaked) {
                    stage = 8
                    host.exit()
                }
            }
        }

        override fun onExit(host: ApplicationHost) {
            callbacks += "exit"
        }
    })

    check(stage == 8) { "multiple-windows did not finish: $callbacks" }
    check(callbacks == uncloaked + "exit") {
        "unexpected aggregate/power/focus callbacks: $callbacks"
    }
    println("PASS  multiple HWND visibility and simulated cloaking aggregate without power/focus edges")
}

private fun verifyFinalDrain() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0

    runSuspendLoop(fixture, object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Poll
            callbacks += "start"
            window = createOwnedWindow(host, "kadre-win32-suspend-final", visible = true)
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                callbacks += "lost"
            }
        }

        override fun onSuspended(host: ApplicationHost) {
            callbacks += "suspended"
        }

        override fun onResumed(host: ApplicationHost) {
            callbacks += "resumed"
        }

        override fun onAboutToWait(host: ApplicationHost) {
            check(++turns < 1_000) { "final-drain watchdog: $callbacks" }
            if (stage == 0) {
                awaitCallbacks(callbacks, listOf("start")) {
                    stage = 1
                    window.chrome.visible = false
                    host.exit()
                }
            }
        }

        override fun onExit(host: ApplicationHost) {
            callbacks += "exit"
        }
    })

    check(stage == 1) { "final-drain did not finish: $callbacks" }
    check(callbacks == listOf("start", "lost", "suspended", "exit")) {
        "unexpected final callback order: $callbacks"
    }
    println("PASS  actual pending suspend drains after final Lost and before onExit")
}

private fun verifyExternalVisibility() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0

    runSuspendLoop(fixture, object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Poll
            callbacks += "start"
            window = createOwnedWindow(host, "kadre-win32-suspend-external", visible = true)
        }

        override fun onSuspended(host: ApplicationHost) {
            callbacks += "suspended"
        }

        override fun onResumed(host: ApplicationHost) {
            callbacks += "resumed"
        }

        override fun onAboutToWait(host: ApplicationHost) {
            check(++turns < 1_000) { "external-visibility watchdog: $callbacks" }
            when (stage) {
                0 -> awaitCallbacks(callbacks, listOf("start")) {
                    stage = 1
                    setExternalVisibility(window, visible = false)
                }
                1 -> awaitCallbacks(callbacks, listOf("start", "suspended")) {
                    stage = 2
                    setExternalVisibility(window, visible = true)
                }
                2 -> awaitCallbacks(callbacks, listOf("start", "suspended", "resumed")) {
                    stage = 3
                    host.exit()
                }
            }
        }

        override fun onExit(host: ApplicationHost) {
            callbacks += "exit"
        }
    })

    check(stage == 3) { "external-visibility did not finish: $callbacks" }
    check(callbacks == listOf("start", "suspended", "resumed", "exit")) {
        "external SetWindowPos visibility was missed: $callbacks"
    }
    println("PASS  external SetWindowPos show/hide refreshes after the native state change")
}

private fun verifyCloseBetweenEdges() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    val suspendedEntered = CountDownLatch(1)
    val closeReturned = CountDownLatch(1)
    lateinit var loop: Win32EventLoop
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0
    val closer = Thread {
        try {
            check(suspendedEntered.await(5L, TimeUnit.SECONDS)) {
                "the suspend callback was not entered"
            }
            loop.close()
        } finally {
            closeReturned.countDown()
        }
    }.apply {
        name = "kadre-win32-suspend-secondary-close"
        isDaemon = true
        start()
    }

    try {
        runSuspendLoop(fixture, object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
                callbacks += "start"
                window = createOwnedWindow(host, "kadre-win32-suspend-close-race", visible = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                    callbacks += "lost"
                }
            }

            override fun onSuspended(host: ApplicationHost) {
                callbacks += "suspended"
                suspendedEntered.countDown()
                check(closeReturned.await(5L, TimeUnit.SECONDS)) {
                    "secondary close did not return during onSuspended"
                }
                callbacks += "suspended-returned"
            }

            override fun onResumed(host: ApplicationHost) {
                callbacks += "resumed"
            }

            override fun onAboutToWait(host: ApplicationHost) {
                check(++turns < 1_000) { "close-between-edges watchdog: $callbacks" }
                if (stage == 0) {
                    awaitCallbacks(callbacks, listOf("start")) {
                        stage = 1
                        window.chrome.visible = false
                        window.chrome.visible = true
                    }
                }
            }

            override fun onExit(host: ApplicationHost) {
                callbacks += "exit"
            }
        }, onCreated = { loop = it })
    } finally {
        closeReturned.countDown()
        closer.join(TimeUnit.SECONDS.toMillis(5L))
    }

    check(!closer.isAlive) { "the secondary close thread did not finish" }
    check(stage == 1) { "close-between-edges did not finish: $callbacks" }
    check(
        callbacks == listOf(
            "start",
            "suspended",
            "suspended-returned",
            "lost",
            "resumed",
            "exit",
        ),
    ) { "close did not cancel the normal drain before the final ordered drain: $callbacks" }
    println("PASS  secondary close cancels between edges and preserves terminal ordering")
}

private fun verifyFailureWithPendingEdge() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    val expected = IllegalStateException("expected sampling failure")
    val finalLoss = IllegalArgumentException("distinct final loss failure")
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0
    var thrown: Throwable? = null

    try {
        runSuspendLoop(fixture, object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
                callbacks += "start"
                window = createOwnedWindow(host, "kadre-win32-suspend-failure", visible = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                    callbacks += "lost"
                    throw finalLoss
                }
            }

            override fun onSuspended(host: ApplicationHost) {
                callbacks += "suspended"
            }

            override fun onResumed(host: ApplicationHost) {
                callbacks += "resumed"
            }

            override fun onAboutToWait(host: ApplicationHost) {
                check(++turns < 1_000) { "failure-with-pending-edge watchdog: $callbacks" }
                if (stage == 0) {
                    awaitCallbacks(callbacks, listOf("start")) {
                        stage = 1
                        window.chrome.visible = false
                        fixture.failure = expected
                        window.setNativeVisible(false)
                        host.exit()
                    }
                }
            }

            override fun onExit(host: ApplicationHost) {
                callbacks += "exit"
            }
        })
    } catch (error: Throwable) {
        thrown = error
    } finally {
        fixture.failure = null
    }

    check(thrown === expected) { "sampling failure was not preserved: $thrown" }
    check(expected.suppressed.toList() == listOf(finalLoss)) {
        "final loss did not remain suppressed behind sampling failure: ${expected.suppressed}"
    }
    check(stage == 1) { "failure-with-pending-edge did not finish: $callbacks" }
    check(callbacks == listOf("start", "lost", "suspended", "exit")) {
        "recorded failure discarded the actual pending edge: $callbacks"
    }
    println("PASS  recorded failure is captured without discarding the pending terminal edge")
}

private fun verifyNormalDispatchFailure(sharedInstance: Boolean = false) {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    val expected = IllegalStateException("recorded sampling failure")
    val callbackFailure = if (sharedInstance) {
        expected
    } else {
        IllegalArgumentException("normal final loss callback failure")
    }
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0
    var thrown: Throwable? = null

    try {
        runSuspendLoop(fixture, object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
                callbacks += "start"
                window = createOwnedWindow(host, "kadre-win32-suspend-normal-failure", visible = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                    callbacks += "lost"
                    throw callbackFailure
                }
            }

            override fun onSuspended(host: ApplicationHost) {
                callbacks += "suspended"
            }

            override fun onResumed(host: ApplicationHost) {
                callbacks += "resumed"
            }

            override fun onAboutToWait(host: ApplicationHost) {
                check(++turns < 1_000) { "normal-dispatch-failure watchdog: $callbacks" }
                if (stage == 0) {
                    awaitCallbacks(callbacks, listOf("start")) {
                        stage = 1
                        window.chrome.visible = false
                        fixture.failure = expected
                        window.setNativeVisible(false)
                        window.close()
                    }
                }
            }

            override fun onExit(host: ApplicationHost) {
                callbacks += "exit"
            }
        })
    } catch (error: Throwable) {
        thrown = error
    } finally {
        fixture.failure = null
    }

    check(thrown === expected) { "normal dispatch reversed the recorded primary: $thrown" }
    if (sharedInstance) {
        check(expected.suppressed.isEmpty()) {
            "shared normal failure was self-suppressed: ${expected.suppressed}"
        }
    } else {
        check(expected.suppressed.toList() == listOf(callbackFailure)) {
            "normal callback failure was not suppressed behind recorded failure: ${expected.suppressed}"
        }
    }
    check(stage == 1) { "normal-dispatch-failure did not finish: $callbacks" }
    check(callbacks == listOf("start", "lost", "suspended", "exit")) {
        "normal dispatch failure changed terminal delivery: $callbacks"
    }
    println("PASS  normal dispatch keeps recorded failure primary and delivers the pending edge")
}

private fun verifyTerminalBatchFailures() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    val lossFailure = IllegalStateException("first final loss failure")
    val suspendFailure = IllegalArgumentException("suspend callback failure")
    lateinit var first: Win32Window
    lateinit var second: Win32Window
    var stage = 0
    var turns = 0
    var thrown: Throwable? = null

    try {
        runSuspendLoop(fixture, object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
                callbacks += "start"
                first = createOwnedWindow(host, "kadre-win32-suspend-batch-first", visible = true)
                second = createOwnedWindow(host, "kadre-win32-suspend-batch-second", visible = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                    when (window) {
                        first.id -> {
                            callbacks += "lost:first"
                            throw lossFailure
                        }
                        second.id -> callbacks += "lost:second"
                        else -> callbacks += "lost:unknown"
                    }
                }
            }

            override fun onSuspended(host: ApplicationHost) {
                callbacks += "suspended"
                throw suspendFailure
            }

            override fun onResumed(host: ApplicationHost) {
                callbacks += "resumed"
            }

            override fun onAboutToWait(host: ApplicationHost) {
                check(++turns < 1_000) { "terminal-batch-failures watchdog: $callbacks" }
                if (stage == 0) {
                    awaitCallbacks(callbacks, listOf("start")) {
                        stage = 1
                        first.chrome.visible = false
                        second.chrome.visible = false
                        first.chrome.visible = true
                        host.exit()
                    }
                }
            }

            override fun onExit(host: ApplicationHost) {
                callbacks += "exit"
            }
        })
    } catch (error: Throwable) {
        thrown = error
    }

    check(thrown === lossFailure) { "first final loss did not remain primary: $thrown" }
    check(lossFailure.suppressed.toList() == listOf(suspendFailure)) {
        "suspend failure was not suppressed behind the first loss: ${lossFailure.suppressed}"
    }
    check(stage == 1) { "terminal-batch-failures did not finish: $callbacks" }
    check(
        callbacks == listOf(
            "start",
            "lost:first",
            "lost:second",
            "suspended",
            "resumed",
            "exit",
        ),
    ) { "terminal batch aborted or reordered callbacks: $callbacks" }
    println("PASS  terminal batch continues every loss and edge after distinct callback failures")
}

private fun verifySharedFinalFailure() {
    val fixture = SuspendFixture()
    val callbacks = mutableListOf<String>()
    val shared = IllegalStateException("shared final callback failure")
    lateinit var window: Win32Window
    var stage = 0
    var turns = 0
    var thrown: Throwable? = null

    try {
        runSuspendLoop(fixture, object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
                callbacks += "start"
                window = createOwnedWindow(host, "kadre-win32-suspend-shared", visible = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                    callbacks += "lost"
                    throw shared
                }
            }

            override fun onSuspended(host: ApplicationHost) {
                callbacks += "suspended"
                throw shared
            }

            override fun onResumed(host: ApplicationHost) {
                callbacks += "resumed"
            }

            override fun onAboutToWait(host: ApplicationHost) {
                check(++turns < 1_000) { "shared-final-failure watchdog: $callbacks" }
                if (stage == 0) {
                    awaitCallbacks(callbacks, listOf("start")) {
                        stage = 1
                        window.chrome.visible = false
                        host.exit()
                    }
                }
            }

            override fun onExit(host: ApplicationHost) {
                callbacks += "exit"
            }
        })
    } catch (error: Throwable) {
        thrown = error
    }

    check(thrown === shared) { "shared failure was replaced or self-suppressed: $thrown" }
    check(shared.suppressed.isEmpty()) { "shared failure acquired suppressed failures: ${shared.suppressed}" }
    check(stage == 1) { "shared-final-failure did not finish: $callbacks" }
    check(callbacks == listOf("start", "lost", "suspended", "exit")) {
        "shared final failure changed callback cleanup: $callbacks"
    }
    println("PASS  shared final failure remains primary without self-suppression")
}

private fun verifyNativeReadback() {
    val host = Win32Host(
        displayTracker = Win32DisplayTracker(read = { emptyList() }),
        onWakeUp = {},
    )
    var window: Win32Window? = null
    try {
        val created = createOwnedWindow(host, "kadre-win32-suspend-readback", visible = true)
        window = created
        val shown = readWin32SuspendWindowSample(created.hwnd)
        check(shown.visible) { "the owned readback HWND is not visible" }
        check(shown.visible == (IsWindowVisible(MemorySegment.ofAddress(created.hwnd)) != 0))
        check(shown.cloaked == Win32WindowCloaking.read(created.hwnd).isCloaked)

        created.chrome.visible = false
        val hidden = readWin32SuspendWindowSample(created.hwnd)
        check(!hidden.visible) { "the owned readback HWND remained visible" }
        check(hidden.cloaked == Win32WindowCloaking.read(created.hwnd).isCloaked)
    } finally {
        try {
            window?.let { it.chrome.visible = false }
        } finally {
            host.finish(null)
        }
    }
    println("PASS  native sample reads visibility and cloaking without changing either")
}

private class SuspendFixture {
    private val simulatedCloaks = mutableMapOf<Long, Boolean>()

    var failure: Throwable? = null

    val sampler: (Long) -> Win32SuspendWindowSample = { hwnd ->
        val recorded = failure
        if (recorded != null) throw recorded
        Win32SuspendWindowSample(
            visible = IsWindowVisible(MemorySegment.ofAddress(hwnd)) != 0,
            cloaked = simulatedCloaks[hwnd] == true,
        )
    }

    fun setSimulatedCloak(window: Win32Window, cloaked: Boolean) {
        simulatedCloaks[window.hwnd] = cloaked
        postMessage(window, WM_CLOAKED_STATE_CHANGED, if (cloaked) 1L else 0L)
    }
}

private fun runSuspendLoop(
    fixture: SuspendFixture,
    application: Application,
    onCreated: (Win32EventLoop) -> Unit = {},
) {
    val loop = Win32EventLoop(
        ownerThread = Thread.currentThread(),
        gamepadMonitorOpener = FakeWin32GamepadMonitorOpener().opener,
        displayTrackerFactory = { Win32DisplayTracker(read = { emptyList() }) },
        suspendWindowSampler = fixture.sampler,
    )
    onCreated(loop)
    try {
        loop.runBlocking(application)
    } finally {
        loop.close()
    }
}

private fun createOwnedWindow(
    host: ApplicationHost,
    title: String,
    visible: Boolean,
): Win32Window {
    val created = host.createWindow(
        WindowAttributes(
            title = title,
            size = LogicalSize(160.0, 120.0),
            visible = visible,
        ),
    )
    check(created is RequestResult.Success) { "window creation failed: $created" }
    return created.value as Win32Window
}

private fun awaitCallbacks(
    callbacks: List<String>,
    expected: List<String>,
    action: () -> Unit,
) {
    check(callbacks.size <= expected.size && expected.take(callbacks.size) == callbacks) {
        "unexpected callbacks: $callbacks; expected prefix: $expected"
    }
    if (callbacks == expected) action()
}

private fun setExternalVisibility(window: Win32Window, visible: Boolean) {
    val flags = SWP_NOSIZE or SWP_NOMOVE or SWP_NOZORDER or SWP_NOACTIVATE or
        (if (visible) SWP_SHOWWINDOW else SWP_HIDEWINDOW)
    val result = SetWindowPos(
        MemorySegment.ofAddress(window.hwnd),
        MemorySegment.NULL,
        0,
        0,
        0,
        0,
        flags,
    )
    check(result != 0) { "SetWindowPos(visibility=$visible) failed: ${GetLastError()}" }
}

private fun postMessage(window: Win32Window, message: Int, wParam: Long) {
    val posted = PostMessageW(MemorySegment.ofAddress(window.hwnd), message, wParam, 0L)
    check(posted != 0) { "PostMessageW(0x${message.toString(16)}) failed: ${GetLastError()}" }
}

private const val SWP_NOSIZE: Int = 0x0001
private const val SWP_NOMOVE: Int = 0x0002
private const val SWP_NOZORDER: Int = 0x0004
private const val SWP_NOACTIVATE: Int = 0x0010
private const val SWP_SHOWWINDOW: Int = 0x0040
private const val SWP_HIDEWINDOW: Int = 0x0080
private const val WM_SETFOCUS: Int = 0x0007
private const val WM_KILLFOCUS: Int = 0x0008
private const val WM_POWERBROADCAST: Int = 0x0218
private const val PBT_APMSUSPEND: Long = 0x0004L
private const val WM_CLOAKED_STATE_CHANGED: Int = 0x03F9
