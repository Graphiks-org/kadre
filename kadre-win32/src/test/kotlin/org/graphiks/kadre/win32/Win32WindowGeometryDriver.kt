package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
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
import org.graphiks.kffi.win32.generated.AdjustWindowRectExForDpi
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.generated.SendMessageW
import org.graphiks.kffi.win32.generated.tagRECT
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowProperties

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Run one native window geometry scenario in its own process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 geometry scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 geometry scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 geometry scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "runtime-resize" -> runRuntimeResizeScenario()
            "chrome" -> runChromeScenario()
            "creation-chrome" -> runCreationChromeScenario()
            "dpi-change" -> runDpiChangeScenario()
            "invalid-limits" -> runInvalidLimitsScenario()
            else -> throw IllegalArgumentException("unknown Win32 geometry scenario: $scenario")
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

private fun runRuntimeResizeScenario() {
    val result = onWindowThread { loop ->
        val application = object : ScenarioApplication(
            WindowAttributes(title = "kadre-win32-resize", size = LogicalSize(320.0, 240.0)),
        ) {
            private var target: PhysicalSize? = null
            private var initialScale: ScaleFactor? = null

            override fun onCreated(context: ScenarioContext) {
                val snapshot = Win32WindowProperties.read(context.hwnd)
                val requested = PhysicalSize(snapshot.clientWidth + 120, snapshot.clientHeight + 90)
                val outer = Win32WindowProperties.outerSize(
                    context.hwnd,
                    requested.width,
                    requested.height,
                )
                initialScale = context.window.surface.scale
                target = requested
                Win32WindowProperties.setBounds(
                    context.hwnd,
                    width = outer.width,
                    height = outer.height,
                    frameChanged = true,
                )
            }

            override fun isComplete(context: ScenarioContext): Boolean {
                val requested = target ?: return false
                val scale = initialScale ?: return false
                return context.window.surface.sizePx == requested &&
                    context.events.any { it is WindowEvent.Resized } &&
                    context.events.any { it.isSurfaceResize(requested, scale) }
            }

            override fun onComplete(context: ScenarioContext) {
                val requested = checkNotNull(target)
                val scale = checkNotNull(initialScale)
                val logicalIndex = context.events.indexOfFirst { it is WindowEvent.Resized }
                val surfaceIndex = context.events.indexOfFirst { it.isSurfaceResize(requested, scale) }
                check(logicalIndex >= 0 && logicalIndex < surfaceIndex) {
                    "resize events are missing or out of order: ${context.events}"
                }
                check(context.events.none { it is WindowEvent.ScaleFactorChanged }) {
                    "a constant-scale resize changed the scale: ${context.events}"
                }
                check(context.window.surface.sizePx == requested)
                check(context.window.surface.sizeLogical == requested.toLogical(scale))
                check(context.window.surface.scale == scale)
                check(context.surface == context.window.surface.current)
            }
        }
        runApplication(loop, application)
    }
    assertClosed(result)
    check(result.events.count { it.isCreated() } == 1)
    check(result.events.count { it is WindowEvent.Resized } == 1)
}

