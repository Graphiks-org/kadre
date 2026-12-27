@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.posix.DarwinProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.GamepadInfo
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * Forked gamepad loop driver: exercises the real AppKit event loop with a fake-native gamepad
 * factory, so host wiring, onStart visibility, drain ordering and teardown ordering are verified on
 * the process main thread without any hardware. Run through [AppKitGamepadLoopProcessTest].
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main(args: Array<String>) {
    require(args.size == 1) { "expected one gamepad loop scenario" }
    when (args.single()) {
        "wiring" -> runWiringScenario()
        "gate-pre13" -> runGatePre13Scenario()
        "wait-wake" -> runWaitWakeScenario()
        "waituntil-wake" -> runWaitUntilWakeScenario()
        else -> error("unknown gamepad loop scenario ${args.single()}")
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun runLoop(loop: AppKitEventLoop, application: Application): Throwable? = try {
    loop.runBlocking(application)
    null
} catch (error: Throwable) {
    error
} finally {
    loop.close()
}

private fun newFactory(opener: FakeGamepadOpener, gate: Boolean): AppKitKffiGamepadFactory =
    AppKitKffiGamepadFactory(
        isMacOs13OrLater = { gate },
        opener = opener,
        resolveNames = { STANDARD_GAMEPAD_NAMES },
    )

private fun runWiringScenario() {
    val journal = mutableListOf<String>()
    val opener = FakeGamepadOpener(
        initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1"))),
        journal = journal,
    )
    val loop = AppKitEventLoop(
        pointerNative = CoreGraphicsPointerNative,
        eventMask = NSEventMask.NSEventMaskAny,
        preStartHook = {},
        gamepadFactory = newFactory(opener, gate = true),
    )
    val application = WiringApplication(journal)
    val failure = runLoop(loop, application)

    verify("the scenario does not throw", failure == null, failure?.toString() ?: "null")
    verify("onStart ran exactly once", application.startCalls == 1, "calls=${application.startCalls}")
    verify("gamepads() is non-null during onStart", application.sourceAtStart != null)
    val infos = application.infosAtStart
    verify(
        "the initial pad is visible during onStart with 17 buttons and 6 axes",
        infos != null && infos.size == 1 && infos[0].buttonCount == 17 && infos[0].axisCount == 6,
        "infos=$infos",
    )
    verify(
        "the first device event is GamepadConnected for the first portable id",
        application.deviceEvents.firstOrNull() == DeviceEvent.GamepadConnected(GamepadId(1)),
        "first=${application.deviceEvents.firstOrNull()}",
    )
    verify(
        "Connected is followed by the complete 17-button and 6-axis snapshot",
        application.deviceEvents.size == SNAPSHOT_EVENT_COUNT,
        "events=${application.deviceEvents.size}",
    )
    verify(
        "no synthetic disconnect is emitted at teardown",
        application.deviceEvents.none { event -> event is DeviceEvent.GamepadDisconnected },
    )
    verify(
        "every device event is delivered on the process main thread",
        application.deviceEventOnMainThread.isNotEmpty() && application.deviceEventOnMainThread.all { it },
    )
    verify("onExit ran exactly once", application.exitCalls == 1, "calls=${application.exitCalls}")

    val observationIndex = journal.indexOf("observation-close")
    val sessionIndex = journal.indexOf("session-close")
    val lostIndex = journal.indexOf("window-lost")
    val exitIndex = journal.indexOf("onExit")
    verify(
        "the gamepad observation closes before the session",
        observationIndex >= 0 && sessionIndex > observationIndex,
        "journal=$journal",
    )
    verify(
        "the gamepad session closes before window teardown",
        sessionIndex >= 0 && lostIndex > sessionIndex,
        "journal=$journal",
    )
    verify(
        "the final window Lost is delivered before onExit",
        lostIndex >= 0 && exitIndex > lostIndex,
        "journal=$journal",
    )

    // No callback may arrive after onExit, even from already-admitted native callbacks.
    val eventsAtExit = application.deviceEvents.size
    val session = opener.sessions.single()
    session.connect(fullStandardFakePad(fakeNativeId("pad-2")))
    session.observations.values.forEach { observation ->
        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true))
    }
    verify(
        "no device callback arrives after onExit",
        application.deviceEvents.size == eventsAtExit && application.exitCalls == 1,
        "events=${application.deviceEvents.size}",
    )
}

