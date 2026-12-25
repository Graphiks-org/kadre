package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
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
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.DestroyWindow
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.managed.Win32WindowProperties

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Run one native window lifecycle scenario in its own process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Window lifecycle scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 lifecycle scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 lifecycle scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "managed-close" -> runManagedCloseScenario()
            "native-destroy" -> runNativeDestroyScenario()
            "multiple-windows" -> runMultipleWindowsScenario()
            else -> throw IllegalArgumentException("unknown Win32 lifecycle scenario: $scenario")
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

private fun runManagedCloseScenario() {
    val result = runLifecycle(directDestroy = false)
    val events = result.events

    check(events.first().isCreated()) { "Created must be first: $events" }
    check(events.count { event -> event == WindowEvent.CloseRequested } == 1) {
        "expected one CloseRequested: $events"
    }
    check(events.count { event -> event.isLost() } == 1) { "expected one Lost: $events" }
    check(
        events.indexOfFirst { event -> event == WindowEvent.CloseRequested } >
            events.indexOfFirst { event -> event.isCreated() },
    ) { "CloseRequested must follow Created: $events" }
    check(
        events.indexOfFirst { event -> event.isLost() } >
            events.indexOfFirst { event -> event == WindowEvent.CloseRequested },
    ) { "Lost must follow CloseRequested: $events" }
    check(events.last().isLost()) { "Lost must be last: $events" }
    check(result.window.surface.current == null) { "the closed surface is still exposed" }
    check(IsWindow(MemorySegment.ofAddress(result.surface.hwnd.raw)) == 0) { "the HWND is still live" }
    check(result.host.windows().isEmpty()) { "the host still lists the closed window" }
    check(result.host.window(result.window.id) == null) { "the closed WindowId still resolves" }

    val afterClose = result.window.chrome?.setFullscreen(null) as? RequestResult.Failure
    check(afterClose?.error is RequestError.Invalid) { "closed request did not report Invalid: $afterClose" }
    result.window.close()
}

private fun runNativeDestroyScenario() {
    val result = runLifecycle(directDestroy = true)
    val events = result.events

    check(events.first().isCreated()) { "Created must be first: $events" }
    check(events.count { event -> event == WindowEvent.CloseRequested } == 0) {
        "native destruction must not synthesize CloseRequested: $events"
    }
    check(events.count { event -> event.isLost() } == 1) { "expected one Lost: $events" }
    check(events.last().isLost()) { "Lost must be last: $events" }
    check(result.window.surface.current == null) { "the destroyed surface is still exposed" }
    check(IsWindow(MemorySegment.ofAddress(result.surface.hwnd.raw)) == 0) { "the HWND is still live" }
    check(result.host.windows().isEmpty()) { "the host still lists the destroyed window" }
    check(result.host.window(result.window.id) == null) { "the destroyed WindowId still resolves" }
}

private fun runMultipleWindowsScenario() {
    val result = onWindowThread { loop -> runTwoWindowScenario(loop) }
    val events = result.events

    check(result.first.id != result.second.id) { "WindowId values are not distinct" }
    check(result.firstHwnd != result.secondHwnd) { "HWND values are not distinct" }
    check(events.count { event -> event.second.isCreated() } == 2) { "expected two Created events: $events" }
    check(
        events.count { event ->
            event.first == result.first.id && event.second == WindowEvent.CloseRequested
        } == 0,
    ) { "the first window received an unexpected CloseRequested: $events" }
    check(
        events.count { event -> event.first == result.first.id && event.second.isLost() } == 1,
    ) { "the first window must lose its surface once: $events" }
    check(
        events.count { event ->
            event.first == result.second.id && event.second == WindowEvent.CloseRequested
        } == 1,
    ) { "the second window must receive one CloseRequested: $events" }
    check(
        events.count { event -> event.first == result.second.id && event.second.isLost() } == 1,
    ) { "the second window must lose its surface once: $events" }
    check(
        events.indexOfFirst { event ->
            event.first == result.first.id && event.second.isLost()
        } < events.indexOfFirst { event ->
            event.first == result.second.id && event.second == WindowEvent.CloseRequested
        },
    ) { "the second window was used before the first loss: $events" }
    check(events.last().first == result.second.id && events.last().second.isLost()) {
        "the second Lost must be last: $events"
    }
    check(result.first.surface.current == null) { "the first surface is still exposed" }
    check(result.second.surface.current == null) { "the second surface is still exposed" }
    check(IsWindow(MemorySegment.ofAddress(result.firstHwnd)) == 0) { "the first HWND is still live" }
    check(IsWindow(MemorySegment.ofAddress(result.secondHwnd)) == 0) { "the second HWND is still live" }
    check(result.host.windows().isEmpty()) { "the host still lists closed windows" }
}