private fun runChromeScenario() {
    val result = onWindowThread { loop ->
        val application = object : ScenarioApplication(
            WindowAttributes(title = "kadre-win32-chrome", size = LogicalSize(320.0, 240.0)),
        ) {
            private var defaultLimits: TrackLimits? = null
            private var initialClient: PhysicalSize? = null

            override fun onCreated(context: ScenarioContext) {
                val chrome = checkNotNull(context.window.chrome)
                val initial = Win32WindowProperties.read(context.hwnd)
                initialClient = PhysicalSize(initial.clientWidth, initial.clientHeight)
                defaultLimits = readTrackLimits(context.hwnd)
                check(initial.style and WS_CAPTION != 0)
                check(initial.style and WS_THICKFRAME != 0)

                assertSuccess(chrome.setPosition(LogicalPosition(-40.0, 50.0)))
                val moved = Win32WindowProperties.read(context.hwnd)
                check(moved.outer.x == -40 && moved.outer.y == 50) { "position readback: ${moved.outer}" }

                assertSuccess(chrome.setMinSize(LogicalSize(200.0, 150.0)))
                assertSuccess(chrome.setMaxSize(LogicalSize(640.0, 480.0)))
                assertLimits(context, LogicalSize(200.0, 150.0), LogicalSize(640.0, 480.0))
                assertInvalid(chrome.setMinSize(LogicalSize(700.0, 500.0)))
                assertInvalid(chrome.setMaxSize(LogicalSize(100.0, 100.0)))
                assertLimits(context, LogicalSize(200.0, 150.0), LogicalSize(640.0, 480.0))

                assertSuccess(chrome.setMinSize(null))
                assertSuccess(chrome.setMaxSize(null))
                check(readTrackLimits(context.hwnd) == defaultLimits) {
                    "clearing limits did not restore the native defaults"
                }

                chrome.resizable = false
                var style = Win32WindowProperties.read(context.hwnd).style
                check(style and WS_THICKFRAME == 0 && style and WS_MAXIMIZEBOX == 0)
                check(style and WS_CAPTION != 0)
                chrome.decorations = false
                style = Win32WindowProperties.read(context.hwnd).style
                check(style and (WS_CAPTION or WS_SYSMENU or WS_MAXIMIZEBOX) == 0)
                chrome.resizable = true
                style = Win32WindowProperties.read(context.hwnd).style
                check(style and WS_THICKFRAME != 0 && style and WS_CAPTION == 0)
                chrome.decorations = true
                style = Win32WindowProperties.read(context.hwnd).style
                check(style and WS_CAPTION != 0 && style and WS_THICKFRAME != 0)
                check(style and WS_MAXIMIZEBOX != 0)
                val resized = Win32WindowProperties.read(context.hwnd)
                check(PhysicalSize(resized.clientWidth, resized.clientHeight) == initialClient) {
                    "style changes altered the client size"
                }

                chrome.level = WindowLevel.ALWAYS_ON_TOP
                check(Win32WindowOperations.readTopmost(context.hwnd))
                chrome.level = WindowLevel.NORMAL
                check(!Win32WindowOperations.readTopmost(context.hwnd))
                chrome.level = WindowLevel.ALWAYS_ON_BOTTOM
                check(!Win32WindowOperations.readTopmost(context.hwnd))
                check(chrome.level == WindowLevel.ALWAYS_ON_BOTTOM)
                chrome.level = WindowLevel.NORMAL
                check(!Win32WindowOperations.readTopmost(context.hwnd))

                chrome.title = "kadre-win32-chrome-renamed"
                check(Win32WindowProperties.read(context.hwnd).title == chrome.title)
                chrome.visible = false
                check(context.surface == context.window.surface.current)
                assertInvalid(chrome.setPosition(LogicalPosition(Double.NaN, 0.0)))
            }

            override fun isComplete(context: ScenarioContext): Boolean = true
        }
        runApplication(loop, application)
    }
    assertClosed(result)
    check(
        result.events.none {
            it is WindowEvent.Resized || it is WindowEvent.ScaleFactorChanged ||
                it is WindowEvent.Surface && it.event is SurfaceEvent.Resized
        },
    ) { "chrome requests emitted unexpected geometry events: ${result.events}" }
    assertClosedChromeRequests(result)
}

private fun runCreationChromeScenario() {
    val attributes = WindowAttributes(
        title = "kadre-win32-creation-chrome",
        size = LogicalSize(320.0, 240.0),
        minSize = LogicalSize(200.0, 150.0),
        resizable = false,
        decorations = false,
        level = WindowLevel.ALWAYS_ON_TOP,
    )
    val result = onWindowThread { loop ->
        val application = object : ScenarioApplication(attributes) {
            override fun onCreated(context: ScenarioContext) = Unit

            override fun isComplete(context: ScenarioContext): Boolean = true

            override fun onComplete(context: ScenarioContext) {
                val snapshot = Win32WindowProperties.read(context.hwnd)
                check(snapshot.style and WS_CAPTION == 0)
                check(snapshot.style and WS_THICKFRAME == 0)
                check(snapshot.style and WS_MAXIMIZEBOX == 0)
                check(Win32WindowOperations.readTopmost(context.hwnd))
                val expectedSize = attributes.size.toPhysical(context.window.surface.scale)
                check(context.window.surface.sizePx == expectedSize)
                check(PhysicalSize(snapshot.clientWidth, snapshot.clientHeight) == expectedSize)
                assertLimits(context, checkNotNull(attributes.minSize), null)
            }
        }
        runApplication(loop, application)
    }
    assertClosed(result)
    assertClosedChromeRequests(result)
}

