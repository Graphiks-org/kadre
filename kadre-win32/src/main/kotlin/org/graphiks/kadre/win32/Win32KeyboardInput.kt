package org.graphiks.kadre.win32

import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.win32.managed.Win32KeyboardSnapshot

internal const val WIN32_WM_SETFOCUS: Int = 0x0007
internal const val WIN32_WM_KILLFOCUS: Int = 0x0008
internal const val WIN32_WM_KEYDOWN: Int = 0x0100
internal const val WIN32_WM_KEYUP: Int = 0x0101
internal const val WIN32_WM_SYSKEYDOWN: Int = 0x0104
internal const val WIN32_WM_SYSKEYUP: Int = 0x0105

internal fun isWin32KeyMessage(message: Int): Boolean = when (message) {
    WIN32_WM_KEYDOWN,
    WIN32_WM_KEYUP,
    WIN32_WM_SYSKEYDOWN,
    WIN32_WM_SYSKEYUP,
    -> true
    else -> false
}

/**
 * Keyboard and focus state for one window; all calls stay on its native owner thread.
 * A press stores its layout-translated logical value so the matching release and focus-loss
 * release describe the same key even when the current layout or modifiers have changed.
 */
internal class Win32KeyboardInput {
    private val pressed: MutableMap<Win32KeyIdentity, Win32PressedKey> = mutableMapOf()
    private var focused: Boolean? = null

    fun key(snapshot: Win32KeyboardSnapshot): WindowEvent.Key {
        val packet = snapshot.packet
        val identity = Win32KeyIdentity(packet.virtualKey, packet.scanCode, packet.extended)
        val physical = win32PhysicalKey(packet)
        val logical: Key?
        val repeat: Boolean
        if (packet.pressed) {
            logical = win32LogicalKey(snapshot, physical)
            val alreadyPressed = pressed.put(identity, Win32PressedKey(physical, logical)) != null
            repeat = alreadyPressed || packet.repeat
        } else {
            logical = pressed.remove(identity)?.logical
            repeat = false
        }
        return WindowEvent.Key(
            physical = physical,
            logical = logical,
            state = if (packet.pressed) ButtonState.PRESSED else ButtonState.RELEASED,
            repeat = repeat,
            modifiers = win32Modifiers(snapshot),
        )
    }

    /** Releases held keys before focus loss and coalesces duplicate native focus notifications. */
    fun onFocus(value: Boolean): List<WindowEvent> {
        if (focused == value) return emptyList()
        val events: List<WindowEvent> = if (value) emptyList() else releaseAll()
        focused = value
        return events + WindowEvent.Focused(value)
    }

    /** Releases every known key in press order and forgets it across a focus loss. */
    fun releaseAll(): List<WindowEvent.Key> {
        if (pressed.isEmpty()) return emptyList()
        val released = pressed.values.map { pressedKey ->
            WindowEvent.Key(
                physical = pressedKey.physical,
                logical = pressedKey.logical,
                state = ButtonState.RELEASED,
                repeat = false,
                modifiers = Modifiers.NONE,
            )
        }
        pressed.clear()
        return released
    }

    fun clear() {
        pressed.clear()
        focused = null
    }
}

private data class Win32PressedKey(
    val physical: PhysicalKey,
    val logical: Key?,
)

private data class Win32KeyIdentity(
    val virtualKey: Int,
    val scanCode: Int,
    val extended: Boolean,
)
