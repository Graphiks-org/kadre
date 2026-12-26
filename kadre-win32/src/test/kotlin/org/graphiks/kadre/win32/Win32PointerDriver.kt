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
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.GetCapture
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.managed.Win32Point
import org.graphiks.kffi.win32.managed.Win32Pointer
import org.graphiks.kffi.win32.managed.Win32WheelSettings
import org.graphiks.kffi.win32.managed.Win32WindowProperties

/** Drives posted pointer messages and real capture ownership through the owner-thread pump. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() == "posted-pointer") {
        "expected the Win32 pointer posted-pointer scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 pointer scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 pointer scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        verifyPostedPointer()
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  posted-pointer completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyPostedPointer() {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-pointer-driver").apply { isDaemon = true }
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
                val loop = Win32Toolkit().createEventLoop(EventLoopConfig())
                loopReference.set(loop)
                runPostedPointer(loop)
            } finally {
                worker.uncaughtExceptionHandler = previousHandler
            }
        },
    )
    try {
        future.get(30L, TimeUnit.SECONDS)
        check(callbackFailures.isEmpty()) { "native callback failures: $callbackFailures" }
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

private fun runPostedPointer(loop: EventLoop) {
    val events = mutableListOf<WindowEvent>()
    lateinit var ownedWindow: Window
    var hwnd = 0L
    var pageWidth = 0
    var pageHeight = 0
    lateinit var wheelSettings: Win32WheelSettings
    lateinit var verticalScreen: Win32Point
    lateinit var horizontalScreen: Win32Point

    fun postRemainingInput() {
        postButton(hwnd, WIN32_WM_XBUTTONDOWN, 30, 40, xButton = 1)
        postButton(hwnd, WIN32_WM_XBUTTONUP, 30, 40, xButton = 1)
        postButton(hwnd, WIN32_WM_XBUTTONDOWN, 35, 45, xButton = 2)
        postButton(hwnd, WIN32_WM_XBUTTONUP, 35, 45, xButton = 2)
        post(
            hwnd,
            WIN32_WM_MOUSEWHEEL,
            wheelWParam(120),
            packWords(verticalScreen.x, verticalScreen.y),
        )
        post(
            hwnd,
            WIN32_WM_MOUSEHWHEEL,
            wheelWParam(120),
            packWords(horizontalScreen.x, horizontalScreen.y),
        )
        post(hwnd, WIN32_WM_MOUSELEAVE)
        postMove(hwnd, 80, 90)
        post(hwnd, WIN32_WM_MOUSELEAVE)
        post(hwnd, WIN32_WM_MOUSELEAVE)
    }

    loop.runBlocking(
        object : Application {
            private lateinit var owner: Thread
            private var dragVerified = false
            private var releaseVerified = false
            private var idleRounds = 0

            override fun onStart(host: ApplicationHost) {
                owner = Thread.currentThread()
                host.controlFlow = ControlFlow.Poll
                val result = host.createWindow(
                    WindowAttributes(
                        title = "kadre-win32-pointer",
                        size = LogicalSize(320.0, 200.0),
                        visible = false,
                    ),
                )
                ownedWindow = when (result) {
                    is RequestResult.Success -> result.value
                    is RequestResult.Failure -> error("hidden window creation failed: ${result.error}")
                }
                hwnd = (ownedWindow.surface.current as NativeSurface.Win32).hwnd.raw
                val properties = Win32WindowProperties.read(hwnd)
                pageWidth = properties.clientWidth
                pageHeight = properties.clientHeight
                wheelSettings = Win32Pointer.wheelSettings()
                verticalScreen = Win32Pointer.clientToScreen(hwnd, 40, 50)
                horizontalScreen = Win32Pointer.clientToScreen(hwnd, 60, 70)

                postMove(hwnd, 10, 20)
                postMove(hwnd, -5, 30)
                postButton(hwnd, WIN32_WM_LBUTTONDOWN, 15, 25)
                postMove(hwnd, -20, -10)
                postButton(hwnd, WIN32_WM_RBUTTONDOWN, 18, 28)
                postButton(hwnd, WIN32_WM_LBUTTONUP, -20, -10)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                check(Thread.currentThread() === owner)
                check(window == ownedWindow.id) { "pointer event routed to another window: $window" }
                events += event
            }

            override fun onAboutToWait(host: ApplicationHost) {
                val pointerEvents = events.filter { it.isPointerSampleEvent() }
                if (!dragVerified) {
                    if (EXPECTED_LEFT_RELEASE in pointerEvents) {
                        check(events.firstOrNull().isCreated()) { "Created must be first: $events" }
                        check(events.any { it == WindowEvent.PointerEntered(true) }) {
                            "pointer entry was not delivered: $events"
                        }
                        check(pointerEvents == EXPECTED_INITIAL) {
                            "unexpected initial pointer delivery: $pointerEvents"
                        }
                        check(GetCapture().address() == hwnd) {
                            "capture was not retained while the right button remained down"
                        }
                        postButton(hwnd, WIN32_WM_RBUTTONUP, 18, 28)
                        dragVerified = true
                    }
                    return
                }
                if (!releaseVerified) {
                    if (EXPECTED_RIGHT_RELEASE in pointerEvents) {
                        check(pointerEvents == EXPECTED_RELEASE) {
                            "unexpected pointer delivery at final button release: $pointerEvents"
                        }
                        check(GetCapture().address() == 0L) {
                            "capture remained after the last button was released"
                        }
                        postRemainingInput()
                        releaseVerified = true
                    }
                    return
                }
                idleRounds++
                if (idleRounds >= 2) {
                    verifyFinalEvents(events, wheelSettings, pageWidth, pageHeight)
                    check(GetCapture().address() == 0L) { "capture leaked after the input sequence" }
                    host.exit()
                }
            }
        },
    )
    loop.close()
    loop.close()
    check(GetCapture().address() == 0L) { "capture leaked after window cleanup" }
    check(events.lastOrNull().isLost()) { "the final surface loss is missing: $events" }
    verifyFinalEvents(events, wheelSettings, pageWidth, pageHeight)
    val pointerCount = events.count { it.isPointerEvent() }
    println(
        "PASS  $pointerCount pointer events, verticalLines=${wheelSettings.verticalLines}, " +
            "horizontalCharacters=${wheelSettings.horizontalCharacters}, hidden HWND $hwnd",
    )
}

private fun verifyFinalEvents(
    events: List<WindowEvent>,
    settings: Win32WheelSettings,
    pageWidth: Int,
    pageHeight: Int,
) {
    val expected = mutableListOf<WindowEvent>()
    expected += EXPECTED_RELEASE
    expected += WindowEvent.PointerButton(
        MouseButton.BACK,
        ButtonState.PRESSED,
        PhysicalPosition(30, 40),
    )
    expected += WindowEvent.PointerButton(
        MouseButton.BACK,
        ButtonState.RELEASED,
        PhysicalPosition(30, 40),
    )
    expected += WindowEvent.PointerButton(
        MouseButton.FORWARD,
        ButtonState.PRESSED,
        PhysicalPosition(35, 45),
    )
    expected += WindowEvent.PointerButton(
        MouseButton.FORWARD,
        ButtonState.RELEASED,
        PhysicalPosition(35, 45),
    )
    expectedScroll(120, vertical = true, settings, pageWidth, pageHeight)?.let {
        expected += WindowEvent.Scroll(it, PhysicalPosition(40, 50))
    }
    expectedScroll(120, vertical = false, settings, pageWidth, pageHeight)?.let {
        expected += WindowEvent.Scroll(it, PhysicalPosition(60, 70))
    }
    expected += WindowEvent.PointerMoved(PhysicalPosition(80, 90))

    check(events.any { it == WindowEvent.PointerEntered(true) }) {
        "pointer entry was not delivered: $events"
    }
    check(events.any { it == WindowEvent.PointerEntered(false) }) {
        "pointer leave was not delivered: $events"
    }
    val actual = events.filter { it.isPointerSampleEvent() }
    check(actual == expected) { "unexpected final pointer delivery:\nactual=$actual\nexpected=$expected" }
}

/** Independent expectation from the documented native units and portable sign convention. */
private fun expectedScroll(
    delta: Int,
    vertical: Boolean,
    settings: Win32WheelSettings,
    pageWidth: Int,
    pageHeight: Int,
): ScrollDelta? {
    val increment = if (vertical) settings.verticalLines else settings.horizontalCharacters
    if (delta == 0 || increment == 0L) return null
    val notches = delta / 120.0
    if (increment == null) {
        val pixels = notches * (if (vertical) pageHeight else pageWidth).toDouble()
        return if (vertical) ScrollDelta.Pixels(0.0, -pixels) else ScrollDelta.Pixels(pixels, 0.0)
    }
    val lines = notches * increment.toDouble()
    return if (vertical) ScrollDelta.Lines(0.0, -lines) else ScrollDelta.Lines(lines, 0.0)
}

