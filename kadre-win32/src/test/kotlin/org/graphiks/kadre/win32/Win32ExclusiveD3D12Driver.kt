package org.graphiks.kadre.win32

import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.VideoMode
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32D3D12ClearColor
import org.graphiks.kffi.win32.managed.Win32D3D12Pixel
import org.graphiks.kffi.win32.managed.Win32D3D12Swapchain
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.graphiks.kffi.win32.managed.Win32WindowRect
import org.graphiks.kffi.win32.managed.Win32WindowSnapshot

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) ""
    else "  [$detail]"
    println("$status  $label$suffix")
}

private fun proof(label: String, detail: String) {
    println("PROOF  $label  $detail")
}

/**
 * Run one real D3D12 exclusive-fullscreen smoke scenario in its own process.
 *
 * The scenario changes the real display mode of the target monitor and restores it, so it
 * requires the explicit KADRE_WIN32_EXCLUSIVE_NATIVE=1 authorization on top of the integration
 * gate. Every step prints a PROOF line; the process exit code is non-zero when any check fails
 * or when the display modes differ from the baseline after the run.
 */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 exclusive D3D12 scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 exclusive D3D12 scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 exclusive D3D12 scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    check(System.getenv("KADRE_WIN32_EXCLUSIVE_NATIVE") == "1") {
        "real exclusive display-mode scenarios require explicit " +
            "KADRE_WIN32_EXCLUSIVE_NATIVE=1 authorization"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "exclusive-d3d12-roundtrip" -> runExclusiveD3D12RoundtripScenario()
            else -> throw IllegalArgumentException("unknown Win32 exclusive D3D12 scenario: $scenario")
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

private fun runExclusiveD3D12RoundtripScenario() {
    val baseline = readDisplayModes()
    check(baseline.isNotEmpty()) { "no Win32 display was enumerated" }
    proof("baseline-display-modes", baseline.joinToString("; ") { it.describe() })

    val application = object : ExclusiveD3D12Application(
        WindowAttributes(
            title = "kadre-win32-exclusive-d3d12-roundtrip",
            size = LogicalSize(320.0, 240.0),
            visible = true,
        ),
    ) {
        private var stage = 0

        override fun onAboutToWait(host: ApplicationHost) {
            if (exitIfLost(host) || !hasCreated()) return
            val chrome = checkNotNull(context.window.chrome)
            when (stage) {
                0 -> {
                    val hwnd = context.hwnd
                    val initial = Win32WindowProperties.read(hwnd)
                    val initialMonitor = Win32WindowProperties.monitorBounds(hwnd)
                    proof("initial-window", initial.describe())
                    var entered = false
                    var swapchain: Win32D3D12Swapchain? = null
                    try {
                        // Refusals must happen before any capture: an unknown monitor and an
                        // unavailable mode are both refused while the display modes stay baseline.
                        val unknownMonitor = object : Monitor {
                            override val name: String? = "kadre-win32-absent-probe"
                            override val sizePx: PhysicalSize = PhysicalSize(1, 1)
                            override val scale: ScaleFactor = ScaleFactor(1.0)
                            override fun videoModes(): List<VideoMode> = emptyList()
                            override fun currentVideoMode(): VideoMode? = null
                        }
                        val unknownResult = chrome.setFullscreen(
                            FullscreenMode.Exclusive(unknownMonitor, null),
                        )
                        check(
                            unknownResult is RequestResult.Failure &&
                                unknownResult.error is RequestError.Invalid,
                        ) { "an unknown monitor was not refused as Invalid: $unknownResult" }
                        proof("refused-unknown-monitor", unknownResult.toString())

                        val topology = checkNotNull(host.displays()) {
                            "the Win32 host has no display topology"
                        }
                        val monitor = checkNotNull(topology.primary) {
                            "the Win32 topology has no primary monitor"
                        }
                        val current = checkNotNull(monitor.currentVideoMode()) {
                            "the primary monitor has no current video mode"
                        }
                        val unavailable = chrome.setFullscreen(
                            FullscreenMode.Exclusive(
                                monitor,
                                VideoMode(PhysicalSize(7, 7), 12_345),
                            ),
                        )
                        check(
                            unavailable is RequestResult.Failure &&
                                unavailable.error is RequestError.Invalid,
                        ) { "an unavailable mode was not refused as Invalid: $unavailable" }
                        proof("refused-unavailable-mode", unavailable.toString())
                        check(readDisplayModes() == baseline) {
                            "a refused request changed the display modes"
                        }
                        proof("refusals-left-display-modes-untouched", "baseline preserved")

                        val requested = chooseRequestedMode(monitor, current, initialMonitor)
                        proof(
                            "chosen-target",
                            "monitor=${monitor.name} current=$current requested=$requested",
                        )

                        // A real D3D12 consumer opens its swapchain on the owned HWND.
                        val opened = Win32D3D12Swapchain.open(
                            hwnd,
                            initial.clientWidth,
                            initial.clientHeight,
                        )
                        swapchain = opened
                        val description = opened.description()
                        check(
                            description.width == initial.clientWidth &&
                                description.height == initial.clientHeight,
                        ) { "swapchain description mismatch: $description" }
                        proof(
                            "swapchain-opened-windowed",
                            "device=0x${opened.deviceAddress.toString(16)} " +
                                "queue=0x${opened.commandQueueAddress.toString(16)} " +
                                "swapchain=0x${opened.swapchainAddress.toString(16)} $description",
                        )

                        val entry = chrome.setFullscreen(
                            FullscreenMode.Exclusive(monitor, requested),
                        )
                        check(entry is RequestResult.Success) { "exclusive entry failed: $entry" }
                        entered = true
                        proof("exclusive-entered", entry.toString())

                        // The display mode really changed: exactly one monitor moved to the
                        // requested native mode, which proves there was no silent borderless
                        // fallback over an unchanged desktop mode.
                        val during = readDisplayModes()
                        val changed = during.zip(baseline).filter { (now, before) ->
                            now.key != before.key || now.width != before.width ||
                                now.height != before.height || now.hz != before.hz
                        }
                        if (requested != current) {
                            check(changed.size == 1) {
                                "expected exactly one changed display mode, got $changed"
                            }
                            val applied = changed.single().first
                            check(
                                applied.width == requested.size.width &&
                                    applied.height == requested.size.height &&
                                    applied.hz * 1_000 == requested.refreshRateMilliHertz,
                            ) { "the applied mode $applied does not match $requested" }
                            proof("display-mode-applied", applied.describe())
                        } else {
                            check(during == baseline) {
                                "entering with the current mode changed another display: $during"
                            }
                            proof("display-mode-applied", "current mode re-certified: $current")
                        }

                        val active = Win32WindowProperties.read(hwnd)
                        val expectedBounds = Win32WindowRect(
                            initialMonitor.x,
                            initialMonitor.y,
                            requested.size.width,
                            requested.size.height,
                        )
                        check(active.outer == expectedBounds) {
                            "the exclusive window does not cover the target monitor: " +
                                "${active.outer} != $expectedBounds"
                        }
                        check(active.visible) { "the exclusive window lost visibility" }
                        proof("window-presents-over-monitor", active.describe())

                        // The swapchain sits on the exclusive monitor's DXGI output.
                        opened.containingOutput().use { output ->
                            val outputDescription = output.description()
                            check(
                                outputDescription.left == initialMonitor.x &&
                                    outputDescription.top == initialMonitor.y &&
                                    outputDescription.right == initialMonitor.x + requested.size.width &&
                                    outputDescription.bottom == initialMonitor.y + requested.size.height,
                            ) { "the swapchain output is not the target monitor: $outputDescription" }
                            proof("swapchain-on-exclusive-output", outputDescription.toString())
                        }

                        // Swapchain recreation after the mode change, then a real presented
                        // frame read back pixel by pixel.
                        val resized = opened.resize(active.clientWidth, active.clientHeight)
                        check(
                            resized.width == active.clientWidth &&
                                resized.height == active.clientHeight,
                        ) { "swapchain resize readback mismatch: $resized" }
                        check(opened.present(0, 0) >= 0) { "present failed on the exclusive mode" }
                        val red = Win32D3D12ClearColor(1.0f, 0.0f, 0.0f, 1.0f)
                        val frame = opened.readClearedFrame(red)
                        val expected = Win32D3D12Pixel(255, 0, 0, 255)
                        check(frame.width == active.clientWidth && frame.height == active.clientHeight) {
                            "the readback frame does not match the exclusive client area"
                        }
                        check(
                            frame.pixel(0, 0) == expected &&
                                frame.pixel(frame.width - 1, 0) == expected &&
                                frame.pixel(0, frame.height - 1) == expected &&
                                frame.pixel(frame.width - 1, frame.height - 1) == expected &&
                                frame.pixel(frame.width / 2, frame.height / 2) == expected,
                        ) { "the presented frame did not read back as the clear color" }
                        proof(
                            "exclusive-frame-readback",
                            "${frame.width}x${frame.height} pixel(0,0)=${frame.pixel(0, 0)}",
                        )

                        val exit = chrome.setFullscreen(null)
                        check(exit is RequestResult.Success) { "exclusive exit failed: $exit" }
                        entered = false
                        proof("exclusive-exited", exit.toString())

                        // Restoration proofs: the display modes return to the exact baseline and
                        // the window gets its opening style, bounds and visibility back.
                        val restored = readDisplayModes()
                        check(restored == baseline) {
                            "the display modes were not restored: $restored != $baseline"
                        }
                        proof("display-modes-restored", restored.joinToString("; ") { it.describe() })
                        val restoredWindow = Win32WindowProperties.read(hwnd)
                        check(
                            restoredWindow.style == initial.style &&
                                restoredWindow.extendedStyle == initial.extendedStyle &&
                                restoredWindow.outer == initial.outer &&
                                restoredWindow.visible == initial.visible,
                        ) {
                            "the window was not restored: $restoredWindow != $initial"
                        }
                        proof("window-restored", restoredWindow.describe())

                        val backResized = opened.resize(
                            restoredWindow.clientWidth,
                            restoredWindow.clientHeight,
                        )
                        check(
                            backResized.width == restoredWindow.clientWidth &&
                                backResized.height == restoredWindow.clientHeight,
                        ) { "post-restore swapchain resize mismatch: $backResized" }
                        check(opened.present(0, 0) >= 0) { "present failed after restoration" }
                        val green = Win32D3D12ClearColor(0.0f, 1.0f, 0.0f, 1.0f)
                        val restoredFrame = opened.readClearedFrame(green)
                        check(
                            restoredFrame.pixel(0, 0) == Win32D3D12Pixel(0, 255, 0, 255),
                        ) { "the post-restore frame did not read back as the clear color" }
                        proof(
                            "post-restore-frame-readback",
                            "${restoredFrame.width}x${restoredFrame.height} " +
                                "pixel(0,0)=${restoredFrame.pixel(0, 0)}",
                        )
                    } finally {
                        swapchain?.let { owner ->
                            val closed = runCatching { owner.close() }
                            if (closed.isFailure) {
                                println("WARN  swapchain close failed: ${closed.exceptionOrNull()}")
                            }
                        }
                        if (entered) {
                            val restored = runCatching { chrome.setFullscreen(null) }
                            check(restored.isSuccess) {
                                "the scenario failed and the exclusive exit also failed: $restored"
                            }
                            proof("emergency-restore-after-failure", restored.toString())
                        }
                    }
                    context.window.close()
                    stage = 1
                }
                1 -> Unit
            }
        }
    }
    val result = onWindowThread { loop -> runApplication(loop, application) }
    check(result.events.count { it.isCreated() } == 1) { "expected one Created: ${result.events}" }
    check(result.events.count { it.isLost() } == 1) { "expected one Lost: ${result.events}" }
    check(result.window.surface.current == null) { "the closed surface is still exposed" }
    check(result.host.windows().isEmpty()) { "the host still lists the closed window" }

    val after = readDisplayModes()
    check(after == baseline) {
        "the display modes differ from the baseline after the process ran: $after != $baseline"
    }
    proof("post-process-display-modes", "baseline preserved after loop exit")
}

/**
 * Picks an unambiguous enumerated native mode, preferring a smaller one, else the current mode.
 *
 * The public [Monitor.videoModes] list is deduplicated, so ambiguity between native identities is
 * only visible in the native snapshot: a public value shared by several native mode keys would be
 * refused by the resolver, so the choice groups the native modes by public value and keeps only
 * the values exactly one native identity maps to.
 */
private fun chooseRequestedMode(
    monitor: Monitor,
    current: VideoMode,
    windowMonitor: Win32WindowRect,
): VideoMode {
    val nativeDisplays = Win32Displays.snapshot()
    val target = nativeDisplays.firstOrNull { it.deviceName == monitor.name }
        ?: nativeDisplays.firstOrNull {
            it.left == windowMonitor.x && it.top == windowMonitor.y &&
                it.right - it.left == windowMonitor.width &&
                it.bottom - it.top == windowMonitor.height
        }
        ?: error("no native display matches the requested monitor ${monitor.name}")
    val byPublicValue = target.modes.groupBy {
        VideoMode(PhysicalSize(it.width, it.height), it.hz * 1_000)
    }
    val unambiguous = byPublicValue.filter { (_, modes) -> modes.size == 1 }.keys
    proof(
        "native-mode-inventory",
        "display=${target.deviceName} nativeModes=${target.modes.size} " +
            "unambiguousPublicValues=${unambiguous.size}",
    )
    val currentArea = current.size.width * current.size.height
    val smaller = unambiguous.filter {
        val area = it.size.width * it.size.height
        it != current && area < currentArea && area * 4 >= currentArea
    }
    return smaller.minByOrNull { it.size.width * it.size.height }
        ?: unambiguous.firstOrNull { it == current }
        ?: error(
            "no unambiguous native mode is available on ${target.deviceName}; " +
                "the exclusive request would be refused as ambiguous",
        )
}

private fun readDisplayModes(): List<D3D12DisplayModeState> = Win32Displays.snapshot().map { display ->
    val current = checkNotNull(display.current) { "a Win32 display has no current mode" }
    D3D12DisplayModeState(
        monitor = display.monitor,
        left = display.left,
        top = display.top,
        right = display.right,
        bottom = display.bottom,
        key = current.key,
        width = current.width,
        height = current.height,
        hz = current.hz,
        bits = current.bits,
    )
}.sortedBy { it.monitor }

private data class D3D12DisplayModeState(
    val monitor: Long,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val key: Long,
    val width: Int,
    val height: Int,
    val hz: Int,
    val bits: Int,
) {
    fun describe(): String =
        "monitor=0x${monitor.toString(16)} rect=$left,$top,$right,$bottom " +
            "mode=${width}x$height@$hz ${bits}bit key=$key"
}

private fun Win32WindowSnapshot.describe(): String =
    "outer=$outer client=${clientWidth}x$clientHeight style=0x${style.toString(16)} " +
        "exStyle=0x${extendedStyle.toUInt().toString(16)} visible=$visible"

private abstract class ExclusiveD3D12Application(
    protected val attributes: WindowAttributes,
) : Application {
    val context = ExclusiveD3D12Context()
    private lateinit var owner: Thread

    final override fun onStart(host: ApplicationHost) {
        owner = Thread.currentThread()
        context.host = host
        host.controlFlow = ControlFlow.Poll
        context.window = createOwnedWindow(host, attributes)
        context.surface = checkNotNull(context.window.surface.current as? NativeSurface.Win32)
        context.hwnd = context.surface.hwnd.raw
    }

    final override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        check(Thread.currentThread() === owner)
        check(window == context.window.id)
        context.events += event
    }

    protected fun hasCreated(): Boolean = context.events.any { it.isCreated() }

    protected fun exitIfLost(host: ApplicationHost): Boolean {
        if (context.events.none { it.isLost() }) return false
        host.exit()
        return true
    }
}

