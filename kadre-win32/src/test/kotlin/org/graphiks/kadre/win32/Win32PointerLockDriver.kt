package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.ClientToScreen
import org.graphiks.kffi.win32.generated.ClipCursor
import org.graphiks.kffi.win32.generated.GetClientRect
import org.graphiks.kffi.win32.generated.GetClipCursor
import org.graphiks.kffi.win32.generated.GetCursorPos
import org.graphiks.kffi.win32.generated.GetForegroundWindow
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.GetRegisteredRawInputDevices
import org.graphiks.kffi.win32.generated.GetSystemMetrics
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.generated.IsWindowVisible
import org.graphiks.kffi.win32.generated.SendInput
import org.graphiks.kffi.win32.generated.SetCursorPos
import org.graphiks.kffi.win32.generated.SetForegroundWindow
import org.graphiks.kffi.win32.generated.ShowWindow
import org.graphiks.kffi.win32.generated.init
import org.graphiks.kffi.win32.generated.tagRAWINPUTDEVICE
import org.graphiks.kffi.win32.generated.tagRECT
import org.graphiks.kffi.win32.managed.Win32RawInputFlags
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowRect

/** Drives the explicitly authorized interactive pointer-lock scenarios and restores global state. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 pointer-lock scenario" }
    val scenario = args.single()
    check(scenario == "pointer-lock-state" || scenario == "pointer-lock-cursor-reposition") {
        "unknown Win32 pointer-lock scenario: $scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 pointer-lock scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 pointer-lock scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    check(System.getenv("KADRE_WIN32_POINTER_LOCK_INTERACTIVE") == "1") {
        "the interactive pointer-lock scenarios require explicit KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1 authorization"
    }
    if (scenario == "pointer-lock-cursor-reposition") {
        check(System.getenv("KADRE_WIN32_CURSOR_POSITION_NATIVE") == "1") {
            "the cursor-reposition-under-lock scenario moves the real cursor and requires " +
                "explicit KADRE_WIN32_CURSOR_POSITION_NATIVE=1 authorization"
        }
    }

    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val worker = Thread.currentThread()
    val previousHandler = worker.uncaughtExceptionHandler
    worker.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
        callbackFailures += error
    }
    var loop: EventLoop? = null
    var watchdog: ScheduledExecutorService? = null
    var initial: InteractiveInitialState? = null
    var failure: Throwable? = null
    var summary = ""
    fun record(error: Throwable) {
        val previous = failure
        failure = if (previous == null) error else {
            previous.addSuppressed(error)
            previous
        }
    }

    try {
        initial = captureInitialState()
        val toolkit = Win32Toolkit()
        check(toolkit.supports(Capability.POINTER_LOCK)) { "Win32 does not advertise pointer lock" }
        val createdLoop = toolkit.createEventLoop(EventLoopConfig())
        loop = createdLoop
        val createdWatchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "kadre-win32-pointer-lock-watchdog").apply { isDaemon = true }
        }
        watchdog = createdWatchdog
        createdWatchdog.schedule({ createdLoop.close() }, 45L, TimeUnit.SECONDS)
        summary = when (scenario) {
            "pointer-lock-state" -> runPointerLockScenario(createdLoop)
            else -> runCursorRepositionScenario(createdLoop)
        }
        check(callbackFailures.isEmpty()) { "native callback failures: $callbackFailures" }
    } catch (error: Throwable) {
        record(error)
    }
    try {
        watchdog?.shutdownNow()
    } catch (error: Throwable) {
        record(error)
    }
    try {
        loop?.close()
    } catch (error: Throwable) {
        record(error)
    }
    worker.uncaughtExceptionHandler = previousHandler
    val saved = initial
    if (saved != null) {
        try {
            restoreInitialState(saved)
        } catch (error: Throwable) {
            record(error)
        }
    }

    val finalFailure = failure
    val ok = finalFailure == null
    println("${if (ok) "PASS" else "FAIL"}  $scenario completed${finalFailure?.let { "  [$it]" } ?: ""}")
    if (ok) println("PASS  $summary")
    finalFailure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun runPointerLockScenario(loop: EventLoop): String {
    val application = PointerLockApplication()
    loop.runBlocking(application)
    check(application.finished) { "the pointer-lock scenario did not complete" }
    check(application.lossCount(application.first.id) == 1) { "the first window must lose its surface once" }
    check(application.lossCount(application.second.id) == 1) { "the second window must lose its surface once" }
    return "rawEvents=${application.rawEvents.size}, visible HWND ${application.firstHwnd}/${application.secondHwnd}"
}

/**
 * Certifies cursor repositioning while a pointer lock is active on real hardware: in-clip warps
 * read back exactly and keep the confinement clip and lock ownership, an out-of-clip warp is
 * refused before any native write, and raw motion stays owned afterwards.
 */
