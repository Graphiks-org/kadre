package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.graphiks.kffi.win32.generated.DispatchMessageW
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.MsgWaitForMultipleObjectsEx
import org.graphiks.kffi.win32.generated.PeekMessageW
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.generated.TranslateMessage
import org.graphiks.kffi.win32.managed.Win32ControlWindow
import org.graphiks.kffi.win32.managed.Win32Structs

/** Scalar copy of a control-window message; no native pointer escapes the callback. */
internal data class Win32NativeMessage(
    val hwnd: Long,
    val message: Int,
    val wParam: Long,
    val lParam: Long,
)

internal enum class Win32PumpResult {
    EVENTS,
    TIMEOUT,
    QUIT,
}

/**
 * Owner-thread Win32 message pump built only from typed KFFI bindings.
 *
 * A hidden control window receives cross-thread wake posts. [poll] first drains available messages,
 * then uses MsgWaitForMultipleObjectsEx when the queue is empty; it never uses Thread.sleep. The
 * control callback only copies scalars into the host queue. Keyboard packets are observed before
 * TranslateMessage; application code is dispatched later by Win32EventLoop, outside the WNDPROC
 * upcall.
 */
internal class Win32MessagePump private constructor(
    private val control: Win32ControlWindow,
    private val ownerThread: Thread,
    private val beforeTranslate: (Win32NativeMessage) -> Boolean,
) : AutoCloseable {
    private val lock = ReentrantLock()

    @Volatile
    private var closed: Boolean = false

    internal val hwnd: Long get() = control.hwnd

    internal companion object {
        fun open(
            ownerThread: Thread,
            onMessage: (Win32NativeMessage) -> Unit,
            beforeTranslate: (Win32NativeMessage) -> Boolean = { false },
        ): Win32MessagePump {
            check(Thread.currentThread() === ownerThread) {
                "a Win32 message pump must be opened on its owner thread"
            }
            val control = Win32ControlWindow.open { hwnd, message, wParam, lParam ->
                onMessage(Win32NativeMessage(hwnd, message, wParam, lParam))
                0L
            }
            return Win32MessagePump(control, ownerThread, beforeTranslate)
        }
    }

    /**
     * Drain one bounded batch, waiting only when the queue is initially empty.
     *
     * [timeoutMillis] is zero for Poll, -1 for Wait, or a non-negative finite timeout for WaitUntil.
     * MWMO_INPUTAVAILABLE closes the race between the initial drain and the native wait.
     */
    fun poll(timeoutMillis: Int): Win32PumpResult {
        checkOwner()
        check(!closed) { "this Win32 message pump has been closed" }
        require(timeoutMillis >= INFINITE) { "timeoutMillis must be -1 or nonnegative" }

        val initial = drainAvailable()
        if (initial != Win32PumpResult.TIMEOUT || timeoutMillis == 0) return initial

        val waitResult = MsgWaitForMultipleObjectsEx(
            0,
            MemorySegment.NULL,
            timeoutMillis,
            QS_ALLINPUT,
            MWMO_INPUTAVAILABLE,
        )
        return when (waitResult) {
            WAIT_OBJECT_0 -> {
                val afterWait = drainAvailable()
                // A sent message can wake the wait without leaving a queued MSG. It still ends
                // this turn so the owner can recompute a WaitUntil deadline.
                if (afterWait == Win32PumpResult.TIMEOUT) Win32PumpResult.EVENTS else afterWait
            }
            WAIT_TIMEOUT -> Win32PumpResult.TIMEOUT
            WAIT_FAILED -> throw IllegalStateException(
                "MsgWaitForMultipleObjectsEx failed with Win32 error ${GetLastError()}",
            )
            else -> throw IllegalStateException(
                "MsgWaitForMultipleObjectsEx returned unexpected status 0x${waitResult.toString(16)}",
            )
        }
    }

    /** Post the owner-command wake from any thread; close and posting are serialized. */
    fun wakeUp() {
        lock.withLock {
            if (!closed) {
                val posted = PostMessageW(
                    MemorySegment.ofAddress(control.hwnd),
                    Win32ControlWindow.COMMAND_MESSAGE,
                    0L,
                    0L,
                )
                check(posted != 0) { "PostMessageW failed with Win32 error ${GetLastError()}" }
            }
        }
    }

    /** Native destruction is owner-thread-only and idempotent. */
    override fun close() {
        checkOwner()
        val shouldClose = lock.withLock {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (shouldClose) control.close()
    }

    private fun drainAvailable(): Win32PumpResult {
        var dispatched = 0
        var quit = false
        Arena.ofConfined().use { arena ->
            val message = Win32Structs.msg.allocate(arena)
            while (dispatched < MAX_MESSAGES_PER_TURN && !quit) {
                if (PeekMessageW(message, MemorySegment.NULL, 0, 0, PM_REMOVE) == 0) break
                val messageType = Win32Structs.msg.getMessage(message)
                if (messageType == WM_QUIT) {
                    quit = true
                    break
                }
                var consumed = false
                if (isWin32KeyMessage(messageType)) {
                    // Keyboard snapshots and the TSF filter observe the packet before
                    // TranslateMessage changes the thread's translation state.
                    consumed = beforeTranslate(
                        Win32NativeMessage(
                            Win32Structs.msg.getHwnd(message),
                            messageType,
                            Win32Structs.msg.getWParam(message),
                            Win32Structs.msg.getLParam(message),
                        ),
                    )
                }
                if (!consumed) {
                    TranslateMessage(message)
                    DispatchMessageW(message)
                }
                dispatched++
            }
        }
        return when {
            quit -> Win32PumpResult.QUIT
            dispatched > 0 -> Win32PumpResult.EVENTS
            else -> Win32PumpResult.TIMEOUT
        }
    }

    private fun checkOwner() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 message-pump operations are confined to their creating thread"
        }
    }
}

private const val INFINITE: Int = -1
private const val PM_REMOVE: Int = 0x0001
private const val WM_QUIT: Int = 0x0012
private const val WAIT_OBJECT_0: Int = 0x0000
private const val WAIT_TIMEOUT: Int = 0x0102
private const val WAIT_FAILED: Int = -1
private const val MWMO_INPUTAVAILABLE: Int = 0x0004

// QS_ALLINPUT for the Windows 10 target: input through QS_POINTER, posted messages, timer,
// paint, hotkey and sent messages. The value is fixed by winuser.h, not guessed at runtime.
private const val QS_ALLINPUT: Int = 0x1CFF
private const val MAX_MESSAGES_PER_TURN: Int = 256