private class ExclusiveD3D12Context {
    lateinit var host: ApplicationHost
    lateinit var window: Window
    lateinit var surface: NativeSurface.Win32
    var hwnd: Long = 0L
    val events: MutableList<WindowEvent> = mutableListOf()
}

private fun runApplication(loop: EventLoop, application: ExclusiveD3D12Application):
    ExclusiveD3D12Context {
    loop.runBlocking(application)
    loop.close()
    loop.close()
    return application.context
}

private fun createOwnedWindow(host: ApplicationHost, attributes: WindowAttributes): Window {
    val result = host.createWindow(attributes)
    return when (result) {
        is RequestResult.Success -> result.value
        is RequestResult.Failure -> error("window creation failed: ${result.error}")
    }
}

private fun <T> onWindowThread(block: (EventLoop) -> T): T {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-exclusive-d3d12-driver").apply { isDaemon = true }
    }
    val loopReference = AtomicReference<EventLoop>()
    val future = executor.submit(
        Callable {
            val worker = Thread.currentThread()
            val previousHandler = worker.uncaughtExceptionHandler
            worker.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                callbackFailures += error
            }
            try {
                val callerContext = Win32DpiAwareness.currentThreadContext()
                val loop = Win32Toolkit().createEventLoop(EventLoopConfig())
                loopReference.set(loop)
                try {
                    val result = block(loop)
                    check(
                        Win32DpiAwareness.areEqual(
                            callerContext,
                            Win32DpiAwareness.currentThreadContext(),
                        ),
                    ) { "the event loop did not restore the caller DPI context" }
                    result
                } finally {
                    loop.close()
                }
            } finally {
                worker.uncaughtExceptionHandler = previousHandler
            }
        },
    )
    try {
        val result = future.get(60L, TimeUnit.SECONDS)
        check(callbackFailures.isEmpty()) { "native callback failures: $callbackFailures" }
        return result
    } catch (failure: Throwable) {
        if (callbackFailures.isNotEmpty()) {
            failure.addSuppressed(IllegalStateException("native callback failures: $callbackFailures"))
        }
        throw failure
    } finally {
        loopReference.get()?.close()
        future.cancel(true)
        executor.shutdownNow()
    }
}

private fun WindowEvent.isCreated(): Boolean =
    (this as? WindowEvent.Surface)?.event is SurfaceEvent.Created

private fun WindowEvent.isLost(): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Lost