private fun runCursorRepositionScenario(loop: EventLoop): String {
    val application = CursorRepositionApplication()
    loop.runBlocking(application)
    check(application.isFinished) { "the cursor-reposition scenario did not complete" }
    return application.summary()
}

private class CursorRepositionApplication : Application {
    private lateinit var host: ApplicationHost
    private val steps = ArrayDeque<() -> Unit>()
    private val rawEvents = mutableListOf<DeviceEvent.RawPointerMotion>()
    private val rawLockStates = mutableListOf<Boolean>()
    private lateinit var window: Window
    private lateinit var lock: PointerLock
    private lateinit var cursor: CursorControl
    private var hwnd: Long = 0L
    private var finished = false
    private val proofLines = mutableListOf<String>()

    override fun onStart(host: ApplicationHost) {
        this.host = host
        host.controlFlow = ControlFlow.Poll
        check(Win32Toolkit().supports(Capability.CURSOR_POSITION)) {
            "Win32 does not advertise cursor positioning"
        }
        window = createInteractiveWindow(host, "kadre-win32-pointer-lock-reposition", visible = true)
        hwnd = window.hwnd()
        lock = checkNotNull(window.pointerLock) { "the window has no pointer lock" }
        cursor = checkNotNull(window.cursor) { "the window has no cursor control" }
        checkNotNull(window.chrome).setPosition(LogicalPosition(80.0, 80.0)).requireSuccess()
        steps.addLast(::activateWindow)
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        if (event !is DeviceEvent.RawPointerMotion) return
        rawEvents += event
        rawLockStates += lock.isLocked
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) {
            host.exit()
            return
        }
        val step = steps.removeFirstOrNull()
            ?: throw IllegalStateException("the cursor-reposition scenario has no pending action")
        step()
    }

    val isFinished: Boolean get() = finished

    fun summary(): String = proofLines.joinToString(" | ")

    private fun proof(label: String, detail: String) {
        val line = "$label=$detail"
        proofLines += line
        println("PROOF  $line")
    }

    private fun activateWindow() {
        activate(window, hwnd, ::lockAndReposition)
    }

    private fun lockAndReposition() {
        lock.setLocked(true).requireSuccess()
        check(lock.isLocked)
        verifyConfinement(hwnd)
        val clip = readClipRect()
        proof("locked-confinement", "clip=$clip")

        val client = clientScreenRect(hwnd)
        val center = PhysicalPosition(client.x + client.width / 2, client.y + client.height / 2)
        val first = cursor.setPosition(center)
        check(first is RequestResult.Success) { "an in-clip reposition under lock failed: $first" }
        check(readCursorPosition() == center) {
            "the reposition readback differs: ${readCursorPosition()} != $center"
        }
        check(readClipRect() == clip) { "the confinement clip changed during repositioning" }
        check(lock.isLocked) { "repositioning released the pointer lock" }
        proof("reposition-center-under-lock", "position=$center clipUnchanged=true")

        val corner = PhysicalPosition(client.x + 8, client.y + 8)
        val second = cursor.setPosition(corner)
        check(second is RequestResult.Success) { "a second in-clip reposition under lock failed: $second" }
        check(readCursorPosition() == corner) {
            "the second reposition readback differs: ${readCursorPosition()} != $corner"
        }
        check(readClipRect() == clip) { "the confinement clip changed during the second reposition" }
        check(lock.isLocked) { "the second reposition released the pointer lock" }
        proof("reposition-corner-under-lock", "position=$corner clipUnchanged=true")

        val desktop = desktopRect()
        val outside = PhysicalPosition(
            desktop.x + desktop.width - 4,
            desktop.y + desktop.height - 4,
        )
        check(!driverRectContains(clip, outside)) { "the out-of-clip probe target must be outside $clip" }
        val before = readCursorPosition()
        val refused = cursor.setPosition(outside)
        check(
            refused is RequestResult.Failure && refused.error is RequestError.Invalid,
        ) { "an out-of-clip reposition under lock was not refused as Invalid: $refused" }
        check(readCursorPosition() == before) { "a refused reposition moved the real cursor" }
        check(readClipRect() == clip) { "a refused reposition changed the confinement clip" }
        check(lock.isLocked) { "a refused reposition released the pointer lock" }
        proof("refused-out-of-clip-under-lock", refused.toString())

        rawEvents.clear()
        rawLockStates.clear()
        injectRelativeMotion(5, -4)
        await("raw motion after repositioning", { rawEvents.isNotEmpty() }, ::unlockAndFinish)
    }

    private fun unlockAndFinish() {
        check(rawLockStates.isNotEmpty() && rawLockStates.all { it }) {
            "raw motion arrived without lock ownership after repositioning: $rawLockStates"
        }
        proof("raw-motion-owned-after-reposition", "events=${rawEvents.size}")
        lock.setLocked(false).requireSuccess()
        check(!lock.isLocked)
        check(readClipRect() == desktopRect()) { "unlock did not restore the desktop clip" }
        proof("unlock-restored-desktop-clip", "clip=${readClipRect()}")
        window.close()
        finished = true
        host.exit()
    }

    private fun activate(window: Window, hwnd: Long, next: () -> Unit) {
        checkNotNull(window.chrome).visible = true
        val handle = MemorySegment.ofAddress(hwnd)
        ShowWindow(handle, SW_MINIMIZE)
        ShowWindow(handle, SW_RESTORE)
        await(
            "foreground HWND $hwnd",
            { GetForegroundWindow().address() == hwnd },
            next,
        ) {
            val foreground = GetForegroundWindow().address()
            " (foreground=$foreground, targetValid=${IsWindow(handle)}, " +
                "targetVisible=${IsWindowVisible(handle)})"
        }
    }

    private fun await(
        description: String,
        condition: () -> Boolean,
        next: () -> Unit,
        diagnostics: () -> String = { "" },
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        lateinit var poll: () -> Unit
        poll = {
            if (condition()) {
                next()
            } else if (System.nanoTime() >= deadline) {
                throw IllegalStateException("timed out waiting for $description${diagnostics()}")
            } else {
                steps.addFirst(poll)
            }
        }
        steps.addLast(poll)
    }
}