private fun runDpiChangeScenario() {
    val result = onWindowThread { loop ->
        val application = object : ScenarioApplication(
            WindowAttributes(title = "kadre-win32-dpi", size = LogicalSize(320.0, 240.0)),
        ) {
            private var newScale: ScaleFactor? = null
            private var expectedSize: PhysicalSize? = null
            private var initialLogical: LogicalSize? = null

            override fun onCreated(context: ScenarioContext) {
                val snapshot = Win32WindowProperties.read(context.hwnd)
                val newDpi = if (snapshot.dpi == 96) 144 else 96
                val scale = ScaleFactor(newDpi.toDouble() / 96.0)
                val expected = LogicalSize(320.0, 240.0).toPhysical(scale)
                initialLogical = context.window.surface.sizeLogical
                newScale = scale
                expectedSize = expected

                // Synthetic message on a hidden HWND: no display mode or caller DPI context changes.
                Arena.ofConfined().use { arena ->
                    val rect = tagRECT.allocate(arena)
                    val nativeRect = tagRECT()
                    nativeRect.left(rect, 120)
                    nativeRect.top(rect, 80)
                    nativeRect.right(rect, 120 + expected.width)
                    nativeRect.bottom(rect, 80 + expected.height)
                    // The synthetic message leaves native DPI unchanged, so frame metrics must
                    // use the actual DPI while wParam drives Kadre's reported scale.
                    val adjusted = AdjustWindowRectExForDpi(
                        rect,
                        snapshot.style,
                        0,
                        snapshot.extendedStyle,
                        snapshot.dpi,
                    )
                    check(adjusted != 0) { "AdjustWindowRectExForDpi failed: ${GetLastError()}" }
                    val wParam = newDpi.toLong() or (newDpi.toLong() shl 16)
                    SendMessageW(
                        MemorySegment.ofAddress(context.hwnd),
                        WM_DPICHANGED,
                        wParam,
                        rect.address(),
                    )
                }
            }

            override fun isComplete(context: ScenarioContext): Boolean {
                val scale = newScale ?: return false
                val expected = expectedSize ?: return false
                return context.window.surface.scale == scale &&
                    context.window.surface.sizePx == expected &&
                    context.events.any { event ->
                        event is WindowEvent.ScaleFactorChanged &&
                            event.scale == scale && event.sizePx == expected
                    } &&
                    context.events.any { it.isSurfaceResize(expected, scale) }
            }

            override fun onComplete(context: ScenarioContext) {
                val scale = checkNotNull(newScale)
                val expected = checkNotNull(expectedSize)
                val scaleIndex = context.events.indexOfFirst { it is WindowEvent.ScaleFactorChanged }
                val surfaceIndex = context.events.indexOfFirst { it.isSurfaceResize(expected, scale) }
                check(scaleIndex >= 0 && scaleIndex < surfaceIndex) {
                    "DPI events are missing or out of order: ${context.events}"
                }
                check(context.events.none { it is WindowEvent.Resized }) {
                    "a stable logical size emitted Resized: ${context.events}"
                }
                check(context.window.surface.sizeLogical == initialLogical)
                check(context.window.surface.sizePx == expected)
                check(context.window.surface.scale == scale)
                check(context.surface == context.window.surface.current)
                val snapshot = Win32WindowProperties.read(context.hwnd)
                check(PhysicalSize(snapshot.clientWidth, snapshot.clientHeight) == expected)
            }
        }
        runApplication(loop, application)
    }
    assertClosed(result)
    check(result.events.count { it is WindowEvent.ScaleFactorChanged } == 1)
}

private fun runInvalidLimitsScenario() {
    onWindowThread { loop ->
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    val result = host.createWindow(
                        WindowAttributes(
                            title = "kadre-win32-invalid-limits",
                            minSize = LogicalSize(Double.MAX_VALUE, 240.0),
                        ),
                    )
                    check(result is RequestResult.Failure && result.error is RequestError.Invalid) {
                        "out-of-range minimum size did not report Invalid: $result"
                    }
                    check(host.windows().isEmpty()) { "an invalid window was registered" }

                    val window = createOwnedWindow(
                        host,
                        WindowAttributes(
                            title = "kadre-win32-valid-limits",
                            size = LogicalSize(320.0, 240.0),
                        ),
                    )
                    val chrome = checkNotNull(window.chrome)
                    assertInvalid(chrome.setMinSize(LogicalSize(Double.MAX_VALUE, 240.0)))
                    assertInvalid(chrome.setMaxSize(LogicalSize(Double.MAX_VALUE, 240.0)))
                    window.close()
                    check(host.windows().isEmpty()) { "the valid window was not cleaned up" }
                    host.exit()
                }
            },
        )
        loop.close()
        loop.close()
    }
}

