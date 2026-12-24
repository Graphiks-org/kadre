package org.graphiks.kadre.wayland

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.wayland.managed.WaylandShmBuffer

/** Native scenarios for event-loop liveness and topology, run one process per scenario. */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

public fun main(args: Array<String>): Unit {
    val scenario = args.getOrElse(0) { "topology" }
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            when (scenario) {
                "topology" -> runTopologyScenario(toolkit, args.getOrNull(1)?.toIntOrNull() ?: 2)
                "wake" -> runWakeScenario(toolkit)
                "redraw" -> runRequestScenario(toolkit, PendingRequest.REDRAW)
                "close" -> runRequestScenario(toolkit, PendingRequest.CLOSE)
                "disconnect" -> runDisconnectScenario(toolkit)
                "appid" -> runAppIdScenario(toolkit, args.getOrNull(1) ?: "org.graphiks.kadre.liveness")
                else -> {
                    System.err.println("unknown scenario: $scenario")
                    exitProcess(2)
                }
            }
            println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
            exitProcess(if (failures == 0) 0 else 1)
        }
    }
}

private fun runWakeScenario(toolkit: WaylandToolkit) {
    lateinit var applicationHost: ApplicationHost
    var aboutToWaitCalls = 0
    val finished = AtomicBoolean(false)
    val fallbackExit = AtomicBoolean(false)
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            applicationHost = host
            host.controlFlow = ControlFlow.Wait
        }

        override fun onAboutToWait(host: ApplicationHost) {
            aboutToWaitCalls++
            host.exit()
        }
    }
    val loop = toolkit.createEventLoop()
    val watchdog = Thread {
        try {
            Thread.sleep(150)
            if (!finished.get()) loop.wakeUp()
            Thread.sleep(1_500)
            if (!finished.get()) {
                fallbackExit.set(true)
                applicationHost.exit()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    watchdog.isDaemon = true
    watchdog.start()
    try {
        loop.runBlocking(application)
    } finally {
        finished.set(true)
        watchdog.interrupt()
        watchdog.join(2_000)
        loop.close()
    }
    verify(
        "wakeUp releases Wait and dispatches onAboutToWait",
        aboutToWaitCalls == 1 && !fallbackExit.get(),
        "callbacks=$aboutToWaitCalls fallbackExit=${fallbackExit.get()}",
    )
}

private fun queryAppIds(): List<String> {
    val process = ProcessBuilder("swaymsg", "-t", "get_tree")
        .redirectErrorStream(true)
        .start()
    val tree = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { "swaymsg failed: $tree" }
    return Regex("\"app_id\": \"([^\"]*)\"")
        .findAll(tree)
        .map { it.groupValues[1] }
        .toList()
}

private fun runAppIdScenario(toolkit: WaylandToolkit, expectedAppId: String) {
    lateinit var applicationHost: ApplicationHost
    var createdWindow: Window? = null
    var buffer: WaylandShmBuffer? = null
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            applicationHost = host
            host.controlFlow = ControlFlow.Wait
            when (val result = host.createWindow(WindowAttributes(appId = expectedAppId, decorations = false))) {
                is RequestResult.Failure -> {
                    verify("window creation for appid", false, result.error.message)
                    host.exit()
                }

                is RequestResult.Success -> createdWindow = result.value
            }
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            if (event !is WindowEvent.Surface || event.event !is SurfaceEvent.Created) return
            val created = event.event as SurfaceEvent.Created
            val backend = createdWindow?.waylandBackend() ?: return
            val attached = backend.client.createShmBuffer(created.sizePx.width, created.sizePx.height)
            buffer = attached
            backend.surface.attachAndCommit(attached)
            backend.client.flush()
            val deadline = System.nanoTime() + 2_000_000_000L
            var actualAppIds = emptyList<String>()
            while (System.nanoTime() < deadline) {
                actualAppIds = queryAppIds()
                if (actualAppIds.any { it.isNotEmpty() }) break
                Thread.sleep(50)
            }
            verify(
                "Wayland app_id comes from WindowAttributes",
                expectedAppId in actualAppIds,
                "expected=$expectedAppId actual=$actualAppIds",
            )
            applicationHost.exit()
        }
    }
    val loop = toolkit.createEventLoop()
    try {
        loop.runBlocking(application)
    } finally {
        buffer?.retire()
        createdWindow?.close()
        loop.close()
    }
}