private class PointerLockApplication : Application {
    private lateinit var host: ApplicationHost
    private val steps = ArrayDeque<() -> Unit>()
    private val events = mutableListOf<Pair<WindowId, WindowEvent>>()
    val rawEvents = mutableListOf<DeviceEvent.RawPointerMotion>()
    private val rawLockStates = mutableListOf<Boolean>()
    private val pointerMoves = mutableListOf<WindowId>()

    lateinit var first: Window
        private set
    lateinit var second: Window
        private set
    var firstHwnd: Long = 0L
        private set
    var secondHwnd: Long = 0L
        private set
    var finished: Boolean = false
        private set

    private lateinit var firstLock: PointerLock
    private lateinit var secondLock: PointerLock
    private var rawCountAfterUnlock = 0
    private var noRawDeadline = 0L

    override fun onStart(host: ApplicationHost) {
        this.host = host
        host.controlFlow = ControlFlow.Poll
        first = createInteractiveWindow(host, "kadre-win32-pointer-lock-first", visible = true)
        second = createInteractiveWindow(host, "kadre-win32-pointer-lock-second", visible = false)
        firstHwnd = first.hwnd()
        secondHwnd = second.hwnd()
        firstLock = checkNotNull(first.pointerLock) { "the first window has no pointer lock" }
        secondLock = checkNotNull(second.pointerLock) { "the second window has no pointer lock" }
        checkNotNull(first.chrome).setPosition(LogicalPosition(80.0, 80.0)).requireSuccess()
        checkNotNull(second.chrome).setPosition(LogicalPosition(480.0, 80.0)).requireSuccess()
        steps.addLast(::activateFirst)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += window to event
        if (event is WindowEvent.PointerMoved) pointerMoves += window
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        if (event !is DeviceEvent.RawPointerMotion) return
        rawEvents += event
        rawLockStates += firstLock.isLocked
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) {
            host.exit()
            return
        }
        val step = steps.removeFirstOrNull()
            ?: throw IllegalStateException("the pointer-lock scenario has no pending action")
        step()
    }

    fun lossCount(id: WindowId): Int = events.count {
        it.first == id && it.second is WindowEvent.Surface &&
            (it.second as WindowEvent.Surface).event is SurfaceEvent.Lost
    }

    private fun activateFirst() {
        activate(first, firstHwnd, ::lockFirst)
    }

    private fun lockFirst() {
        rawEvents.clear()
        rawLockStates.clear()
        firstLock.setLocked(true).requireSuccess()
        check(firstLock.isLocked)
        verifyConfinement(firstHwnd)
        verifyRawTarget(firstHwnd)
        val contested = secondLock.setLocked(true)
        check(contested is RequestResult.Failure && contested.error is RequestError.Invalid) {
            "a second window stole the active pointer lock: $contested"
        }
        check(firstLock.isLocked && !secondLock.isLocked)
        secondLock.setLocked(false).requireSuccess()
        check(firstLock.isLocked)
        checkNotNull(first.chrome).setPosition(LogicalPosition(120.0, 120.0)).requireSuccess()
        verifyConfinement(firstHwnd)
        injectRelativeMotion(7, -3)
        injectRelativeMotion(-2, 5)
        await("raw pointer motion", { rawEvents.isNotEmpty() }, ::checkRawAndUnlock)
    }

    private fun checkRawAndUnlock() {
        check(rawEvents.any { it.dx != 0.0 || it.dy != 0.0 }) { "raw motion was zero: $rawEvents" }
        check(rawLockStates.size == rawEvents.size && rawLockStates.all { it }) {
            "raw motion arrived without ownership: $rawLockStates"
        }
        firstLock.setLocked(false).requireSuccess()
        check(!firstLock.isLocked)
        check(readClipRect() == desktopRect()) { "unlock did not restore the desktop clip" }

        rawCountAfterUnlock = rawEvents.size
        noRawDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300L)
        val moves = firstMoveCount()
        injectSentinelTowardCenter(firstHwnd)
        await("post-unlock pointer delivery", { firstMoveCount() > moves }, ::watchNoRawAfterUnlock)
    }

    private fun watchNoRawAfterUnlock() {
        check(rawEvents.size == rawCountAfterUnlock) { "raw motion arrived after unlock: $rawEvents" }
        if (System.nanoTime() < noRawDeadline) {
            steps.addLast(::watchNoRawAfterUnlock)
            return
        }
        relockFirst()
    }

    private fun relockFirst() {
        firstLock.setLocked(true).requireSuccess()
        check(firstLock.isLocked)
        verifyConfinement(firstHwnd)
        verifyRawTarget(firstHwnd)
        activate(second, secondHwnd, ::checkFocusLoss)
    }

    private fun checkFocusLoss() {
        check(!firstLock.isLocked) { "focus loss did not release the first window" }
        check(readClipRect() == desktopRect()) { "focus loss did not restore the desktop clip" }
        activate(first, firstHwnd, ::checkNoAutomaticRelock)
    }

    private fun checkNoAutomaticRelock() {
        check(!firstLock.isLocked) { "focus gain automatically relocked the first window" }
        firstLock.setLocked(true).requireSuccess()
        verifyConfinement(firstHwnd)
        verifyRawTarget(firstHwnd)
        first.close()
        check(!firstLock.isLocked)
        check(readClipRect() == desktopRect()) { "close did not restore the desktop clip" }
        finished = true
        host.exit()
    }

    private fun activate(window: Window, hwnd: Long, next: () -> Unit) {
        checkNotNull(window.chrome).visible = true
        val handle = MemorySegment.ofAddress(hwnd)
        ShowWindow(handle, SW_MINIMIZE)
        ShowWindow(handle, SW_RESTORE)
        await(
            "foreground HWND $hwnd",
            { GetForegroundWindow().address() == hwnd },
            next,
        ) {
            val foreground = GetForegroundWindow().address()
            " (foreground=$foreground, targetValid=${IsWindow(handle)}, " +
                "targetVisible=${IsWindowVisible(handle)})"
        }
    }

    private fun await(
        description: String,
        condition: () -> Boolean,
        next: () -> Unit,
        diagnostics: () -> String = { "" },
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        lateinit var poll: () -> Unit
        poll = {
            if (condition()) {
                next()
            } else if (System.nanoTime() >= deadline) {
                throw IllegalStateException("timed out waiting for $description${diagnostics()}")
            } else {
                steps.addFirst(poll)
            }
        }
        steps.addLast(poll)
    }

    private fun firstMoveCount(): Int = pointerMoves.count { it == first.id }
}