private fun runTwoWindowScenario(loop: EventLoop): TwoWindowRun {
    val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    lateinit var first: Window
    lateinit var second: Window
    lateinit var hostRef: ApplicationHost
    var firstHwnd = 0L
    var secondHwnd = 0L

    loop.runBlocking(
        object : Application {
            private lateinit var owner: Thread
            private var stage: Int = 0

            override fun onStart(host: ApplicationHost) {
                owner = Thread.currentThread()
                hostRef = host
                host.controlFlow = ControlFlow.Poll
                first = createOwnedWindow(host, "kadre-win32-first")
                second = createOwnedWindow(host, "kadre-win32-second")
                firstHwnd = (first.surface.current as NativeSurface.Win32).hwnd.raw
                secondHwnd = (second.surface.current as NativeSurface.Win32).hwnd.raw
                check(first.id != second.id)
                check(firstHwnd != secondHwnd)
                check(host.windows().size == 2)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                check(Thread.currentThread() === owner)
                events += window to event
            }

            override fun onAboutToWait(host: ApplicationHost) {
                when (stage) {
                    0 -> if (events.count { event -> event.second.isCreated() } == 2) {
                        stage = 1
                        first.close()
                        first.close()
                    }
                    1 -> if (events.any { event ->
                        event.first == first.id && event.second.isLost()
                    }) {
                        stage = 2
                        check(second.surface.current != null)
                        check(IsWindow(MemorySegment.ofAddress(secondHwnd)) != 0)
                        second.requestClose()
                        second.requestClose()
                    }
                    2 -> if (events.any { event ->
                        event.first == second.id && event.second == WindowEvent.CloseRequested
                    }) {
                        stage = 3
                        check(second.surface.current != null)
                        second.close()
                        second.close()
                    }
                    3 -> if (events.any { event ->
                        event.first == second.id && event.second.isLost()
                    }) {
                        host.exit()
                    }
                }
            }
        },
    )
    loop.close()
    loop.close()
    return TwoWindowRun(events.toList(), first, second, firstHwnd, secondHwnd, hostRef)
}

private fun createOwnedWindow(host: ApplicationHost, title: String): Window {
    val result = host.createWindow(
        WindowAttributes(title = title, size = LogicalSize(160.0, 120.0)),
    )
    return when (result) {
        is RequestResult.Success -> result.value
        is RequestResult.Failure -> error("window creation failed for $title: ${result.error}")
    }
}

private fun runLifecycle(directDestroy: Boolean): LifecycleRun =
    onWindowThread { loop -> runScenario(loop, directDestroy) }

private fun <T> onWindowThread(block: (EventLoop) -> T): T {
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-window-driver").apply { isDaemon = true }
    }
    val loopReference = AtomicReference<EventLoop>()
    val future = executor.submit(
        Callable {
            val loop = Win32Toolkit().createEventLoop(EventLoopConfig())
            loopReference.set(loop)
            block(loop)
        },
    )
    try {
        return future.get(8L, TimeUnit.SECONDS)
    } finally {
        loopReference.get()?.close()
        future.cancel(true)
        executor.shutdownNow()
    }
}

