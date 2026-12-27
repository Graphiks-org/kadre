package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.GamepadButton
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventType

/**
 * Host-level gamepad wiring tests: [AppKitHost.gamepads] reflects the manager the loop installs
 * (null when the macOS 13+ gate opened nothing), and the device drain preserves pointer-then-gamepad
 * order through the production composition. No native call happens anywhere.
 */
class AppKitHostGamepadTest {

    @Test
    fun gamepadsIsNullUntilTheLoopInstallsAManager() {
        val host = AppKitHost(onWakeUp = {}, pointerNative = FakeHostPointerNative())
        assertNull(host.gamepads())
        assertEquals(emptyList(), host.drainDeviceEvents())
    }

    @Test
    fun gamepadsReturnsTheInstalledManager() {
        val host = AppKitHost(onWakeUp = {}, pointerNative = FakeHostPointerNative())
        val manager = newManager(FakeGamepadOpener())
        host.gamepadSource = manager
        assertSame(manager, host.gamepads())
    }

    @Test
    fun drainDeviceEventsDeliversPointerEventsBeforeGamepadEvents() {
        // Pointer source: a real AppKitPointerLockManager driven through a fake native tap.
        val pointerNative = FakeHostPointerNative()
        val pointer = AppKitPointerLockManager(native = pointerNative, isMainThread = { true })
        val lock = pointer.forWindow(WindowId(1L))
        assertTrue(lock.setLocked(true) is RequestResult.Success)
        pointerNative.emit(CGEventType.kCGEventMouseMoved, dx = 7L, dy = -3L)

        // Gamepad source: a connected standard pad with one pending button press.
        val padId = fakeNativeId("pad-1")
        val opener = FakeGamepadOpener(initialGamepads = listOf(fullStandardFakePad(padId)))
        val gamepads = newManager(opener)
        gamepads.gamepads()
        gamepads.drain()
        opener.sessions[0].observations.getValue(padId).emit(
            AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true),
        )

        // The production composition drains pointer first, then gamepad, each source FIFO-intact.
        assertEquals(
            listOf(
                DeviceEvent.RawPointerMotion(7.0, -3.0),
                DeviceEvent.GamepadButtonChanged(GamepadId(1), GamepadButton.SOUTH, ButtonState.PRESSED),
            ),
            drainAppKitDeviceEvents(pointer, gamepads),
        )
        gamepads.close()
        pointer.close()
    }

    @Test
    fun hostDrainDeviceEventsIncludesTheInstalledManager() {
        val host = AppKitHost(onWakeUp = {}, pointerNative = FakeHostPointerNative())
        val padId = fakeNativeId("pad-1")
        val opener = FakeGamepadOpener(initialGamepads = listOf(fullStandardFakePad(padId)))
        val manager = newManager(opener)
        host.gamepadSource = manager

        val events = host.drainDeviceEvents()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        manager.close()
    }

    private fun newManager(opener: FakeGamepadOpener): AppKitGamepadManager = AppKitGamepadManager(
        opener = opener,
        onWakeUp = {},
        namesProvider = { STANDARD_GAMEPAD_NAMES },
        isLoopThread = { true },
    )
}

private class FakeHostPointerNative : AppKitPointerNative {
    private var handler: ((AppKitPointerNativeEvent) -> Unit)? = null

    override fun permissionGranted(): Boolean = true

    override fun setAssociation(associated: Boolean): CGError = CGError.kCGErrorSuccess

    override fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap {
        this.handler = handler
        return FakeHostPointerTap()
    }

    fun emit(type: CGEventType, dx: Long, dy: Long) {
        checkNotNull(handler) { "no event tap installed" }.invoke(AppKitPointerNativeEvent(type, dx, dy))
    }
}

private class FakeHostPointerTap : AppKitPointerTap {
    override fun reenable() = Unit

    override fun close() = Unit
}