private fun createInteractiveWindow(
    host: ApplicationHost,
    title: String,
    visible: Boolean,
): Window {
    val result = host.createWindow(
        WindowAttributes(
            title = title,
            size = LogicalSize(320.0, 240.0),
            visible = visible,
            resizable = true,
        ),
    )
    return when (result) {
        is RequestResult.Success -> result.value
        is RequestResult.Failure -> error("visible window creation failed for $title: ${result.error}")
    }
}

private fun RequestResult<Unit>.requireSuccess() {
    if (this is RequestResult.Failure) {
        throw IllegalStateException("pointer-lock request failed: $error")
    }
}

private fun Window.hwnd(): Long = (surface.current as NativeSurface.Win32).hwnd.raw

/** Half-open rectangle containment, mirroring the cursor control's clip preflight. */
private fun driverRectContains(rect: Win32WindowRect, position: PhysicalPosition): Boolean {
    if (rect.width <= 0 || rect.height <= 0) return false
    val right = rect.x.toLong() + rect.width.toLong()
    val bottom = rect.y.toLong() + rect.height.toLong()
    return position.x.toLong() >= rect.x.toLong() && position.x.toLong() < right &&
        position.y.toLong() >= rect.y.toLong() && position.y.toLong() < bottom
}

private data class InteractiveInitialState(
    val foreground: Long,
    val cursorPosition: PhysicalPosition,
    val cursorHandle: Long,
    val clip: Win32WindowRect,
)

