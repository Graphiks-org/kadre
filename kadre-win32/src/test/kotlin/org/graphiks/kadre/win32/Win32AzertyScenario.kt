package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.Key
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.generated.CreateWindowExW
import org.graphiks.kffi.win32.generated.ClientToScreen
import org.graphiks.kffi.win32.generated.DestroyWindow
import org.graphiks.kffi.win32.generated.GetClientRect
import org.graphiks.kffi.win32.generated.GetForegroundWindow
import org.graphiks.kffi.win32.generated.GetKeyboardLayout
import org.graphiks.kffi.win32.generated.GetKeyState
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.GetSystemMetrics
import org.graphiks.kffi.win32.generated.GetWindowTextLengthW
import org.graphiks.kffi.win32.generated.GetWindowTextW
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.generated.IsWindowVisible
import org.graphiks.kffi.win32.generated.MapVirtualKeyExW
import org.graphiks.kffi.win32.generated.SendInput
import org.graphiks.kffi.win32.generated.SendMessageW
import org.graphiks.kffi.win32.generated.SetForegroundWindow
import org.graphiks.kffi.win32.generated.ShowWindow
import org.graphiks.kffi.win32.generated.init
import org.graphiks.kffi.win32.generated.tagRECT
import org.graphiks.kffi.win32.managed.Win32WindowRect

/**
 * Certifies AZERTY logical keys and committed text against a real Windows edit field witness.
 *
 * The scenario injects physical scan codes through SendInput while the owner thread layout is
 * fr-FR, so the system translates them exactly like a physical AZERTY keyboard. Every row is
 * typed once into the kadre window and once into a witness Edit control, and the committed text
 * must match the witness exactly, with no duplicated or lost letter. A held key must be released
 * on real focus loss, and a sentinel tap afterwards must commit exactly one letter. The scenario
 * refuses to run unless the owner thread layout is fr-FR, and it restores the initial foreground
 * window before exiting.
 *
 * Windows reports AltGr as right-alt plus a phantom left-control press, so the altgr row observes
 * one more press/release pair than it injects. Dead keys report a [Key.Dead] logical while the
 * composed character arrives as the following key's logical and as committed text.
 */
internal fun runAzertyLayoutScenario(): String {
    init()
    val initialForeground = GetForegroundWindow().address()
    check(initialForeground != 0L && IsWindow(MemorySegment.ofAddress(initialForeground)) != 0) {
        "the azerty scenario requires a live initial foreground window"
    }
    val loop: EventLoop = Win32Toolkit().createEventLoop(EventLoopConfig())
    val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "kadre-win32-azerty-watchdog").apply { isDaemon = true }
    }
    watchdog.schedule({ loop.close() }, WATCHDOG_SECONDS, TimeUnit.SECONDS)
    var failure: Throwable? = null
    var summary = ""
    try {
        val application = AzertyApplication()
        loop.runBlocking(application)
        check(application.isFinished) { "the azerty scenario did not complete" }
        summary = application.summary()
    } catch (error: Throwable) {
        failure = error
    }
    try {
        watchdog.shutdownNow()
    } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
    }
    try {
        loop.close()
    } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
    }
    try {
        releaseHeldModifiers()
    } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
    }
    try {
        restoreForeground(initialForeground)
        println("PROOF  foreground-restored=hwnd=$initialForeground")
    } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
    }
    failure?.let { throw it }
    return summary
}

private class AzertyApplication : Application {
    private lateinit var host: ApplicationHost
    private val steps = ArrayDeque<() -> Unit>()
    private val events = mutableListOf<WindowEvent>()
    private lateinit var window: Window
    private var hwnd: Long = 0L
    private var witness: Long = 0L
    private var finished = false
    private val proofLines = mutableListOf<String>()
    private val rows = azertyRows()
    private var rowIndex = 0
    private var currentRow = ""
    private val textBuffer = StringBuilder()
    private val pressLogicals = mutableListOf<Key?>()
    private var pressCount = 0
    private var releaseCount = 0
    private val kadreRowTexts = mutableMapOf<String, String>()
    private val witnessRowTexts = mutableMapOf<String, String>()
    private var heldPhysical: PhysicalKey? = null
    private var focusLossSeen = false
    private var heldReleaseSeen = false

