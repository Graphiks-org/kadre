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
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.PostMessageW

/** Drives committed UTF-16 text and focus transitions through the real owner-thread pump. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() == "committed-input") {
        "expected the Win32 text committed-input scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 text scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 text scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        verifyCommittedInput()
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  committed-input completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyCommittedInput() {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-text-driver").apply { isDaemon = true }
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
                runCommittedInput(loop)
            } finally {
                worker.uncaughtExceptionHandler = previousHandler
            }
        },
    )
    try {
        future.get(20L, TimeUnit.SECONDS)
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

private fun runCommittedInput(loop: EventLoop) {
    val events = mutableListOf<WindowEvent>()
    lateinit var ownedWindow: Window
    var hwnd = 0L

    loop.runBlocking(
        object : Application {
            private lateinit var owner: Thread
            private var verified = false
            private var idleRounds = 0

            override fun onStart(host: ApplicationHost) {
                owner = Thread.currentThread()
                host.controlFlow = ControlFlow.Poll
                val result = host.createWindow(
                    WindowAttributes(
                        title = "kadre-win32-text",
                        size = LogicalSize(160.0, 120.0),
                        visible = false,
                    ),
                )
                ownedWindow = when (result) {
                    is RequestResult.Success -> result.value
                    is RequestResult.Failure -> error("hidden window creation failed: ${result.error}")
                }
                hwnd = (ownedWindow.surface.current as NativeSurface.Win32).hwnd.raw

                post(hwnd, WIN32_WM_SETFOCUS)
                post(hwnd, WIN32_WM_CHAR, 0xD83DL, 1L)
                post(hwnd, WIN32_WM_CHAR, 0xDE00L, 1L)
                post(hwnd, WIN32_WM_CHAR, 'x'.code.toLong(), 1L)
                post(hwnd, WIN32_WM_CHAR, 0x01L, 1L)
                post(hwnd, WIN32_WM_CHAR, 0x1BL, 1L)
                post(hwnd, WIN32_WM_CHAR, '\r'.code.toLong(), 1L)
                post(hwnd, WIN32_WM_UNICHAR, 0x1F642L, 1L)
                post(hwnd, WIN32_WM_KILLFOCUS)
                post(hwnd, WIN32_WM_CHAR, 'z'.code.toLong(), 1L)
                post(hwnd, WIN32_WM_SETFOCUS)
                post(hwnd, WIN32_WM_CHAR, 'y'.code.toLong(), 1L)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                check(Thread.currentThread() === owner)
                check(window == ownedWindow.id) { "text event routed to another window: $window" }
                events += event
            }

            override fun onAboutToWait(host: ApplicationHost) {
                if (verified) return
                val texts = events.filterIsInstance<WindowEvent.Text>().map { it.text }
                if (texts == EXPECTED_TEXT) {
                    verified = true
                    host.exit()
                    return
                }
                idleRounds++
                check(idleRounds < 20) { "committed text did not arrive: $events" }
            }
        },
    )
    loop.close()
    loop.close()
    check(events.lastOrNull().isLost()) { "the final surface loss is missing: $events" }
    check(events.filterIsInstance<WindowEvent.Text>().map { it.text } == EXPECTED_TEXT) {
        "unexpected final text delivery: $events"
    }
    println("PASS  ${EXPECTED_TEXT.size} text events, hidden HWND $hwnd")
}

private fun post(hwnd: Long, message: Int, wParam: Long = 0L, lParam: Long = 0L) {
    val posted = PostMessageW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
    check(posted != 0) { "PostMessageW(0x${message.toString(16)}) failed" }
}

private fun WindowEvent?.isLost(): Boolean =
    this is WindowEvent.Surface && event == SurfaceEvent.Lost

private val EXPECTED_TEXT = listOf("😀", "x", "\n", "🙂", "y")