private fun runGatePre13Scenario() {
    val journal = mutableListOf<String>()
    val opener = FakeGamepadOpener(journal = journal)
    var createCalls = 0
    val delegate = newFactory(opener, gate = false)
    val factory = AppKitGamepadFactory { onWakeUp ->
        createCalls++
        delegate.create(onWakeUp)
    }
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, gamepadFactory = factory)
    val application = GatePre13Application(journal)
    val failure = runLoop(loop, application)

    verify("the scenario does not throw", failure == null, failure?.toString() ?: "null")
    verify("onStart ran exactly once", application.startCalls == 1, "calls=${application.startCalls}")
    verify(
        "the loop consulted the gamepad factory before onStart",
        createCalls == 1,
        "createCalls=$createCalls",
    )
    verify(
        "the pre-13 gate opened no native session",
        opener.openCalls == 0,
        "openCalls=${opener.openCalls}",
    )
    verify("gamepads() is null during onStart pre-13", application.sourceAtStart == null)
    verify("no device event is delivered", application.deviceEvents.isEmpty())
    verify("onExit ran exactly once", application.exitCalls == 1, "calls=${application.exitCalls}")
}

private fun runWaitWakeScenario() {
    val journal = mutableListOf<String>()
    val opener = FakeGamepadOpener(journal = journal)
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, gamepadFactory = newFactory(opener, gate = true))
    val application = WaitWakeApplication(journal)
    val connector = Thread {
        awaitSession(opener)
        Thread.sleep(CONNECT_DELAY_MILLIS)
        opener.sessions.singleOrNull()?.connect(fullStandardFakePad(fakeNativeId("pad-1")))
    }
    // Watchdog: if the wake never comes, exit so the scenario fails instead of hanging forever.
    val watchdog = Thread {
        Thread.sleep(WATCHDOG_MILLIS)
        application.host?.exit()
        loop.wakeUp()
    }
    watchdog.isDaemon = true
    connector.start()
    watchdog.start()
    val failure = runLoop(loop, application)
    connector.join()

    verify("the scenario does not throw", failure == null, failure?.toString() ?: "null")
    verify(
        "ControlFlow.Wait woke on the native connect and delivered the full snapshot",
        application.deviceEvents.size == SNAPSHOT_EVENT_COUNT,
        "events=${application.deviceEvents.size}",
    )
    verify(
        "the first device event is GamepadConnected",
        application.deviceEvents.firstOrNull() == DeviceEvent.GamepadConnected(GamepadId(1)),
        "first=${application.deviceEvents.firstOrNull()}",
    )
    verify(
        "every device event is delivered on the process main thread",
        application.deviceEventOnMainThread.isNotEmpty() && application.deviceEventOnMainThread.all { it },
    )
    verify("onExit ran exactly once", application.exitCalls == 1, "calls=${application.exitCalls}")
}

private fun runWaitUntilWakeScenario() {
    val journal = mutableListOf<String>()
    val opener = FakeGamepadOpener(journal = journal)
    val loop = AppKitEventLoop(CoreGraphicsPointerNative, gamepadFactory = newFactory(opener, gate = true))
    val application = WaitUntilWakeApplication(journal)
    val connector = Thread {
        awaitSession(opener)
        Thread.sleep(CONNECT_DELAY_MILLIS)
        opener.sessions.singleOrNull()?.connect(fullStandardFakePad(fakeNativeId("pad-1")))
    }
    connector.start()
    val failure = runLoop(loop, application)
    connector.join()

    verify("the scenario does not throw", failure == null, failure?.toString() ?: "null")
    verify(
        "ControlFlow.WaitUntil woke early and delivered the full snapshot",
        application.deviceEvents.size == SNAPSHOT_EVENT_COUNT,
        "events=${application.deviceEvents.size}",
    )
    val firstDelay = application.firstEventDelayNanos
    verify(
        "the first event arrived well before the 8s deadline",
        firstDelay != null && firstDelay < EARLY_WAKE_BOUND_NANOS,
        "delayNanos=$firstDelay",
    )
    verify("onExit ran exactly once", application.exitCalls == 1, "calls=${application.exitCalls}")
}

/** Waits until the loop has opened the fake session, so the connector never races manager creation. */
private fun awaitSession(opener: FakeGamepadOpener) {
    val deadline = System.nanoTime() + SESSION_AWAIT_TIMEOUT_NANOS
    while (opener.sessions.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(10)
    }
}