    override fun onStart(host: ApplicationHost) {
        this.host = host
        host.controlFlow = ControlFlow.Poll
        val hkl = GetKeyboardLayout(0).address()
        check(hkl and 0xFFFFL == FR_FR_LANGID) {
            "the azerty scenario requires the fr-FR session layout on the owner thread, " +
                "got HKL 0x${hkl.toString(16)}; switch the session default input method to fr-FR first"
        }
        proof("layout", "hkl=0x${hkl.toString(16)} lang=fr-FR")
        check(GetKeyState(VK_LSHIFT) >= 0 && GetKeyState(VK_RMENU) >= 0) {
            "a shift or AltGr modifier is already held at scenario start"
        }
        window = createAzertyWindow(host, "kadre-win32-azerty")
        hwnd = (window.surface.current as NativeSurface.Win32).hwnd.raw
        checkNotNull(window.chrome).setPosition(LogicalPosition(80.0, 80.0)).requireSuccess()
        witness = createWitnessEdit()
        proof("witness-created", "hwnd=$witness visible=${IsWindowVisible(MemorySegment.ofAddress(witness))}")
        steps.addLast {
            checkNotNull(window.chrome).visible = true
            awaitForeground(hwnd, "foreground kadre HWND $hwnd", ::injectKadreRow)
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        check(window == this.window.id) { "azerty event routed to another window: $window" }
        events += event
        if (event is WindowEvent.Focused && !event.focused) focusLossSeen = true
        if (currentRow.isEmpty()) return
        when (event) {
            is WindowEvent.Text -> textBuffer.append(event.text)
            is WindowEvent.Key -> {
                if (event.state == ButtonState.PRESSED) {
                    pressCount++
                    pressLogicals += event.logical
                    if (heldPhysical == null && currentRow == HOLD_ROW) heldPhysical = event.physical
                } else {
                    releaseCount++
                    if (currentRow == HOLD_ROW && event.physical == heldPhysical) heldReleaseSeen = true
                }
            }
            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) {
            host.exit()
            return
        }
        val step = steps.removeFirstOrNull()
            ?: throw IllegalStateException("the azerty scenario has no pending action")
        step()
    }

    val isFinished: Boolean get() = finished

    fun summary(): String = proofLines.joinToString(" | ")

    private fun proof(label: String, detail: String) {
        val line = "$label=$detail"
        proofLines += line
        println("PROOF  $line")
    }

    private fun activateKadre(next: () -> Unit) {
        checkNotNull(window.chrome).visible = true
        awaitForeground(hwnd, "foreground kadre HWND $hwnd", next)
    }

    private fun activateWitness(next: () -> Unit) {
        awaitForeground(witness, "foreground witness HWND $witness", next)
    }

    /**
     * Activates a window the way a user would: a real injected click on its client area grants the
     * process the last-input-event right and focuses the window, then SetForegroundWindow retries
     * cover the remaining foreground-lock cases. Retries run on every poll turn because the
     * Windows foreground lock expires between user inputs.
     */
    private fun awaitForeground(target: Long, description: String, next: () -> Unit) {
        val handle = MemorySegment.ofAddress(target)
        ShowWindow(handle, SW_MINIMIZE)
        ShowWindow(handle, SW_RESTORE)
        clickWindow(target)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ACTIVATION_SECONDS)
        lateinit var poll: () -> Unit
        poll = {
            SetForegroundWindow(handle)
            if (GetForegroundWindow().address() == target) {
                next()
            } else if (System.nanoTime() >= deadline) {
                throw IllegalStateException(
                    "timed out waiting for $description" +
                        " (foreground=${GetForegroundWindow().address()}, " +
                        "targetValid=${IsWindow(handle)}, targetVisible=${IsWindowVisible(handle)})",
                )
            } else {
                steps.addFirst(poll)
            }
        }
        steps.addLast(poll)
    }

    private fun injectKadreRow() {
        if (rowIndex >= rows.size) {
            currentRow = ""
            rowIndex = 0
            steps.addLast { activateWitness(::injectWitnessRow) }
            return
        }
        val row = rows[rowIndex]
        currentRow = row.name
        textBuffer.clear()
        pressLogicals.clear()
        pressCount = 0
        releaseCount = 0
        injectStrokes(row.strokes)
        await(
            "kadre row ${row.name} key delivery",
            { pressCount >= row.downCount },
            ::settleKadreRow,
        ) {
            " (presses=$pressCount/${row.downCount} events=${events.takeLast(4)})"
        }
    }

    private fun settleKadreRow() {
        steps.addLast(::verifyKadreRow)
    }