private fun captureInitialState(): InteractiveInitialState {
    init()
    val foreground = GetForegroundWindow().address()
    check(foreground != 0L && IsWindow(MemorySegment.ofAddress(foreground)) != 0) {
        "the interactive scenario requires a live initial foreground window"
    }
    val clip = readClipRect()
    check(clip == desktopRect()) { "the interactive scenario requires an initial desktop clip, got $clip" }
    check(readNativeRegistrations().isEmpty()) { "the child process must start without raw-input registration" }
    return InteractiveInitialState(
        foreground = foreground,
        cursorPosition = readCursorPosition(),
        cursorHandle = Win32WindowOperations.currentCursor(),
        clip = clip,
    )
}

private fun restoreInitialState(initial: InteractiveInitialState) {
    var failure: Throwable? = null
    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            val previous = failure
            failure = if (previous == null) error else {
                previous.addSuppressed(error)
                previous
            }
        }
    }
    attempt {
        writeClip(if (initial.clip == desktopRect()) null else initial.clip)
        check(readClipRect() == initial.clip) { "the initial clip was not restored" }
    }
    attempt {
        val position = initial.cursorPosition
        check(SetCursorPos(position.x, position.y) != 0) { "SetCursorPos restore failed: ${GetLastError()}" }
        check(readCursorPosition() == position) { "the initial cursor position was not restored" }
    }
    attempt {
        Win32WindowOperations.setCursor(initial.cursorHandle)
        check(Win32WindowOperations.currentCursor() == initial.cursorHandle) {
            "the initial cursor handle was not restored"
        }
    }
    attempt {
        val hwnd = MemorySegment.ofAddress(initial.foreground)
        check(IsWindow(hwnd) != 0) { "the initial foreground window no longer exists" }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
        while (GetForegroundWindow().address() != initial.foreground && System.nanoTime() < deadline) {
            SetForegroundWindow(hwnd)
            Thread.sleep(10L)
        }
        SetForegroundWindow(hwnd)
        check(GetForegroundWindow().address() == initial.foreground) {
            "the initial foreground window was not restored"
        }
    }
    failure?.let { throw it }
}

