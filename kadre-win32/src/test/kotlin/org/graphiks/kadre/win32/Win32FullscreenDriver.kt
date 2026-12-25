package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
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
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.graphiks.kffi.win32.managed.Win32WindowRect
import org.graphiks.kffi.win32.managed.Win32WindowSnapshot

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Run one native borderless fullscreen scenario in its own process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 fullscreen scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 fullscreen scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 fullscreen scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "borderless-roundtrip" -> runBorderlessRoundtripScenario()
            "creation-borderless" -> runCreationBorderlessScenario()
            "close-active" -> runCloseActiveScenario()
            else -> throw IllegalArgumentException("unknown Win32 fullscreen scenario: $scenario")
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

private fun runBorderlessRoundtripScenario() {
    val application = object : FullscreenApplication(
        WindowAttributes(
            title = "kadre-win32-borderless-roundtrip",
            size = LogicalSize(320.0, 240.0),
            minSize = LogicalSize(100.0, 100.0),
            level = WindowLevel.ALWAYS_ON_TOP,
        ),
    ) {
        private var stage = 0
        private lateinit var initial: InitialWindowState
        private var displayAfter: List<DisplayModeState> = emptyList()

        override fun onAboutToWait(host: ApplicationHost) {
            if (exitIfLost(host) || !hasCreated()) return
            val chrome = checkNotNull(context.window.chrome)
            when (stage) {
                0 -> {
                    // These limits are smaller than the initial client and must not constrain
                    // either the monitor-sized transition or the certified restoration.
                    assertSuccess(chrome.setMaxSize(LogicalSize(200.0, 150.0)))
                    val properties = Win32WindowProperties.read(context.hwnd)
                    val monitor = Win32WindowProperties.monitorBounds(context.hwnd)
                    initial = InitialWindowState(
                        hwnd = context.hwnd,
                        properties = properties,
                        clientSize = PhysicalSize(properties.clientWidth, properties.clientHeight),
                        surface = context.surface,
                        scale = context.window.surface.scale,
                        monitor = monitor,
                        displayModes = readDisplayModes(),
                    )
                    check(Win32WindowOperations.readTopmost(context.hwnd))
                    check(!properties.visible)

                    assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))

                    val active = Win32WindowProperties.read(context.hwnd)
                    val monitorSize = PhysicalSize(monitor.width, monitor.height)
                    check(active.style == win32BorderlessStyle(properties.style))
                    check(
                        active.extendedStyle == win32BorderlessExtendedStyle(properties.extendedStyle),
                    )
                    check(active.outer == monitor) { "borderless bounds: ${active.outer} != $monitor" }
                    check(
                        PhysicalSize(active.clientWidth, active.clientHeight) == monitorSize,
                    ) { "borderless client size does not match the monitor" }
                    check(!active.visible) { "the hidden test window became visible" }
                    check(Win32WindowOperations.readTopmost(context.hwnd))
                    check(context.hwnd == initial.hwnd)
                    check(context.window.surface.current == initial.surface)
                    check(context.window.surface.sizePx == monitorSize)
                    check(context.window.surface.scale == initial.scale)
                    stage = 1
                }
                1 -> {
                    val monitorSize = PhysicalSize(initial.monitor.width, initial.monitor.height)
                    check(context.events.any { it.isSurfaceResize(monitorSize, initial.scale) }) {
                        "the borderless geometry was not dispatched: ${context.events}"
                    }
                    check(context.events.count { it.isCreated() } == 1)
                    check(context.events.none { it.isLost() })
                    val beforeIntent = Win32WindowProperties.read(context.hwnd)

                    chrome.resizable = false
                    chrome.decorations = false
                    chrome.level = WindowLevel.NORMAL
                    chrome.visible = true
                    check(chrome.visible) { "the latest visibility intent was not retained" }
                    check(!Win32WindowProperties.read(context.hwnd).visible) {
                        "deferred visibility reached the native window"
                    }

                    // Repeating the active mode certifies native state, not the deferred intent.
                    assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))
                    assertUnsupported(chrome.setFullscreen(FullscreenMode.Exclusive()))
                    assertInvalid(chrome.setPosition(LogicalPosition(10.0, 20.0)))
                    assertInvalid(chrome.setMinSize(null))
                    assertInvalid(chrome.setMaxSize(null))

                    chrome.visible = false
                    val afterIntent = Win32WindowProperties.read(context.hwnd)
                    check(afterIntent.style == beforeIntent.style)
                    check(afterIntent.extendedStyle == beforeIntent.extendedStyle)
                    check(afterIntent.outer == beforeIntent.outer)
                    check(!afterIntent.visible)
                    check(Win32WindowOperations.readTopmost(context.hwnd)) {
                        "deferred stacking changed the native topmost state"
                    }
                    check(context.window.surface.current == initial.surface)
                    stage = 2
                }
                2 -> {
                    assertSuccess(chrome.setFullscreen(null))
                    displayAfter = readDisplayModes()

                    val restored = Win32WindowProperties.read(context.hwnd)
                    val expectedStyle = win32WindowStyle(
                        initial.properties.style,
                        resizable = false,
                        decorations = false,
                    )
                    check(restored.style == expectedStyle) {
                        "deferred chrome style was not applied: ${restored.style} != $expectedStyle"
                    }
                    val expectedExtendedStyle = initial.properties.extendedStyle and
                        (WIN32_BORDERLESS_EX_FRAME_BITS or WS_EX_TOPMOST).inv()
                    check(restored.extendedStyle == expectedExtendedStyle) {
                        "deferred extended chrome differs: " +
                            "${restored.extendedStyle.toUInt().toString(16)} != " +
                            expectedExtendedStyle.toUInt().toString(16)
                    }
                    check(!restored.visible)
                    check(
                        PhysicalSize(restored.clientWidth, restored.clientHeight) == initial.clientSize,
                    ) { "the restored client size differs" }
                    check(
                        restored.outer.x == initial.properties.outer.x &&
                            restored.outer.y == initial.properties.outer.y,
                    ) { "the restored position differs: ${restored.outer} != ${initial.properties.outer}" }
                    check(!Win32WindowOperations.readTopmost(context.hwnd))
                    check(!chrome.resizable && !chrome.decorations)
                    check(chrome.level == WindowLevel.NORMAL && !chrome.visible)
                    check(context.hwnd == initial.hwnd)
                    check(context.window.surface.current == initial.surface)
                    check(context.window.surface.sizePx == initial.clientSize)
                    check(context.window.surface.scale == initial.scale)
                    stage = 3
                }
                3 -> {
                    check(displayAfter == initial.displayModes) {
                        "the current display mode changed during a borderless transition"
                    }
                    check(context.events.count { it.isCreated() } == 1)
                    check(context.events.none { it.isLost() })
                    check(context.events.none { it is WindowEvent.ScaleFactorChanged })
                    val enterIndex = context.events.indexOfFirst {
                        it.isSurfaceResize(
                            PhysicalSize(initial.monitor.width, initial.monitor.height),
                            initial.scale,
                        )
                    }
                    val restoreIndex = context.events.indexOfLast {
                        it.isSurfaceResize(initial.clientSize, initial.scale)
                    }
                    check(enterIndex >= 0 && restoreIndex > enterIndex) {
                        "restoration geometry was not dispatched after entry: ${context.events}"
                    }
                    context.window.close()
                    stage = 4
                }
            }
        }
    }
    val result = onWindowThread { loop -> runApplication(loop, application) }
    assertClosed(result)
    check(result.events.count { it.isCreated() } == 1)
    check(result.events.count { it.isLost() } == 1)
}