    private fun verifyKadreRow() {
        val row = rows[rowIndex]
        val text = textBuffer.toString()
        kadreRowTexts[row.name] = text
        val logicals = pressLogicals.filterIsInstance<Key.Character>().map { it.value }.joinToString("")
        proof(
            "kadre-row-${row.name}",
            "text=${text.escape()} logicals=${logicals.escape()} presses=$pressCount releases=$releaseCount",
        )
        check(releaseCount >= row.downCount) {
            "row ${row.name} lost releases: $releaseCount < ${row.downCount}"
        }
        if (row.expectedText != null) {
            check(text == row.expectedText) {
                "row ${row.name} committed text differs: ${text.escape()} != ${row.expectedText.escape()}"
            }
        }
        if (row.expectedLogicals != null) {
            check(logicals == row.expectedLogicals) {
                "row ${row.name} logical keys differ: ${logicals.escape()} != ${row.expectedLogicals.escape()}"
            }
        }
        rowIndex++
        currentRow = ""
        steps.addLast(::injectKadreRow)
    }

    private fun injectWitnessRow() {
        if (rowIndex >= rows.size) {
            currentRow = ""
            steps.addLast(::compareRows)
            return
        }
        val row = rows[rowIndex]
        currentRow = ""
        clearWitness()
        injectStrokes(row.strokes)
        val minimum = row.expectedText?.length ?: 1
        await(
            "witness row ${row.name} text",
            { GetWindowTextLengthW(MemorySegment.ofAddress(witness)) >= minimum },
            ::verifyWitnessRow,
        ) {
            " (length=${GetWindowTextLengthW(MemorySegment.ofAddress(witness))}/$minimum)"
        }
    }

    private fun verifyWitnessRow() {
        val row = rows[rowIndex]
        val text = readWitnessText()
        witnessRowTexts[row.name] = text
        proof("witness-row-${row.name}", "text=${text.escape()}")
        if (row.expectedText != null) {
            check(text == row.expectedText) {
                "witness row ${row.name} is not AZERTY: ${text.escape()} != ${row.expectedText.escape()} " +
                    "(the session layout may not be fr-FR)"
            }
        }
        if (row.witnessMustContain != null) {
            check(text.contains(row.witnessMustContain)) {
                "witness row ${row.name} lost ${row.witnessMustContain}: ${text.escape()}"
            }
        }
        rowIndex++
        steps.addLast(::injectWitnessRow)
    }

    private fun compareRows() {
        for (row in rows) {
            val kadre = kadreRowTexts.getValue(row.name)
            val witness = witnessRowTexts.getValue(row.name)
            check(kadre == witness) {
                "row ${row.name} kadre text ${kadre.escape()} differs from the Windows witness " +
                    "${witness.escape()}"
            }
        }
        proof("rows-match-witness", "rows=${rows.size} allEqual=true")
        steps.addLast { activateKadre(::injectHold) }
    }

    private fun injectHold() {
        currentRow = HOLD_ROW
        textBuffer.clear()
        pressLogicals.clear()
        pressCount = 0
        releaseCount = 0
        focusLossSeen = false
        heldReleaseSeen = false
        heldPhysical = null
        injectStrokes(listOf(Stroke(HOLD_SCAN, down = true)))
        await(
            "held key press delivery",
            { pressCount >= 1 },
            ::switchFocusWithHeldKey,
        ) {
            " (presses=$pressCount events=${events.takeLast(4)})"
        }
    }

    private fun switchFocusWithHeldKey() {
        check(heldPhysical != null) { "the held key press was not observed" }
        proof("held-key", "physical=$heldPhysical")
        activateWitness(::verifyFocusLossReleases)
    }

    private fun verifyFocusLossReleases() {
        await(
            "focus loss release delivery",
            { focusLossSeen && heldReleaseSeen },
            ::releaseHeldKey,
        ) {
            " (focusLoss=$focusLossSeen release=$heldReleaseSeen events=${events.takeLast(6)})"
        }
    }

    private fun releaseHeldKey() {
        proof("focus-loss-releases", "focused=false released=$heldPhysical")
        currentRow = ""
        injectStrokes(listOf(Stroke(HOLD_SCAN, down = false)))
        steps.addLast(::verifyNoStuckKey)
    }

    private fun verifyNoStuckKey() {
        val vk = MapVirtualKeyExW(HOLD_SCAN, MAPVK_VSC_TO_VK_EX, GetKeyboardLayout(0))
        val state = GetKeyState(vk)
        proof(
            "held-key-state-after-release",
            "vk=0x${vk.toString(16)} state=0x${state.toInt().toString(16)}",
        )
        check(state >= 0) { "the held key is still down after its release: state=$state" }
        steps.addLast { activateKadre(::injectSentinel) }
    }

