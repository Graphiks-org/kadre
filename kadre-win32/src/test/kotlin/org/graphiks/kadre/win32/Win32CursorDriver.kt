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
import org.graphiks.kadre.Capability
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
import org.graphiks.kffi.win32.generated.GetClipCursor
import org.graphiks.kffi.win32.generated.GetCursorPos
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.generated.SetCursorPos
import org.graphiks.kffi.win32.generated.init
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowRect

/** Verifies cursor state and explicitly authorized reversible physical positioning. */
public fun main(args: Array<String>): Unit {
    val scenario = requireNotNull(args.singleOrNull()) {
        "expected one Win32 cursor scenario"
    }
    require(scenario == "cursor-state" || scenario == "cursor-position") {
        "expected cursor-state or cursor-position, got $scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 cursor scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 cursor scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    if (scenario == "cursor-position") {
        check(System.getenv("KADRE_WIN32_CURSOR_POSITION_NATIVE") == "1") {
            "real cursor positioning requires KADRE_WIN32_CURSOR_POSITION_NATIVE=1"
        }
    }
    val failure = try {
        when (scenario) {
            "cursor-state" -> verifyCursorScenario(::runCursorState)
            "cursor-position" -> verifyCursorScenario(::runCursorPosition)
            else -> error("unexpected Win32 cursor scenario: $scenario")
        }
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  $scenario completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyCursorScenario(scenario: (EventLoop) -> Unit) {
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
                scenario(loop)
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

private fun runCursorPosition(loop: EventLoop) {
    check(Win32Toolkit().supports(Capability.CURSOR_POSITION)) {
        "Win32 does not advertise cursor positioning"
    }
    init()
    val initialPosition = readCursorPosition()
    val initialClip = readCursorClip()
    var restoreNeeded = false
    var target: PhysicalPosition? = null
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    val window = createOwnedWindow(host, "kadre-win32-cursor-position")
                    val cursor = checkNotNull(window.cursor) { "the window has no cursor control" }
                    val lock = checkNotNull(window.pointerLock) { "the window has no pointer lock" }
                    check(!lock.isLocked) { "the reversible scenario must start unlocked" }
                    val next = reversibleTarget(initialPosition, initialClip)
                    target = next
                    restoreNeeded = true
                    check(cursor.setPosition(next).isSuccess()) {
                        "cursor positioning to $next failed"
                    }
                    check(readCursorPosition() == next) { "the requested cursor position was not read back" }
                    check(readCursorClip() == initialClip) { "cursor positioning changed the active clip" }
                    check(!lock.isLocked) { "cursor positioning changed the unlocked state" }
                    host.exit()
                }
            },
        )
    } finally {
        try {
            if (restoreNeeded) {
                check(SetCursorPos(initialPosition.x, initialPosition.y) != 0) {
                    "SetCursorPos restore failed: ${GetLastError()}"
                }
                check(readCursorPosition() == initialPosition) {
                    "the initial cursor position was not restored"
                }
            }
            check(readCursorClip() == initialClip) { "the initial cursor clip was not preserved" }
        } finally {
            loop.close()
        }
    }
    loop.close()
    val reached = checkNotNull(target) { "the cursor position scenario never ran" }
    check(readCursorPosition() == initialPosition) { "the initial cursor position is not restored at exit" }
    check(readCursorClip() == initialClip) { "the initial cursor clip is not preserved at exit" }
    println("PASS  reversible one-pixel cursor move $initialPosition -> $reached, restored $initialPosition")
}

private fun reversibleTarget(initial: PhysicalPosition, clip: Win32WindowRect): PhysicalPosition {
    check(clip.contains(initial)) { "the initial cursor $initial is outside the active clip $clip" }
    val deltas = listOf(1L to 0L, -1L to 0L, 0L to 1L, 0L to -1L)
    for ((dx, dy) in deltas) {
        val x = initial.x.toLong() + dx
        val y = initial.y.toLong() + dy
        if (x < Int.MIN_VALUE.toLong() || x > Int.MAX_VALUE.toLong() ||
            y < Int.MIN_VALUE.toLong() || y > Int.MAX_VALUE.toLong()
        ) continue
        val candidate = PhysicalPosition(x.toInt(), y.toInt())
        if (clip.contains(candidate)) return candidate
    }
    error("no reversible one-pixel cursor target exists inside $clip")
}

private fun Win32WindowRect.contains(position: PhysicalPosition): Boolean {
    if (width <= 0 || height <= 0) return false
    val right = x.toLong() + width.toLong()
    val bottom = y.toLong() + height.toLong()
    return position.x.toLong() >= x.toLong() && position.x.toLong() < right &&
        position.y.toLong() >= y.toLong() && position.y.toLong() < bottom
}

private fun readCursorPosition(): PhysicalPosition = Arena.ofConfined().use { arena ->
    val point = arena.allocate(8, 4)
    check(GetCursorPos(point) != 0) { "GetCursorPos failed: ${GetLastError()}" }
    PhysicalPosition(
        point.get(ValueLayout.JAVA_INT, 0),
        point.get(ValueLayout.JAVA_INT, 4),
    )
}

private fun readCursorClip(): Win32WindowRect = Arena.ofConfined().use { arena ->
    val rect = arena.allocate(16, 4)
    check(GetClipCursor(rect) != 0) { "GetClipCursor failed: ${GetLastError()}" }
    val left = rect.get(ValueLayout.JAVA_INT, 0).toLong()
    val top = rect.get(ValueLayout.JAVA_INT, 4).toLong()
    val right = rect.get(ValueLayout.JAVA_INT, 8).toLong()
    val bottom = rect.get(ValueLayout.JAVA_INT, 12).toLong()
    Win32WindowRect(
        left.toInt(),
        top.toInt(),
        Math.toIntExact(right - left),
        Math.toIntExact(bottom - top),
    )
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