private fun verifyConfinement(hwnd: Long) {
    val expected = expectedConfinement(hwnd)
    check(expected != null) { "the test window has no visible client rectangle" }
    check(readClipRect() == expected) { "confinement readback differs: ${readClipRect()} != $expected" }
}

private fun expectedConfinement(hwnd: Long): Win32WindowRect? {
    val client = clientScreenRect(hwnd)
    val desktop = desktopRect()
    val left = maxOf(client.x, desktop.x)
    val top = maxOf(client.y, desktop.y)
    val right = minOf(client.x.toLong() + client.width, desktop.x.toLong() + desktop.width)
    val bottom = minOf(client.y.toLong() + client.height, desktop.y.toLong() + desktop.height)
    if (right <= left || bottom <= top) return null
    return Win32WindowRect(
        left,
        top,
        Math.toIntExact(right - left),
        Math.toIntExact(bottom - top),
    )
}

private fun clientScreenRect(hwnd: Long): Win32WindowRect = Arena.ofConfined().use { arena ->
    val handle = MemorySegment.ofAddress(hwnd)
    val client = arena.allocate(16, 4)
    check(GetClientRect(handle, client) != 0) { "GetClientRect failed: ${GetLastError()}" }
    val rect = decodeRect(client)
    val point = arena.allocate(8, 4)
    point.set(ValueLayout.JAVA_INT, 0, 0)
    point.set(ValueLayout.JAVA_INT, 4, 0)
    check(ClientToScreen(handle, point) != 0) { "ClientToScreen failed: ${GetLastError()}" }
    Win32WindowRect(
        point.get(ValueLayout.JAVA_INT, 0),
        point.get(ValueLayout.JAVA_INT, 4),
        rect.width,
        rect.height,
    )
}

private fun readClipRect(): Win32WindowRect = Arena.ofConfined().use { arena ->
    val rect = arena.allocate(16, 4)
    check(GetClipCursor(rect) != 0) { "GetClipCursor failed: ${GetLastError()}" }
    decodeRect(rect)
}

private fun writeClip(rect: Win32WindowRect?) {
    val result = Arena.ofConfined().use { arena ->
        if (rect == null) {
            ClipCursor(MemorySegment.NULL)
        } else {
            val native = arena.allocate(16, 4)
            native.set(ValueLayout.JAVA_INT, 0, rect.x)
            native.set(ValueLayout.JAVA_INT, 4, rect.y)
            native.set(ValueLayout.JAVA_INT, 8, Math.addExact(rect.x, rect.width))
            native.set(ValueLayout.JAVA_INT, 12, Math.addExact(rect.y, rect.height))
            ClipCursor(native)
        }
    }
    check(result != 0) { "ClipCursor failed: ${GetLastError()}" }
}

private fun decodeRect(segment: MemorySegment): Win32WindowRect {
    val rect = tagRECT()
    val left = rect.left(segment)
    val top = rect.top(segment)
    return Win32WindowRect(
        left,
        top,
        Math.toIntExact(rect.right(segment).toLong() - left),
        Math.toIntExact(rect.bottom(segment).toLong() - top),
    )
}

private fun desktopRect(): Win32WindowRect = Win32WindowRect(
    GetSystemMetrics(SM_XVIRTUALSCREEN),
    GetSystemMetrics(SM_YVIRTUALSCREEN),
    GetSystemMetrics(SM_CXVIRTUALSCREEN),
    GetSystemMetrics(SM_CYVIRTUALSCREEN),
)