    private fun injectSentinel() {
        currentRow = HOLD_ROW
        pressCount = 0
        releaseCount = 0
        textBuffer.clear()
        injectStrokes(listOf(Stroke(HOLD_SCAN, down = true), Stroke(HOLD_SCAN, down = false)))
        await(
            "sentinel tap delivery",
            { pressCount >= 1 && releaseCount >= 1 },
            ::finishScenario,
        ) {
            " (presses=$pressCount releases=$releaseCount)"
        }
    }

    private fun finishScenario() {
        val text = textBuffer.toString()
        proof("sentinel-tap", "text=${text.escape()} presses=$pressCount releases=$releaseCount")
        check(text == SENTINEL_TEXT) {
            "the sentinel tap after focus loss committed ${text.escape()} instead of " +
                "${SENTINEL_TEXT.escape()}: a key stayed stuck or a letter was duplicated"
        }
        check(pressCount == 1 && releaseCount == 1) {
            "the sentinel tap produced $pressCount presses and $releaseCount releases"
        }
        currentRow = ""
        val witnessHandle = MemorySegment.ofAddress(witness)
        check(DestroyWindow(witnessHandle) != 0) { "DestroyWindow(witness) failed: ${GetLastError()}" }
        proof("witness-destroyed", "hwnd=$witness")
        window.close()
        finished = true
        host.exit()
    }

    private fun createWitnessEdit(): Long = Arena.ofConfined().use { arena ->
        val handle = CreateWindowExW(
            0,
            utf16z(arena, "Edit"),
            MemorySegment.NULL,
            WS_OVERLAPPEDWINDOW or WS_VISIBLE or ES_MULTILINE,
            520,
            80,
            420,
            300,
            MemorySegment.NULL,
            MemorySegment.NULL,
            MemorySegment.NULL,
            MemorySegment.NULL,
        )
        check(handle.address() != 0L) { "CreateWindowExW(Edit) failed: ${GetLastError()}" }
        handle.address()
    }

    private fun clearWitness() {
        Arena.ofConfined().use { arena ->
            val empty = utf16z(arena, "")
            val result = SendMessageW(MemorySegment.ofAddress(witness), WM_SETTEXT, 0L, empty.address())
            check(result == 1L) { "WM_SETTEXT clear failed: $result (${GetLastError()})" }
        }
        check(GetWindowTextLengthW(MemorySegment.ofAddress(witness)) == 0) {
            "the witness edit was not cleared"
        }
    }

    private fun readWitnessText(): String = Arena.ofConfined().use { arena ->
        val handle = MemorySegment.ofAddress(witness)
        val length = GetWindowTextLengthW(handle)
        val buffer = arena.allocate((length + 1) * 2L, 2)
        val copied = GetWindowTextW(handle, buffer, length + 1)
        check(copied == length) { "GetWindowTextW copied $copied chars, expected $length" }
        val chars = CharArray(length) { index -> buffer.get(ValueLayout.JAVA_CHAR, index * 2L) }
        String(chars)
    }

