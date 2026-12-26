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
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.GetCapture
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.managed.Win32WindowOperations

/** Verifies system cursor readback, per-window visibility and owned-resource cleanup. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() == "cursor-state") {
        "expected the Win32 cursor cursor-state scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 cursor scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 cursor scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        verifyCursorState()
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  cursor-state completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyCursorState() {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-cursor-driver").apply { isDaemon = true }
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
                runCursorState(loop)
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

private fun runCursorState(loop: EventLoop) {
    val previousCursor = Win32WindowOperations.currentCursor()
    val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    lateinit var first: Window
    lateinit var second: Window
    lateinit var firstCursor: CursorControl
    lateinit var secondCursor: CursorControl
    var firstHwnd = 0L
    var secondHwnd = 0L
    var hiddenHandle = 0L

    try {
        loop.runBlocking(
            object : Application {
                private lateinit var owner: Thread
                private val actions = ArrayDeque<() -> Unit>()
                private var verifyNext: (() -> Unit)? = null

                override fun onStart(host: ApplicationHost) {
                    owner = Thread.currentThread()
                    host.controlFlow = ControlFlow.Poll
                    first = createOwnedWindow(host, "kadre-win32-cursor-first")
                    second = createOwnedWindow(host, "kadre-win32-cursor-second")
                    firstHwnd = first.hwnd()
                    secondHwnd = second.hwnd()
                    firstCursor = checkNotNull(first.cursor) { "the first window has no cursor control" }
                    secondCursor = checkNotNull(second.cursor) { "the second window has no cursor control" }

                    check(firstCursor.setPosition(PhysicalPosition(10, 20)).isUnsupported())
                    check(firstCursor.setIcon(CursorIcon.NONE).isUnsupported())

                    select(firstHwnd, firstCursor, CursorIcon.CROSSHAIR, 32515)
                    actions += {
                        check(firstCursor.setVisible(false).isSuccess())
                        verifyNext = {
                            hiddenHandle = Win32WindowOperations.currentCursor()
                            check(hiddenHandle != Win32WindowOperations.systemCursor(32515))
                        }
                        postCursor(firstHwnd)
                    }
                    actions += {
                        check(firstCursor.setIcon(CursorIcon.POINTER).isSuccess())
                        verifyNext = { check(Win32WindowOperations.currentCursor() == hiddenHandle) }
                        postCursor(firstHwnd)
                    }
                    select(secondHwnd, secondCursor, CursorIcon.TEXT, 32513)
                    actions += {
                        verifyNext = { check(Win32WindowOperations.currentCursor() == hiddenHandle) }
                        postCursor(firstHwnd)
                    }
                    actions += {
                        check(firstCursor.setVisible(true).isSuccess())
                        verifyNext = {
                            check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(32649))
                        }
                        postCursor(firstHwnd)
                    }

                    EXPECTED_ICONS.forEach { (icon, resource) ->
                        select(firstHwnd, firstCursor, icon, resource)
                    }
                    actions += {
                        verifyNext = { check(GetCapture().address() == firstHwnd) }
                        postButton(firstHwnd, WIN32_WM_LBUTTONDOWN, 15, 25)
                    }
                    actions += {
                        check(firstCursor.setIcon(CursorIcon.CROSSHAIR).isSuccess())
                        check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(32515)) {
                            "a captured window did not apply its icon immediately"
                        }
                        check(firstCursor.setVisible(false).isSuccess())
                        check(Win32WindowOperations.currentCursor() == hiddenHandle)
                        check(firstCursor.setVisible(true).isSuccess())
                        check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(32515))
                        verifyNext = { check(GetCapture().address() == 0L) }
                        postButton(firstHwnd, WIN32_WM_LBUTTONUP, 15, 25)
                    }
                    actions += {
                        check(firstCursor.setVisible(false).isSuccess())
                        verifyNext = { check(Win32WindowOperations.currentCursor() == hiddenHandle) }
                        postCursor(firstHwnd)
                    }
                    actions += {
                        first.close()
                        check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(32512)) {
                            "destroying the active transparent cursor did not restore the default arrow"
                        }
                        check(firstCursor.setIcon(CursorIcon.DEFAULT).isInvalid())
                        check(firstCursor.setVisible(true).isInvalid())
                        check(firstCursor.setPosition(PhysicalPosition(0, 0)).isInvalid())
                        verifyNext = {
                            check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(32513))
                        }
                        postCursor(secondHwnd)
                    }
                    actions += {
                        Win32WindowOperations.setCursor(previousCursor)
                        verifyNext = { check(Win32WindowOperations.currentCursor() == previousCursor) }
                    }
                }

                override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                    check(Thread.currentThread() === owner)
                    events += window to event
                }

                override fun onAboutToWait(host: ApplicationHost) {
                    val verification = verifyNext
                    if (verification != null) {
                        verifyNext = null
                        verification()
                    }
                    val action = actions.removeFirstOrNull()
                    if (action != null) {
                        action()
                        return
                    }
                    if (verifyNext == null) host.exit()
                }

                private fun select(hwnd: Long, cursor: CursorControl, icon: CursorIcon, resource: Int) {
                    actions += {
                        check(cursor.setIcon(icon).isSuccess()) { "setIcon($icon) failed" }
                        verifyNext = {
                            check(Win32WindowOperations.currentCursor() == Win32WindowOperations.systemCursor(resource)) {
                                "wrong native handle for $icon"
                            }
                        }
                        postCursor(hwnd)
                    }
                }
            },
        )
    } finally {
        try {
            Win32WindowOperations.setCursor(previousCursor)
        } finally {
            loop.close()
        }
    }
    loop.close()
    check(Win32WindowOperations.currentCursor() == previousCursor) { "the initial cursor was not restored" }
    check(events.count { it.first == first.id && it.second.isLost() } == 1) {
        "the first window must lose its surface once: $events"
    }
    check(events.count { it.first == second.id && it.second.isLost() } == 1) {
        "the second window must lose its surface once: $events"
    }
    println("PASS  ${EXPECTED_ICONS.size} system icons, independent visibility, hidden HWND $firstHwnd/$secondHwnd")
}

private fun createOwnedWindow(host: ApplicationHost, title: String): Window {
    val result = host.createWindow(
        WindowAttributes(
            title = title,
            size = LogicalSize(160.0, 120.0),
            visible = false,
        ),
    )
    return when (result) {
        is RequestResult.Success -> result.value
        is RequestResult.Failure -> error("hidden window creation failed for $title: ${result.error}")
    }
}

private fun Window.hwnd(): Long = (surface.current as NativeSurface.Win32).hwnd.raw

private fun postCursor(hwnd: Long) {
    val posted = PostMessageW(
        MemorySegment.ofAddress(hwnd),
        WIN32_WM_SETCURSOR,
        hwnd,
        WIN32_HTCLIENT.toLong(),
    )
    check(posted != 0) { "PostMessageW(WM_SETCURSOR) failed" }
}

private fun postButton(hwnd: Long, message: Int, x: Int, y: Int) {
    val lParam = (x.toLong() and 0xFFFFL) or ((y.toLong() and 0xFFFFL) shl 16)
    val posted = PostMessageW(MemorySegment.ofAddress(hwnd), message, 0L, lParam)
    check(posted != 0) { "PostMessageW(button) failed" }
}

private fun RequestResult<Unit>.isSuccess(): Boolean = this is RequestResult.Success

private fun RequestResult<Unit>.isUnsupported(): Boolean =
    this is RequestResult.Failure && error is RequestError.Unsupported

private fun RequestResult<Unit>.isInvalid(): Boolean =
    this is RequestResult.Failure && error is RequestError.Invalid

private fun WindowEvent.isLost(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Lost

private val EXPECTED_ICONS = listOf(
    CursorIcon.DEFAULT to 32512,
    CursorIcon.CROSSHAIR to 32515,
    CursorIcon.POINTER to 32649,
    CursorIcon.TEXT to 32513,
    CursorIcon.MOVE to 32646,
    CursorIcon.NOT_ALLOWED to 32648,
    CursorIcon.WAIT to 32514,
    CursorIcon.HELP to 32651,
    CursorIcon.RESIZE_VERTICAL to 32645,
    CursorIcon.RESIZE_HORIZONTAL to 32644,
    CursorIcon.RESIZE_DIAGONAL_NWSE to 32642,
    CursorIcon.RESIZE_DIAGONAL_NESW to 32643,
)