private fun readCursorPosition(): PhysicalPosition = Arena.ofConfined().use { arena ->
    val point = arena.allocate(8, 4)
    check(GetCursorPos(point) != 0) { "GetCursorPos failed: ${GetLastError()}" }
    PhysicalPosition(point.get(ValueLayout.JAVA_INT, 0), point.get(ValueLayout.JAVA_INT, 4))
}

private fun injectSentinelTowardCenter(hwnd: Long) {
    val client = clientScreenRect(hwnd)
    val cursor = readCursorPosition()
    val centerX = client.x + client.width / 2
    val centerY = client.y + client.height / 2
    val dx = when {
        cursor.x < centerX -> 2
        cursor.x > centerX -> -2
        else -> 0
    }
    val dy = when {
        cursor.y < centerY -> 2
        cursor.y > centerY -> -2
        else -> 0
    }
    injectRelativeMotion(if (dx == 0 && dy == 0) 1 else dx, if (dx == 0 && dy == 0) 1 else dy)
}

private fun injectRelativeMotion(dx: Int, dy: Int) {
    Arena.ofConfined().use { arena ->
        val input = arena.allocate(INPUT_BYTE_SIZE, 8)
        input.set(ValueLayout.JAVA_INT, INPUT_TYPE_OFFSET, INPUT_MOUSE)
        input.set(ValueLayout.JAVA_INT, MOUSE_DX_OFFSET, dx)
        input.set(ValueLayout.JAVA_INT, MOUSE_DY_OFFSET, dy)
        input.set(ValueLayout.JAVA_INT, MOUSE_FLAGS_OFFSET, MOUSEEVENTF_MOVE)
        check(SendInput(1, input, INPUT_BYTE_SIZE.toInt()) == 1) { "SendInput failed: ${GetLastError()}" }
    }
}

private data class NativeRegistration(
    val usagePage: Int,
    val usage: Int,
    val flags: Int,
    val hwnd: Long,
)

private fun verifyRawTarget(hwnd: Long) {
    val expected = NativeRegistration(
        usagePage = Win32RawInputFlags.USAGE_PAGE_GENERIC,
        usage = Win32RawInputFlags.USAGE_MOUSE,
        flags = 0,
        hwnd = hwnd,
    )
    check(readNativeRegistrations() == listOf(expected)) {
        "raw-input target readback differs: ${readNativeRegistrations()} != $expected"
    }
}

private fun readNativeRegistrations(): List<NativeRegistration> = Arena.ofConfined().use { arena ->
    val capacity = 8
    val buffer = tagRAWINPUTDEVICE.allocateArray(capacity.toLong(), arena)
    val countPointer = arena.allocate(ValueLayout.JAVA_INT)
    countPointer.set(ValueLayout.JAVA_INT, 0, capacity)
    val count = GetRegisteredRawInputDevices(buffer, countPointer, tagRAWINPUTDEVICE.byteSize.toInt())
    check(count >= 0) { "GetRegisteredRawInputDevices failed: ${GetLastError()}" }
    check(count <= capacity) { "unexpected native registration count: $count" }
    val device = tagRAWINPUTDEVICE()
    List(count) { index ->
        val slice = tagRAWINPUTDEVICE.asSlice(buffer, index.toLong())
        NativeRegistration(
            usagePage = device.usUsagePage(slice).toInt() and 0xFFFF,
            usage = device.usUsage(slice).toInt() and 0xFFFF,
            flags = device.dwFlags(slice),
            hwnd = device.hwndTarget(slice).address(),
        )
    }
}

private const val SW_MINIMIZE: Int = 6
private const val SW_RESTORE: Int = 9
private const val SM_XVIRTUALSCREEN: Int = 76
private const val SM_YVIRTUALSCREEN: Int = 77
private const val SM_CXVIRTUALSCREEN: Int = 78
private const val SM_CYVIRTUALSCREEN: Int = 79
private const val INPUT_MOUSE: Int = 0
private const val MOUSEEVENTF_MOVE: Int = 0x0001
private const val INPUT_BYTE_SIZE: Long = 40L
private const val INPUT_TYPE_OFFSET: Long = 0L
private const val MOUSE_DX_OFFSET: Long = 8L
private const val MOUSE_DY_OFFSET: Long = 12L
private const val MOUSE_FLAGS_OFFSET: Long = 20L
