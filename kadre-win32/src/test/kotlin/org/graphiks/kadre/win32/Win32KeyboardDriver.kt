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
import org.graphiks.kadre.Key
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NamedKey
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.PostMessageW

/** Drives posted keyboard and focus messages, or real AZERTY input, through the owner-thread pump. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 keyboard scenario" }
    val scenario = args.single()
    check(scenario == "posted-input" || scenario == "azerty-layout") {
        "unknown Win32 keyboard scenario: $scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 keyboard scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 keyboard scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    if (scenario == "azerty-layout") {
        check(System.getenv("KADRE_WIN32_AZERTY_NATIVE") == "1") {
            "the azerty-layout scenario injects real keyboard input and requires explicit " +
                "KADRE_WIN32_AZERTY_NATIVE=1 authorization"
        }
    }
    val failure = try {
        when (scenario) {
            "posted-input" -> verifyPostedInput()
            else -> println("PASS  ${runAzertyLayoutScenario()}")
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

private fun verifyPostedInput() {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-keyboard-driver").apply { isDaemon = true }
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
                runPostedInput(loop)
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

private fun runPostedInput(loop: EventLoop) {
    val events = mutableListOf<WindowEvent>()
    lateinit var ownedWindow: Window
    var hwnd = 0L

    loop.runBlocking(
        object : Application {
            private lateinit var owner: Thread
            private var initialVerified = false
            private var focusLossVerified = false
            private var idleRounds = 0

            override fun onStart(host: ApplicationHost) {
                owner = Thread.currentThread()
                host.controlFlow = ControlFlow.Poll
                val result = host.createWindow(
                    WindowAttributes(
                        title = "kadre-win32-keyboard",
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
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x51, 0x1E) // VK_Q at A's physical position.
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x51, 0x1E, repeat = true)
                postKey(hwnd, WIN32_WM_KEYUP, 0x51, 0x1E, pressed = false, repeat = true)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x2D, 0x52, extended = true)
                postKey(hwnd, WIN32_WM_KEYUP, 0x2D, 0x52, extended = true, pressed = false)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x60, 0x52)
                postKey(hwnd, WIN32_WM_KEYUP, 0x60, 0x52, pressed = false)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0xB3, 0)
                postKey(hwnd, WIN32_WM_KEYUP, 0xB3, 0, pressed = false)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0xFF, 0x7F)
                postKey(hwnd, WIN32_WM_KEYUP, 0xFF, 0x7F, pressed = false)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x11, 0x1D)
                postKey(hwnd, WIN32_WM_KEYDOWN, 0x11, 0x1D, extended = true)
                postKey(hwnd, WIN32_WM_SYSKEYDOWN, 0x12, 0x38, altContext = true)
            }

            override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                check(Thread.currentThread() === owner)
                check(window == ownedWindow.id) { "keyboard event routed to another window: $window" }
                events += event
            }

            override fun onAboutToWait(host: ApplicationHost) {
                if (!initialVerified) {
                    if (events.filterIsInstance<WindowEvent.Key>().size >= EXPECTED_INITIAL.size) {
                        verifyInitialEvents(events)
                        post(hwnd, WIN32_WM_KILLFOCUS)
                        post(hwnd, WIN32_WM_KILLFOCUS)
                        initialVerified = true
                    }
                    return
                }
                if (!focusLossVerified) {
                    if (events.any { it == WindowEvent.Focused(false) }) {
                        verifyFocusLossEvents(events)
                        focusLossVerified = true
                    }
                    return
                }
                idleRounds++
                if (idleRounds >= 2) {
                    verifyFinalEvents(events)
                    host.exit()
                }
            }
        },
    )
    loop.close()
    loop.close()
    check(events.lastOrNull().isLost()) { "the final surface loss is missing: $events" }
    verifyFinalEvents(events)
    println("PASS  ${events.filterIsInstance<WindowEvent.Key>().size} key events, hidden HWND $hwnd")
}

private fun verifyInitialEvents(events: List<WindowEvent>) {
    check(events.firstOrNull().isCreated()) { "Created must be first: $events" }
    val keys = events.filterIsInstance<WindowEvent.Key>()
    check(keys.map(::KeyObservation) == EXPECTED_INITIAL) {
        "unexpected initial key delivery: ${keys.map(::KeyObservation)}"
    }
    check(events.filterIsInstance<WindowEvent.Text>().map { it.text } == listOf("q", "q", "0")) {
        "posted keys produced unexpected committed text: $events"
    }
}

private fun verifyFocusLossEvents(events: List<WindowEvent>) {
    val keys = events.filterIsInstance<WindowEvent.Key>()
    check(keys.size == EXPECTED_INITIAL.size + EXPECTED_RELEASES.size) {
        "unexpected key count at focus loss: ${keys.map(::KeyObservation)}"
    }
    check(keys.drop(EXPECTED_INITIAL.size).map(::KeyObservation) == EXPECTED_RELEASES) {
        "focus loss did not release held keys in press order: ${keys.map(::KeyObservation)}"
    }
    check(keys.drop(EXPECTED_INITIAL.size).all { it.modifiers == Modifiers.NONE && !it.repeat }) {
        "synthetic releases must not repeat or carry modifiers: $keys"
    }
}

private fun verifyFinalEvents(events: List<WindowEvent>) {
    check(
        events.filterIsInstance<WindowEvent.Focused>() == listOf(
            WindowEvent.Focused(true),
            WindowEvent.Focused(false),
        ),
    ) { "duplicate focus notifications were not coalesced: $events" }
    verifyFocusLossEvents(events)
}

private fun post(hwnd: Long, message: Int, wParam: Long = 0L, lParam: Long = 0L) {
    val posted = PostMessageW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
    check(posted != 0) { "PostMessageW(0x${message.toString(16)}) failed" }
}

private fun postKey(
    hwnd: Long,
    message: Int,
    virtualKey: Int,
    scanCode: Int,
    extended: Boolean = false,
    pressed: Boolean = true,
    repeat: Boolean = false,
    altContext: Boolean = false,
) {
    var lParam = 1L or ((scanCode.toLong() and 0xFF) shl 16)
    if (extended) lParam = lParam or 0x01000000L
    if (repeat) lParam = lParam or 0x40000000L
    if (altContext) lParam = lParam or 0x20000000L
    if (!pressed) lParam = lParam or 0x80000000L
    post(hwnd, message, virtualKey.toLong(), lParam)
}

private data class KeyObservation(
    val physical: PhysicalKey,
    val state: ButtonState,
    val repeat: Boolean,
    val logical: Key? = null,
) {
    constructor(event: WindowEvent.Key) : this(
        event.physical,
        event.state,
        event.repeat,
        event.logical,
    )
}

private fun named(
    scancode: Scancode,
    state: ButtonState,
    repeat: Boolean = false,
    logical: Key? = null,
) = KeyObservation(PhysicalKey.Named(scancode), state, repeat, logical)

private val EXPECTED_INITIAL = listOf(
    named(Scancode.A, ButtonState.PRESSED, logical = Key.Character('q')),
    named(Scancode.A, ButtonState.PRESSED, repeat = true, logical = Key.Character('q')),
    named(Scancode.A, ButtonState.RELEASED, logical = Key.Character('q')),
    named(
        Scancode.INSERT,
        ButtonState.PRESSED,
        logical = Key.Named(NamedKey.INSERT),
    ),
    named(
        Scancode.INSERT,
        ButtonState.RELEASED,
        logical = Key.Named(NamedKey.INSERT),
    ),
    named(Scancode.NUMPAD_0, ButtonState.PRESSED, logical = Key.Character('0')),
    named(Scancode.NUMPAD_0, ButtonState.RELEASED, logical = Key.Character('0')),
    named(Scancode.MEDIA_PLAY_PAUSE, ButtonState.PRESSED, logical = Key.Unidentified),
    named(Scancode.MEDIA_PLAY_PAUSE, ButtonState.RELEASED, logical = Key.Unidentified),
    KeyObservation(PhysicalKey.Native(0xFF), ButtonState.PRESSED, false, Key.Unidentified),
    KeyObservation(PhysicalKey.Native(0xFF), ButtonState.RELEASED, false, Key.Unidentified),
    named(Scancode.CONTROL_LEFT, ButtonState.PRESSED),
    named(Scancode.CONTROL_RIGHT, ButtonState.PRESSED),
    named(Scancode.ALT_LEFT, ButtonState.PRESSED),
)

private val EXPECTED_RELEASES = listOf(
    named(Scancode.CONTROL_LEFT, ButtonState.RELEASED),
    named(Scancode.CONTROL_RIGHT, ButtonState.RELEASED),
    named(Scancode.ALT_LEFT, ButtonState.RELEASED),
)

private fun WindowEvent?.isCreated(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Created

private fun WindowEvent?.isLost(): Boolean =
    this is WindowEvent.Surface && event is SurfaceEvent.Lost