private fun runScenario(loop: EventLoop, directDestroy: Boolean): LifecycleRun {
    val events = mutableListOf<WindowEvent>()
    val attributes = WindowAttributes(
        title = "kadre-win32-lifecycle",
        size = LogicalSize(320.0, 240.0),
    )
    lateinit var ownedWindow: Window
    lateinit var hostRef: ApplicationHost
    lateinit var nativeSurface: NativeSurface.Win32

    loop.runBlocking(
        object : Application {
            private lateinit var owner: Thread
            private var closeRequestSent: Boolean = false
            private var closeCalled: Boolean = false
            private var destroyRequested: Boolean = false

            override fun onStart(host: ApplicationHost) {
                owner = Thread.currentThread()
                hostRef = host
                host.controlFlow = ControlFlow.Poll
                val created = host.createWindow(attributes)
                ownedWindow = when (created) {
                    is RequestResult.Success -> created.value
                    is RequestResult.Failure -> error("window creation failed: ${created.error}")
                }
                val current = ownedWindow.surface.current as? NativeSurface.Win32
                    ?: error("missing NativeSurface.Win32: ${ownedWindow.surface.current}")
                nativeSurface = current
                check(nativeSurface.hwnd.raw != 0L)
                check(nativeSurface.hinstance.raw != 0L)
                check(!Win32WindowProperties.read(nativeSurface.hwnd.raw).visible)
                check(ownedWindow.surface.sizePx == attributes.size.toPhysical(ownedWindow.surface.scale))
                check(host.window(ownedWindow.id) === ownedWindow)
                check(host.windows().size == 1)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                check(Thread.currentThread() === owner)
                check(window == ownedWindow.id)
                events += event
                when (val surfaceEvent = (event as? WindowEvent.Surface)?.event) {
                    is SurfaceEvent.Created -> {
                        check(surfaceEvent.surface == nativeSurface)
                        check(surfaceEvent.sizePx == ownedWindow.surface.sizePx)
                        check(surfaceEvent.scale == ownedWindow.surface.scale)
                    }
                    SurfaceEvent.Lost -> check(ownedWindow.surface.current == null)
                    else -> Unit
                }
            }

            override fun onAboutToWait(host: ApplicationHost) {
                when {
                    events.any { event -> event.isLost() } -> host.exit()
                    directDestroy && !destroyRequested && events.any { event -> event.isCreated() } -> {
                        destroyRequested = true
                        check(DestroyWindow(MemorySegment.ofAddress(nativeSurface.hwnd.raw)) != 0)
                        ownedWindow.close()
                        ownedWindow.close()
                    }
                    !directDestroy && !closeRequestSent && events.any { event -> event.isCreated() } -> {
                        closeRequestSent = true
                        ownedWindow.requestClose()
                        ownedWindow.requestClose()
                    }
                    !closeCalled && events.any { event -> event == WindowEvent.CloseRequested } -> {
                        closeCalled = true
                        check(ownedWindow.surface.current != null)
                        ownedWindow.close()
                        ownedWindow.close()
                    }
                }
            }
        },
    )
    loop.close()
    loop.close()
    return LifecycleRun(events.toList(), ownedWindow, hostRef, nativeSurface)
}

private fun WindowEvent.isCreated(): Boolean =
    (this as? WindowEvent.Surface)?.event is SurfaceEvent.Created

private fun WindowEvent.isLost(): Boolean =
    (this as? WindowEvent.Surface)?.event == SurfaceEvent.Lost

private data class TwoWindowRun(
    val events: List<Pair<WindowId, WindowEvent>>,
    val first: Window,
    val second: Window,
    val firstHwnd: Long,
    val secondHwnd: Long,
    val host: ApplicationHost,
)

private data class LifecycleRun(
    val events: List<WindowEvent>,
    val window: Window,
    val host: ApplicationHost,
    val surface: NativeSurface.Win32,
)
