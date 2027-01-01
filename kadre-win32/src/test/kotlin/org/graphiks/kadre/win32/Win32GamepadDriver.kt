package org.graphiks.kadre.win32

import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.GamepadInfo
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32XInputEvent

/** Drives the real Win32 loop with detached fake XInput events and no physical gamepad. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() in SCENARIOS) {
        "expected one of $SCENARIOS"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 gamepad scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 gamepad scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "wiring" -> runWiringScenario()
            "exit-on-connect" -> runWiringScenario(exitOnConnect = true)
            "close-on-connect" -> runWiringScenario(closeOnConnect = true)
            "close-startup" -> runCloseStartupScenario()
            "wait-wake" -> runWakeScenario(waitUntil = false)
            "waituntil-wake" -> runWakeScenario(waitUntil = true)
            else -> error("unknown scenario $scenario")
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

private fun runWiringScenario(
    exitOnConnect: Boolean = false,
    closeOnConnect: Boolean = false,
) {
    val journal = Collections.synchronizedList(mutableListOf<String>())
    val opener = FakeWin32GamepadMonitorOpener(
        initialGamepads = listOf(fakeWin32Gamepad(identity = 99L)),
    )
    opener.monitor.onClose = { journal += "gamepad-close" }
    val events = mutableListOf<DeviceEvent>()
    val callbackOnOwner = mutableListOf<Boolean>()
    var infosAtStart: List<GamepadInfo>? = null
    var sourceAtStart = false
    var startCalls = 0
    var exitCalls = 0

    onLoopThread(opener) { loop ->
        val owner = Thread.currentThread()
        loop.runBlocking(
            object : Application {
                private var host: ApplicationHost? = null

                override fun onStart(host: ApplicationHost) {
                    this.host = host
                    startCalls++
                    journal += "onStart"
                    sourceAtStart = host.gamepads() != null
                    infosAtStart = host.gamepads()?.gamepads()
                    val created = host.createWindow(
                        WindowAttributes(
                            size = LogicalSize(160.0, 120.0),
                            visible = false,
                        ),
                    )
                    check(created is RequestResult.Success) { "hidden window creation failed: $created" }
                    host.controlFlow = ControlFlow.Poll
                }

                override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                    check(Thread.currentThread() === owner)
                    if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
                        journal += "window-lost"
                    }
                }

                override fun onDeviceEvent(event: DeviceEvent) {
                    callbackOnOwner += Thread.currentThread() === owner
                    events += event
                    when {
                        closeOnConnect && event is DeviceEvent.GamepadConnected -> loop.close()
                        exitOnConnect && event is DeviceEvent.GamepadConnected -> host?.exit()
                        events.size == SNAPSHOT_EVENT_COUNT -> host?.exit()
                    }
                }

                override fun onExit(host: ApplicationHost) {
                    exitCalls++
                    journal += "onExit"
                }
            },
        )
    }

    check(startCalls == 1) { "onStart calls=$startCalls" }
    check(exitCalls == 1) { "onExit calls=$exitCalls" }
    check(sourceAtStart) { "gamepads() was null during onStart" }
    val infos = checkNotNull(infosAtStart)
    check(infos.size == 1 && infos[0].buttonCount == 16 && infos[0].axisCount == 6) {
        "unexpected initial infos: $infos"
    }
    val expectedEventCount = if (exitOnConnect || closeOnConnect) 1 else SNAPSHOT_EVENT_COUNT
    check(events.size == expectedEventCount) { "unexpected events: $events" }
    check(events.first() == DeviceEvent.GamepadConnected(GamepadId(1))) {
        "missing initial Connected: ${events.firstOrNull()}"
    }
    check(events.none { it is DeviceEvent.GamepadDisconnected }) {
        "teardown emitted a synthetic disconnect: $events"
    }
    check(callbackOnOwner.size == expectedEventCount && callbackOnOwner.all { it }) {
        "device callbacks left the owner thread: $callbackOnOwner"
    }
    val closeIndex = journal.indexOf("gamepad-close")
    val lostIndex = journal.indexOf("window-lost")
    val exitIndex = journal.indexOf("onExit")
    check(closeIndex >= 0 && lostIndex > closeIndex && exitIndex > lostIndex) {
        "unexpected teardown order: $journal"
    }

    val eventsAtExit = events.size
    opener.emit(Win32XInputEvent.Connected(fakeWin32Gamepad(identity = 100L)))
    check(events.size == eventsAtExit) { "a late callback delivered an event after onExit" }
}

private fun runCloseStartupScenario() {
    val opener = FakeWin32GamepadMonitorOpener(emitInitialSnapshot = false)
    var startCalls = 0
    var exitCalls = 0
    var closer: Thread? = null
    val startedAt = System.nanoTime()

    onLoopThread(opener) { loop ->
        closer = Thread {
            Thread.sleep(CONNECT_DELAY_MILLIS)
            loop.close()
        }.apply {
            name = "fake-win32-startup-closer"
            isDaemon = true
            start()
        }
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    startCalls++
                }

                override fun onExit(host: ApplicationHost) {
                    exitCalls++
                }
            },
        )
        closer.join(1_000L)
    }

    val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
    check(startCalls == 0) { "onStart ran after secondary close: $startCalls" }
    check(exitCalls == 0) { "onExit ran although onStart never ran: $exitCalls" }
    check(closer?.isAlive == false) { "the startup closer did not finish" }
    check(opener.monitor.closeCalls.get() == 1) {
        "monitor close calls=${opener.monitor.closeCalls.get()}"
    }
    check(elapsedMillis < EARLY_WAKE_BOUND_MILLIS) {
        "startup close took ${elapsedMillis}ms"
    }
}

private fun runWakeScenario(waitUntil: Boolean) {
    val opener = FakeWin32GamepadMonitorOpener()
    val events = mutableListOf<DeviceEvent>()
    val callbackOnOwner = mutableListOf<Boolean>()
    var exitCalls = 0
    var startedAt = 0L
    var firstDelayMillis: Long? = null
    var connector: Thread? = null

    onLoopThread(opener) { loop ->
        val owner = Thread.currentThread()
        loop.runBlocking(
            object : Application {
                private var host: ApplicationHost? = null

                override fun onStart(host: ApplicationHost) {
                    this.host = host
                    startedAt = System.nanoTime()
                    host.controlFlow = if (waitUntil) {
                        ControlFlow.WaitUntil(host.now() + 8.seconds)
                    } else {
                        ControlFlow.Wait
                    }
                    connector = Thread {
                        Thread.sleep(CONNECT_DELAY_MILLIS)
                        opener.emit(
                            Win32XInputEvent.Connected(
                                fakeWin32Gamepad(
                                    identity = 100L,
                                    state = fakeWin32State(buttons = 0x1000),
                                ),
                            ),
                        )
                    }.apply {
                        name = "fake-win32-gamepad-connector"
                        isDaemon = true
                        start()
                    }
                }

                override fun onDeviceEvent(event: DeviceEvent) {
                    callbackOnOwner += Thread.currentThread() === owner
                    if (firstDelayMillis == null) {
                        firstDelayMillis = (System.nanoTime() - startedAt) / 1_000_000L
                    }
                    events += event
                    if (events.size == SNAPSHOT_EVENT_COUNT) host?.exit()
                }

                override fun onExit(host: ApplicationHost) {
                    exitCalls++
                }
            },
        )
    }
    connector?.join(1_000L)

    check(connector?.isAlive == false) { "the fake connector did not finish" }
    check(exitCalls == 1) { "onExit calls=$exitCalls" }
    check(events.size == SNAPSHOT_EVENT_COUNT) { "unexpected events: $events" }
    check(events.first() == DeviceEvent.GamepadConnected(GamepadId(1))) {
        "missing Connected: ${events.firstOrNull()}"
    }
    check(callbackOnOwner.size == SNAPSHOT_EVENT_COUNT && callbackOnOwner.all { it }) {
        "device callbacks left the owner thread: $callbackOnOwner"
    }
    val delay = checkNotNull(firstDelayMillis)
    check(delay >= 100L) { "the connection arrived before its scheduled delay: ${delay}ms" }
    check(delay < EARLY_WAKE_BOUND_MILLIS) { "the loop did not wake before its deadline: ${delay}ms" }
}

private fun <T> onLoopThread(
    opener: FakeWin32GamepadMonitorOpener,
    block: (EventLoop) -> T,
): T {
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-gamepad-driver").apply { isDaemon = true }
    }
    val loopReference = AtomicReference<EventLoop>()
    val future = executor.submit(
        Callable {
            val loop = Win32EventLoop(
                ownerThread = Thread.currentThread(),
                gamepadMonitorOpener = opener.opener,
            )
            loopReference.set(loop)
            block(loop)
        },
    )
    try {
        return future.get(20L, TimeUnit.SECONDS)
    } finally {
        loopReference.get()?.close()
        future.cancel(true)
        executor.shutdownNow()
    }
}

private val SCENARIOS = setOf(
    "wiring",
    "exit-on-connect",
    "close-on-connect",
    "close-startup",
    "wait-wake",
    "waituntil-wake",
)
private const val SNAPSHOT_EVENT_COUNT: Int = 1 + 16 + 6
private const val CONNECT_DELAY_MILLIS: Long = 150L
private const val EARLY_WAKE_BOUND_MILLIS: Long = 5_000L