    private fun await(
        description: String,
        condition: () -> Boolean,
        next: () -> Unit,
        diagnostics: () -> String = { "" },
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS)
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

private data class Stroke(val scan: Int, val extended: Boolean = false, val down: Boolean = true)

private data class AzertyRow(
    val name: String,
    val strokes: List<Stroke>,
    val downCount: Int,
    val expectedText: String?,
    val expectedLogicals: String?,
    val witnessMustContain: Char? = null,
)

private fun taps(scans: IntRange): List<Stroke> =
    scans.flatMap { scan -> listOf(Stroke(scan, down = true), Stroke(scan, down = false)) }

private fun taps(scans: List<Int>): List<Stroke> =
    scans.flatMap { scan -> listOf(Stroke(scan, down = true), Stroke(scan, down = false)) }

private fun azertyRows(): List<AzertyRow> = listOf(
    AzertyRow(
        name = "top-row",
        strokes = taps(0x10..0x19),
        downCount = 10,
        expectedText = "azertyuiop",
        expectedLogicals = "azertyuiop",
    ),
    AzertyRow(
        name = "home-row",
        strokes = taps(0x1E..0x27),
        downCount = 10,
        expectedText = "qsdfghjklm",
        expectedLogicals = "qsdfghjklm",
    ),
    AzertyRow(
        name = "shift-digits",
        strokes = listOf(Stroke(SHIFT_SCAN, down = true)) + taps(0x02..0x0B) +
            listOf(Stroke(SHIFT_SCAN, down = false)),
        downCount = 11,
        expectedText = "1234567890",
        expectedLogicals = "1234567890",
    ),
    AzertyRow(
        name = "altgr",
        strokes = listOf(Stroke(ALTGR_SCAN, extended = true, down = true)) +
            taps(listOf(0x12, 0x03, 0x08, 0x0B)) +
            listOf(Stroke(ALTGR_SCAN, extended = true, down = false)),
        downCount = 5,
        expectedText = null,
        expectedLogicals = null,
        witnessMustContain = '€',
    ),
    AzertyRow(
        name = "dead-circumflex",
        strokes = taps(listOf(DEAD_SCAN, 0x12)),
        downCount = 2,
        expectedText = "ê",
        expectedLogicals = "ê",
    ),
)

private fun injectStrokes(strokes: List<Stroke>) {
    Arena.ofConfined().use { arena ->
        val segment = arena.allocate(INPUT_BYTE_SIZE * strokes.size, 8)
        strokes.forEachIndexed { index, stroke ->
            val base = index * INPUT_BYTE_SIZE
            var flags = KEYEVENTF_SCANCODE
            if (stroke.extended) flags = flags or KEYEVENTF_EXTENDEDKEY
            if (!stroke.down) flags = flags or KEYEVENTF_KEYUP
            segment.set(ValueLayout.JAVA_INT, base + INPUT_TYPE_OFFSET, INPUT_KEYBOARD)
            segment.set(ValueLayout.JAVA_SHORT, base + KEY_VK_OFFSET, 0.toShort())
            segment.set(ValueLayout.JAVA_SHORT, base + KEY_SCAN_OFFSET, stroke.scan.toShort())
            segment.set(ValueLayout.JAVA_INT, base + KEY_FLAGS_OFFSET, flags)
            segment.set(ValueLayout.JAVA_INT, base + KEY_TIME_OFFSET, 0)
            segment.set(ValueLayout.JAVA_LONG, base + KEY_EXTRA_OFFSET, 0L)
        }
        val sent = SendInput(strokes.size, segment, INPUT_BYTE_SIZE.toInt())
        check(sent == strokes.size) {
            "SendInput sent $sent/${strokes.size} strokes: ${GetLastError()}"
        }
    }
}

private fun createAzertyWindow(host: ApplicationHost, title: String): Window {
    val result = host.createWindow(
        WindowAttributes(
            title = title,
            size = LogicalSize(320.0, 240.0),
            visible = true,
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
        throw IllegalStateException("window request failed: $error")
    }
}

private fun utf16z(arena: Arena, value: String): MemorySegment {
    val bytes = value.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)
    return arena.allocateFrom(ValueLayout.JAVA_BYTE, *bytes)
}

private fun releaseHeldModifiers() {
    injectStrokes(
        listOf(
            Stroke(SHIFT_SCAN, down = false),
            Stroke(ALTGR_SCAN, extended = true, down = false),
        ),
    )
}

/** Clicks the center of a window's client area, the way a user would focus it. */
private fun clickWindow(hwnd: Long) {
    val client = clientScreenRect(hwnd)
    val desktop = desktopRect()
    val x = client.x + client.width / 2
    val y = client.y + client.height / 2
    val normalizedX = ((x - desktop.x) * 65535L / (desktop.width - 1)).toInt()
    val normalizedY = ((y - desktop.y) * 65535L / (desktop.height - 1)).toInt()
    Arena.ofConfined().use { arena ->
        val segment = arena.allocate(INPUT_BYTE_SIZE * 3, 8)
        setMouseInput(segment, 0, normalizedX, normalizedY, MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK)
        setMouseInput(segment, 1, normalizedX, normalizedY, MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK or MOUSEEVENTF_LEFTDOWN)
        setMouseInput(segment, 2, normalizedX, normalizedY, MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK or MOUSEEVENTF_LEFTUP)
        val sent = SendInput(3, segment, INPUT_BYTE_SIZE.toInt())
        check(sent == 3) { "click SendInput sent $sent/3 inputs: ${GetLastError()}" }
    }
}

private fun setMouseInput(segment: MemorySegment, index: Int, x: Int, y: Int, flags: Int) {
    val base = index * INPUT_BYTE_SIZE
    segment.set(ValueLayout.JAVA_INT, base + INPUT_TYPE_OFFSET, INPUT_MOUSE)
    segment.set(ValueLayout.JAVA_INT, base + MOUSE_DX_OFFSET, x)
    segment.set(ValueLayout.JAVA_INT, base + MOUSE_DY_OFFSET, y)
    segment.set(ValueLayout.JAVA_INT, base + MOUSE_DATA_OFFSET, 0)
    segment.set(ValueLayout.JAVA_INT, base + MOUSE_FLAGS_OFFSET, flags)
    segment.set(ValueLayout.JAVA_INT, base + MOUSE_TIME_OFFSET, 0)
    segment.set(ValueLayout.JAVA_LONG, base + MOUSE_EXTRA_OFFSET, 0L)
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

private fun restoreForeground(hwnd: Long) {
    val handle = MemorySegment.ofAddress(hwnd)
    check(IsWindow(handle) != 0) { "the initial foreground window no longer exists" }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
    while (GetForegroundWindow().address() != hwnd && System.nanoTime() < deadline) {
        SetForegroundWindow(handle)
        Thread.sleep(10L)
    }
    SetForegroundWindow(handle)
    check(GetForegroundWindow().address() == hwnd) {
        "the initial foreground window was not restored"
    }
}

private fun String.escape(): String = buildString {
    for (char in this@escape) {
        when (char) {
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char.code < 0x20 || char.code > 0x7E) {
                append("\\u${char.code.toString(16).padStart(4, '0')}")
            } else {
                append(char)
            }
        }
    }
}

private const val WATCHDOG_SECONDS: Long = 90L
private const val AWAIT_SECONDS: Long = 5L
private const val ACTIVATION_SECONDS: Long = 15L
private const val FR_FR_LANGID: Long = 0x040CL
private const val VK_LSHIFT: Int = 0xA0
private const val VK_RMENU: Int = 0xA5
private const val SHIFT_SCAN: Int = 0x2A
private const val ALTGR_SCAN: Int = 0x38
private const val DEAD_SCAN: Int = 0x1A
private const val HOLD_SCAN: Int = 0x1E
private const val HOLD_ROW: String = "hold"
private const val SENTINEL_TEXT: String = "q"
private const val MAPVK_VSC_TO_VK_EX: Int = 3
private const val WM_SETTEXT: Int = 0x000C
private const val WS_VISIBLE: Int = 0x10000000
private const val WS_OVERLAPPEDWINDOW: Int = 0x00CF0000
private const val ES_MULTILINE: Int = 0x0004
private const val SW_MINIMIZE: Int = 6
private const val SW_RESTORE: Int = 9
private const val INPUT_KEYBOARD: Int = 1
private const val INPUT_MOUSE: Int = 0
private const val KEYEVENTF_EXTENDEDKEY: Int = 0x0001
private const val KEYEVENTF_KEYUP: Int = 0x0002
private const val KEYEVENTF_SCANCODE: Int = 0x0008
private const val MOUSEEVENTF_MOVE: Int = 0x0001
private const val MOUSEEVENTF_LEFTDOWN: Int = 0x0002
private const val MOUSEEVENTF_LEFTUP: Int = 0x0004
private const val MOUSEEVENTF_VIRTUALDESK: Int = 0x4000
private const val MOUSEEVENTF_ABSOLUTE: Int = 0x8000
private const val SM_XVIRTUALSCREEN: Int = 76
private const val SM_YVIRTUALSCREEN: Int = 77
private const val SM_CXVIRTUALSCREEN: Int = 78
private const val SM_CYVIRTUALSCREEN: Int = 79
private const val INPUT_BYTE_SIZE: Long = 40L
private const val INPUT_TYPE_OFFSET: Long = 0L
private const val KEY_VK_OFFSET: Long = 8L
private const val KEY_SCAN_OFFSET: Long = 10L
private const val KEY_FLAGS_OFFSET: Long = 12L
private const val KEY_TIME_OFFSET: Long = 16L
private const val KEY_EXTRA_OFFSET: Long = 24L
private const val MOUSE_DX_OFFSET: Long = 8L
private const val MOUSE_DY_OFFSET: Long = 12L
private const val MOUSE_DATA_OFFSET: Long = 16L
private const val MOUSE_FLAGS_OFFSET: Long = 20L
private const val MOUSE_TIME_OFFSET: Long = 24L
private const val MOUSE_EXTRA_OFFSET: Long = 32L