private fun runCreationBorderlessScenario() {
    val application = object : FullscreenApplication(
        WindowAttributes(
            title = "kadre-win32-creation-borderless",
            size = LogicalSize(320.0, 240.0),
            fullscreen = FullscreenMode.Borderless,
        ),
    ) {
        private var stage = 0
        private var expectedRestoreSize: PhysicalSize? = null
        private var originalSurface: NativeSurface.Win32? = null
        private var originalHwnd: Long = 0L

        override fun onAboutToWait(host: ApplicationHost) {
            if (exitIfLost(host) || !hasCreated()) return
            val chrome = checkNotNull(context.window.chrome)
            when (stage) {
                0 -> {
                    val created = context.events.first() as WindowEvent.Surface
                    val createdEvent = created.event as SurfaceEvent.Created
                    val monitor = Win32WindowProperties.monitorBounds(context.hwnd)
                    val monitorSize = PhysicalSize(monitor.width, monitor.height)
                    check(createdEvent.sizePx == monitorSize) {
                        "Created does not carry final borderless geometry: $createdEvent"
                    }
                    check(createdEvent.scale == context.window.surface.scale)
                    check(context.window.surface.sizePx == monitorSize)
                    val active = Win32WindowProperties.read(context.hwnd)
                    check(active.outer == monitor)
                    check(active.style and WS_POPUP != 0)
                    check(
                        active.style and (WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or
                            WS_MAXIMIZEBOX or WS_THICKFRAME) == 0,
                    )
                    check(!active.visible)
                    expectedRestoreSize = attributes.size.toPhysical(createdEvent.scale)
                    originalSurface = context.surface
                    originalHwnd = context.hwnd
                    stage = 1
                }
                1 -> {
                    assertSuccess(chrome.setFullscreen(null))
                    val expected = checkNotNull(expectedRestoreSize)
                    val restored = Win32WindowProperties.read(context.hwnd)
                    check(PhysicalSize(restored.clientWidth, restored.clientHeight) == expected)
                    check(restored.style and WS_POPUP == 0)
                    check(restored.style and WS_CAPTION != 0)
                    check(restored.style and WS_THICKFRAME != 0)
                    check(!restored.visible)
                    check(context.window.surface.sizePx == expected)
                    check(context.window.surface.current == originalSurface)
                    check(context.hwnd == originalHwnd)
                    stage = 2
                }
                2 -> {
                    check(context.events.count { it.isCreated() } == 1)
                    check(context.events.none { it.isLost() })
                    context.window.close()
                    stage = 3
                }
            }
        }
    }
    val result = onWindowThread { loop -> runApplication(loop, application) }
    assertClosed(result)
    check(result.events.count { it.isCreated() } == 1)
    check(result.events.count { it.isLost() } == 1)
}