private abstract class ScenarioApplication(
    private val attributes: WindowAttributes,
) : Application {
    val context = ScenarioContext()
    private val owner: Thread = Thread.currentThread()

    protected abstract fun onCreated(context: ScenarioContext)

    protected abstract fun isComplete(context: ScenarioContext): Boolean

    protected open fun onComplete(context: ScenarioContext) = Unit

    final override fun onStart(host: ApplicationHost) {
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

    final override fun onAboutToWait(host: ApplicationHost) {
        when {
            context.events.any { it.isLost() } -> host.exit()
            context.events.none { it.isCreated() } -> Unit
            context.stage == 0 -> {
                context.stage = 1
                onCreated(context)
            }
            context.stage == 1 && isComplete(context) -> {
                context.stage = 2
                onComplete(context)
                context.window.close()
            }
        }
    }
}

private class ScenarioContext {
    lateinit var host: ApplicationHost
    lateinit var window: Window
    lateinit var surface: NativeSurface.Win32
    var hwnd: Long = 0L
    val events: MutableList<WindowEvent> = mutableListOf()
    var stage: Int = 0
}

private fun runApplication(loop: EventLoop, application: ScenarioApplication): ScenarioContext {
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
        Thread(task, "kadre-win32-geometry-driver").apply { isDaemon = true }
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
        val result = future.get(8L, TimeUnit.SECONDS)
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

private fun assertLimits(
    context: ScenarioContext,
    minimum: LogicalSize?,
    maximum: LogicalSize?,
) {
    val scale = context.window.surface.scale
    val limits = readTrackLimits(context.hwnd)
    if (minimum != null) {
        val physical = minimum.toPhysical(scale)
        val outer = Win32WindowProperties.outerSize(
            context.hwnd,
            physical.width,
            physical.height,
        )
        check(limits.minWidth == outer.width && limits.minHeight == outer.height) {
            "minimum track limits differ: $limits, expected ${outer.width}x${outer.height}"
        }
    }
    if (maximum != null) {
        val physical = maximum.toPhysical(scale)
        val outer = Win32WindowProperties.outerSize(
            context.hwnd,
            physical.width,
            physical.height,
        )
        check(limits.maxWidth == outer.width && limits.maxHeight == outer.height) {
            "maximum track limits differ: $limits, expected ${outer.width}x${outer.height}"
        }
    }
}

private fun readTrackLimits(hwnd: Long): TrackLimits = Arena.ofConfined().use { arena ->
    val info = arena.allocate(40, 4)
    SendMessageW(MemorySegment.ofAddress(hwnd), WM_GETMINMAXINFO, 0L, info.address())
    TrackLimits(
        minWidth = info.get(ValueLayout.JAVA_INT, 24),
        minHeight = info.get(ValueLayout.JAVA_INT, 28),
        maxWidth = info.get(ValueLayout.JAVA_INT, 32),
        maxHeight = info.get(ValueLayout.JAVA_INT, 36),
    )
}

private data class TrackLimits(
    val minWidth: Int,
    val minHeight: Int,
    val maxWidth: Int,
    val maxHeight: Int,
)

private fun assertClosed(context: ScenarioContext) {
    check(context.events.first().isCreated()) { "Created must be first: ${context.events}" }
    check(context.events.last().isLost()) { "Lost must be last: ${context.events}" }
    check(context.window.surface.current == null) { "the closed surface is still exposed" }
    check(IsWindow(MemorySegment.ofAddress(context.hwnd)) == 0) { "the HWND is still live" }
    check(context.host.windows().isEmpty()) { "the host still lists the closed window" }
    check(context.host.window(context.window.id) == null) { "the closed WindowId still resolves" }
}

private fun assertClosedChromeRequests(context: ScenarioContext) {
    val chrome = checkNotNull(context.window.chrome)
    assertInvalid(chrome.setPosition(LogicalPosition(1.0, 2.0)))
    assertInvalid(chrome.setMinSize(LogicalSize(10.0, 10.0)))
    assertInvalid(chrome.setMaxSize(LogicalSize(20.0, 20.0)))
    val title = chrome.title
    chrome.title = "ignored-after-close"
    check(chrome.title == title)
}

private fun assertSuccess(result: RequestResult<Unit>) {
    check(result is RequestResult.Success) { "request failed: $result" }
}

private fun assertInvalid(result: RequestResult<Unit>) {
    check(result is RequestResult.Failure && result.error is RequestError.Invalid) {
        "request did not report Invalid: $result"
    }
}

private fun WindowEvent.isCreated(): Boolean =
    (this as? WindowEvent.Surface)?.event is SurfaceEvent.Created

private fun WindowEvent.isLost(): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Lost

private fun WindowEvent.isSurfaceResize(size: PhysicalSize, scale: ScaleFactor): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Resized(size, scale)

private const val WM_GETMINMAXINFO: Int = 0x0024
private const val WM_DPICHANGED: Int = 0x02E0