private fun runDisconnectScenario(toolkit: WaylandToolkit) {
    var created = false
    var lostEvents = 0
    var exitCalls = 0
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            host.controlFlow = ControlFlow.Wait
            when (val result = host.createWindow(WindowAttributes(decorations = false))) {
                is RequestResult.Failure -> {
                    verify("window creation for disconnect", false, result.error.message)
                    host.exit()
                }

                is RequestResult.Success -> Unit
            }
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            if (event !is WindowEvent.Surface) return
            when (event.event) {
                is SurfaceEvent.Created -> {
                    created = true
                    println("READY disconnect")
                }

                SurfaceEvent.Lost -> lostEvents++
                else -> Unit
            }
        }

        override fun onExit(host: ApplicationHost) {
            exitCalls++
        }
    }
    val loop = toolkit.createEventLoop()
    try {
        loop.runBlocking(application)
    } finally {
        loop.close()
    }
    verify(
        "compositor disconnect emits Surface.Lost",
        created && lostEvents == 1,
        "created=$created lost=$lostEvents",
    )
    verify(
        "compositor disconnect terminates runBlocking through onExit",
        exitCalls == 1,
        "onExit=$exitCalls",
    )
}

private enum class PendingRequest {
    REDRAW,
    CLOSE,
}

private fun runRequestScenario(toolkit: WaylandToolkit, request: PendingRequest) {
    lateinit var applicationHost: ApplicationHost
    lateinit var window: Window
    var created = false
    var requestSent = false
    var delivered = false
    val finished = AtomicBoolean(false)
    val timedOut = AtomicBoolean(false)
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            applicationHost = host
            host.controlFlow = ControlFlow.Wait
            when (val result = host.createWindow(WindowAttributes(decorations = false))) {
                is RequestResult.Failure -> {
                    verify("window creation for $request", false, result.error.message)
                    host.exit()
                }

                is RequestResult.Success -> window = result.value
            }
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            when (event) {
                is WindowEvent.Surface -> if (event.event is SurfaceEvent.Created) created = true
                WindowEvent.RedrawRequested -> if (request == PendingRequest.REDRAW) {
                    delivered = true
                    applicationHost.exit()
                }

                WindowEvent.CloseRequested -> if (request == PendingRequest.CLOSE) {
                    delivered = true
                    applicationHost.exit()
                }

                else -> Unit
            }
        }

        override fun onAboutToWait(host: ApplicationHost) {
            if (!created || requestSent) return
            requestSent = true
            when (request) {
                PendingRequest.REDRAW -> window.requestRedraw()
                PendingRequest.CLOSE -> window.requestClose()
            }
        }
    }
    val loop = toolkit.createEventLoop()
    val watchdog = Thread {
        try {
            Thread.sleep(2_000)
            if (!finished.get()) {
                timedOut.set(true)
                applicationHost.exit()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    watchdog.isDaemon = true
    watchdog.start()
    try {
        loop.runBlocking(application)
    } finally {
        finished.set(true)
        watchdog.interrupt()
        watchdog.join(2_000)
        loop.close()
    }
    verify(
        "$request is delivered while idle under Wait",
        requestSent && delivered && !timedOut.get(),
        "created=$created sent=$requestSent delivered=$delivered timedOut=${timedOut.get()}",
    )
}

private fun runTopologyScenario(toolkit: WaylandToolkit, expectedOutputs: Int) {
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            val monitors = host.displays()?.monitors().orEmpty()
            verify(
                "every advertised output has a stable monitor handle",
                monitors.size == expectedOutputs,
                "expected=$expectedOutputs actual=${monitors.size}",
            )
            val identities = monitors.map { monitor ->
                Triple(monitor.name, monitor.sizePx, monitor.currentVideoMode())
            }
            verify(
                "each output keeps independent name and mode state",
                identities.distinct().size == monitors.size && monitors.all { monitor ->
                    monitor.name != null && monitor.sizePx.width > 0 && monitor.sizePx.height > 0
                },
                identities.toString(),
            )
            host.exit()
        }
    }
    val loop = toolkit.createEventLoop()
    try {
        loop.runBlocking(application)
    } finally {
        loop.close()
    }
}