private fun runCloseActiveScenario() {
    val application = object : FullscreenApplication(
        WindowAttributes(
            title = "kadre-win32-close-active",
            size = LogicalSize(320.0, 240.0),
            resizable = false,
        ),
    ) {
        private var stage = 0
        private var monitor: Win32WindowRect? = null

        override fun onAboutToWait(host: ApplicationHost) {
            if (exitIfLost(host) || !hasCreated()) return
            when (stage) {
                0 -> {
                    val chrome = checkNotNull(context.window.chrome)
                    monitor = Win32WindowProperties.monitorBounds(context.hwnd)
                    assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))
                    check(Win32WindowProperties.read(context.hwnd).outer == monitor)
                    stage = 1
                }
                1 -> {
                    check(context.events.count { it.isCreated() } == 1)
                    check(context.events.none { it.isLost() })
                    check(Win32WindowProperties.read(context.hwnd).outer == monitor)
                    context.window.close()
                    context.window.close()
                    stage = 2
                }
            }
        }
    }
    val result = onWindowThread { loop -> runApplication(loop, application) }
    assertClosed(result)
    check(result.events.count { it.isCreated() } == 1)
    check(result.events.count { it.isLost() } == 1)
    assertInvalid(checkNotNull(result.window.chrome).setFullscreen(null))
}

private abstract class FullscreenApplication(
    protected val attributes: WindowAttributes,
) : Application {
    val context = FullscreenContext()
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

private class FullscreenContext {
    lateinit var host: ApplicationHost
    lateinit var window: Window
    lateinit var surface: NativeSurface.Win32
    var hwnd: Long = 0L
    val events: MutableList<WindowEvent> = mutableListOf()
}

private data class InitialWindowState(
    val hwnd: Long,
    val properties: Win32WindowSnapshot,
    val clientSize: PhysicalSize,
    val surface: NativeSurface.Win32,
    val scale: ScaleFactor,
    val monitor: Win32WindowRect,
    val displayModes: List<DisplayModeState>,
)

private data class DisplayModeState(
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
)

private fun readDisplayModes(): List<DisplayModeState> = Win32Displays.snapshot().map { display ->
    val current = checkNotNull(display.current) { "a Win32 display has no current mode" }
    DisplayModeState(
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

private fun runApplication(loop: EventLoop, application: FullscreenApplication): FullscreenContext {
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
        Thread(task, "kadre-win32-fullscreen-driver").apply { isDaemon = true }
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
        val result = future.get(20L, TimeUnit.SECONDS)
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

private fun assertClosed(context: FullscreenContext) {
    check(context.events.first().isCreated()) { "Created must be first: ${context.events}" }
    check(context.events.last().isLost()) { "Lost must be last: ${context.events}" }
    check(context.window.surface.current == null) { "the closed surface is still exposed" }
    check(IsWindow(MemorySegment.ofAddress(context.hwnd)) == 0) { "the HWND is still live" }
    check(context.host.windows().isEmpty()) { "the host still lists the closed window" }
    check(context.host.window(context.window.id) == null) { "the closed WindowId still resolves" }
}

private fun assertSuccess(result: RequestResult<Unit>) {
    check(result is RequestResult.Success) { "request failed: $result" }
}

private fun assertInvalid(result: RequestResult<Unit>) {
    check(result is RequestResult.Failure && result.error is RequestError.Invalid) {
        "request did not report Invalid: $result"
    }
}

private fun assertUnsupported(result: RequestResult<Unit>) {
    check(result is RequestResult.Failure && result.error is RequestError.Unsupported) {
        "request did not report Unsupported: $result"
    }
}

private fun WindowEvent.isCreated(): Boolean =
    (this as? WindowEvent.Surface)?.event is SurfaceEvent.Created

private fun WindowEvent.isLost(): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Lost

private fun WindowEvent.isSurfaceResize(size: PhysicalSize, scale: ScaleFactor): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Resized(size, scale)
