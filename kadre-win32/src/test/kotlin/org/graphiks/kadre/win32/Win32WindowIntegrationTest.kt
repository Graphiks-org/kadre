package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
import org.junit.jupiter.api.Assumptions.assumeTrue

class Win32WindowIntegrationTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun closeRequestKeepsTheSurfaceAndManagedCloseDeliversOneLoss() {
        val result = runLifecycle(directDestroy = false)
        val events = result.events

        assertTrue(events.first().isCreated())
        assertEquals(1, events.count { event -> event == WindowEvent.CloseRequested })
        assertEquals(1, events.count { event -> event.isLost() })
        assertTrue(
            events.indexOfFirst { event -> event == WindowEvent.CloseRequested } >
                events.indexOfFirst { event -> event.isCreated() },
        )
        assertTrue(
            events.indexOfFirst { event -> event.isLost() } >
                events.indexOfFirst { event -> event == WindowEvent.CloseRequested },
        )
        assertTrue(events.last().isLost())
        assertNull(result.window.surface.current)
        assertEquals(0, IsWindow(MemorySegment.ofAddress(result.surface.hwnd.raw)))
        assertTrue(result.host.windows().isEmpty())
        assertNull(result.host.window(result.window.id))

        val afterClose = result.window.chrome?.setFullscreen(null) as? RequestResult.Failure
        assertTrue(afterClose?.error is RequestError.Invalid)
        result.window.close()
    }

    @Test
    fun nativeDestroyDeliversOneLossBeforeManagedCleanup() {
        val result = runLifecycle(directDestroy = true)
        val events = result.events

        assertTrue(events.first().isCreated())
        assertEquals(0, events.count { event -> event == WindowEvent.CloseRequested })
        assertEquals(1, events.count { event -> event.isLost() })
        assertTrue(events.last().isLost())
        assertNull(result.window.surface.current)
        assertEquals(0, IsWindow(MemorySegment.ofAddress(result.surface.hwnd.raw)))
        assertTrue(result.host.windows().isEmpty())
        assertNull(result.host.window(result.window.id))
    }

    @Test
    fun independentWindowsKeepDistinctIdsAndRoutes() {
        val result = onWindowThread { loop -> runTwoWindowScenario(loop) }
        val events = result.events

        assertTrue(result.first.id != result.second.id)
        assertTrue(result.firstHwnd != result.secondHwnd)
        assertEquals(2, events.count { event -> event.second.isCreated() })
        assertEquals(0, events.count { event ->
            event.first == result.first.id && event.second == WindowEvent.CloseRequested
        })
        assertEquals(1, events.count { event ->
            event.first == result.first.id && event.second.isLost()
        })
        assertEquals(1, events.count { event ->
            event.first == result.second.id && event.second == WindowEvent.CloseRequested
        })
        assertEquals(1, events.count { event ->
            event.first == result.second.id && event.second.isLost()
        })
        assertTrue(
            events.indexOfFirst { event ->
                event.first == result.first.id && event.second.isLost()
            } < events.indexOfFirst { event ->
                event.first == result.second.id && event.second == WindowEvent.CloseRequested
            },
        )
        assertTrue(events.last().first == result.second.id && events.last().second.isLost())
        assertNull(result.first.surface.current)
        assertNull(result.second.surface.current)
        assertEquals(0, IsWindow(MemorySegment.ofAddress(result.firstHwnd)))
        assertEquals(0, IsWindow(MemorySegment.ofAddress(result.secondHwnd)))
        assertTrue(result.host.windows().isEmpty())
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
            Thread(task, "kadre-win32-window-test").apply { isDaemon = true }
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

                override fun onWindowEvent(window: org.graphiks.kadre.WindowId, event: WindowEvent) {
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
}
