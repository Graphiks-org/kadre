package org.graphiks.kadre.win32

import java.util.concurrent.atomic.AtomicInteger
import org.graphiks.kffi.win32.managed.Win32XInputCapabilitiesValue
import org.graphiks.kffi.win32.managed.Win32XInputEvent
import org.graphiks.kffi.win32.managed.Win32XInputGamepad
import org.graphiks.kffi.win32.managed.Win32XInputStateValue

internal const val FULL_WIN32_BUTTON_MASK: Int = 0xF3FF

internal fun fakeWin32State(
    packetNumber: Int = 1,
    buttons: Int = 0,
    leftTrigger: Int = 0,
    rightTrigger: Int = 0,
    thumbLX: Int = 0,
    thumbLY: Int = 0,
    thumbRX: Int = 0,
    thumbRY: Int = 0,
): Win32XInputStateValue = Win32XInputStateValue(
    packetNumber = packetNumber,
    buttons = buttons,
    leftTrigger = leftTrigger,
    rightTrigger = rightTrigger,
    thumbLX = thumbLX,
    thumbLY = thumbLY,
    thumbRX = thumbRX,
    thumbRY = thumbRY,
)

internal fun fakeWin32Capabilities(
    type: Int = 1,
    subType: Int = 1,
    buttons: Int = FULL_WIN32_BUTTON_MASK,
    leftTrigger: Int = 0xFF,
    rightTrigger: Int = 0xFF,
    thumbLX: Int = 0x7FFF,
    thumbLY: Int = 0x7FFF,
    thumbRX: Int = 0x7FFF,
    thumbRY: Int = 0x7FFF,
): Win32XInputCapabilitiesValue = Win32XInputCapabilitiesValue(
    type = type,
    subType = subType,
    flags = 0,
    buttons = buttons,
    leftTrigger = leftTrigger,
    rightTrigger = rightTrigger,
    thumbLX = thumbLX,
    thumbLY = thumbLY,
    thumbRX = thumbRX,
    thumbRY = thumbRY,
    vibrationLeft = 0xFFFF,
    vibrationRight = 0xFFFF,
)

internal fun fakeWin32Gamepad(
    identity: Long = 1L,
    slot: Int = 0,
    state: Win32XInputStateValue = fakeWin32State(),
    capabilities: Win32XInputCapabilitiesValue = fakeWin32Capabilities(),
): Win32XInputGamepad = Win32XInputGamepad(
    identity = identity,
    slot = slot,
    capabilities = capabilities,
    state = state,
)

/** Emits detached KFFI events synchronously or from a test worker, without native XInput calls. */
internal class FakeWin32GamepadMonitorOpener(
    private val initialGamepads: List<Win32XInputGamepad> = emptyList(),
    private val emitInitialSnapshot: Boolean = true,
    private val beforeReturn: () -> Unit = {},
) {
    @Volatile
    private var eventCallback: ((Win32XInputEvent) -> Unit)? = null

    @Volatile
    private var failureCallback: ((Throwable) -> Unit)? = null

    val monitor = FakeMonitor()

    @Volatile
    var openCalls: Int = 0
        private set

    val opener: Win32GamepadMonitorOpener = { onFailure, onEvent ->
        openCalls++
        failureCallback = onFailure
        eventCallback = onEvent
        beforeReturn()
        if (emitInitialSnapshot) onEvent(Win32XInputEvent.Snapshot(initialGamepads))
        monitor
    }

    fun emit(event: Win32XInputEvent) {
        checkNotNull(eventCallback) { "the fake monitor is not open" }.invoke(event)
    }

    fun fail(failure: Throwable) {
        checkNotNull(failureCallback) { "the fake monitor is not open" }.invoke(failure)
    }

    class FakeMonitor : AutoCloseable {
        val closeCalls = AtomicInteger()

        @Volatile
        var closeFailure: Throwable? = null

        @Volatile
        var onClose: () -> Unit = {}

        override fun close() {
            closeCalls.incrementAndGet()
            onClose()
            closeFailure?.let { throw it }
        }
    }
}