private fun post(hwnd: Long, message: Int, wParam: Long = 0L, lParam: Long = 0L) {
    val posted = PostMessageW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
    check(posted != 0) { "PostMessageW(0x${message.toString(16)}) failed" }
}

private fun postMove(hwnd: Long, x: Int, y: Int) {
    post(hwnd, WIN32_WM_MOUSEMOVE, lParam = packWords(x, y))
}

private fun postButton(hwnd: Long, message: Int, x: Int, y: Int, xButton: Int = 0) {
    val wParam = if (message == WIN32_WM_XBUTTONDOWN || message == WIN32_WM_XBUTTONUP) {
        xButton.toLong() shl 16
    } else {
        0L
    }
    post(hwnd, message, wParam, packWords(x, y))
}

private fun packWords(x: Int, y: Int): Long =
    (x.toLong() and 0xFFFFL) or ((y.toLong() and 0xFFFFL) shl 16)

private fun wheelWParam(delta: Int): Long = (delta.toLong() and 0xFFFFL) shl 16

private fun WindowEvent.isPointerEvent(): Boolean =
    isPointerSampleEvent() || this is WindowEvent.PointerEntered

private fun WindowEvent.isPointerSampleEvent(): Boolean = when (this) {
    is WindowEvent.PointerMoved,
    is WindowEvent.PointerButton,
    is WindowEvent.Scroll,
    -> true
    else -> false
}

private fun WindowEvent?.isCreated(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Created

private fun WindowEvent?.isLost(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Lost

private val EXPECTED_LEFT_RELEASE = WindowEvent.PointerButton(
    MouseButton.LEFT,
    ButtonState.RELEASED,
    PhysicalPosition(-20, -10),
)

private val EXPECTED_RIGHT_RELEASE = WindowEvent.PointerButton(
    MouseButton.RIGHT,
    ButtonState.RELEASED,
    PhysicalPosition(18, 28),
)

private val EXPECTED_INITIAL = listOf(
    WindowEvent.PointerMoved(PhysicalPosition(10, 20)),
    WindowEvent.PointerMoved(PhysicalPosition(-5, 30)),
    WindowEvent.PointerButton(MouseButton.LEFT, ButtonState.PRESSED, PhysicalPosition(15, 25)),
    WindowEvent.PointerMoved(PhysicalPosition(-20, -10)),
    WindowEvent.PointerButton(MouseButton.RIGHT, ButtonState.PRESSED, PhysicalPosition(18, 28)),
    EXPECTED_LEFT_RELEASE,
)

private val EXPECTED_RELEASE = EXPECTED_INITIAL + EXPECTED_RIGHT_RELEASE