private const val SNAPSHOT_EVENT_COUNT = 1 + 17 + 6
private const val CONNECT_DELAY_MILLIS = 300L
private const val WATCHDOG_MILLIS = 10_000L
private const val SESSION_AWAIT_TIMEOUT_NANOS = 5_000_000_000L
private const val EARLY_WAKE_BOUND_NANOS = 5_000_000_000L
private const val MAX_TURNS = 500

private class WiringApplication(
    private val journal: MutableList<String>,
) : Application {
    var startCalls = 0
    var exitCalls = 0
    var sourceAtStart: GamepadSource? = null
    var infosAtStart: List<GamepadInfo>? = null
    val deviceEvents = mutableListOf<DeviceEvent>()
    val deviceEventOnMainThread = mutableListOf<Boolean>()
    private var host: ApplicationHost? = null
    private var turns = 0

    override fun onStart(host: ApplicationHost) {
        startCalls++
        this.host = host
        journal += "onStart"
        sourceAtStart = host.gamepads()
        infosAtStart = host.gamepads()?.gamepads()
        host.createWindow(WindowAttributes(size = LogicalSize(160.0, 120.0)))
        // Poll with a turn safety valve: a missing snapshot fails the verifies instead of hanging.
        host.controlFlow = ControlFlow.Poll
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (event is WindowEvent.Surface && event.event == SurfaceEvent.Lost) {
            journal += "window-lost"
        }
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        deviceEvents += event
        deviceEventOnMainThread += DarwinProcess.isMainThread()
        if (deviceEvents.size >= SNAPSHOT_EVENT_COUNT) {
            host?.exit()
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        turns++
        if (turns > MAX_TURNS) host.exit()
    }

    override fun onExit(host: ApplicationHost) {
        exitCalls++
        journal += "onExit"
    }
}

private class GatePre13Application(
    private val journal: MutableList<String>,
) : Application {
    var startCalls = 0
    var exitCalls = 0
    var sourceAtStart: GamepadSource? = null
    val deviceEvents = mutableListOf<DeviceEvent>()

    override fun onStart(host: ApplicationHost) {
        startCalls++
        journal += "onStart"
        sourceAtStart = host.gamepads()
        host.exit()
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        deviceEvents += event
    }

    override fun onExit(host: ApplicationHost) {
        exitCalls++
        journal += "onExit"
    }
}

private class WaitWakeApplication(
    private val journal: MutableList<String>,
) : Application {
    var host: ApplicationHost? = null
    var startCalls = 0
    var exitCalls = 0
    val deviceEvents = mutableListOf<DeviceEvent>()
    val deviceEventOnMainThread = mutableListOf<Boolean>()

    override fun onStart(host: ApplicationHost) {
        startCalls++
        this.host = host
        journal += "onStart"
        host.controlFlow = ControlFlow.Wait
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        deviceEvents += event
        deviceEventOnMainThread += DarwinProcess.isMainThread()
        if (deviceEvents.size >= SNAPSHOT_EVENT_COUNT) {
            host?.exit()
        }
    }

    override fun onExit(host: ApplicationHost) {
        exitCalls++
        journal += "onExit"
    }
}

private class WaitUntilWakeApplication(
    private val journal: MutableList<String>,
) : Application {
    var startCalls = 0
    var exitCalls = 0
    var firstEventDelayNanos: Long? = null
    val deviceEvents = mutableListOf<DeviceEvent>()
    private var host: ApplicationHost? = null
    private var startedAtNanos = 0L
    private var turns = 0

    override fun onStart(host: ApplicationHost) {
        startCalls++
        this.host = host
        journal += "onStart"
        startedAtNanos = System.nanoTime()
        host.controlFlow = ControlFlow.WaitUntil(host.now() + 8.seconds)
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        if (firstEventDelayNanos == null) {
            firstEventDelayNanos = System.nanoTime() - startedAtNanos
        }
        deviceEvents += event
        if (deviceEvents.size >= SNAPSHOT_EVENT_COUNT) {
            host?.exit()
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        turns++
        if (turns > MAX_TURNS) host.exit()
    }

    override fun onExit(host: ApplicationHost) {
        exitCalls++
        journal += "onExit"
    }
}
