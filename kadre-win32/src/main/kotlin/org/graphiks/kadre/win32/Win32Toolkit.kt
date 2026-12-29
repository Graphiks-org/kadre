package org.graphiks.kadre.win32

import org.graphiks.kadre.Capability
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.PlatformName

/**
 * Win32 desktop toolkit.
 *
 * The toolkit owns the native message loop and the lifecycle of owned HWND surfaces. Window
 * chrome, positioning and runtime decorations are advertised. Manual borderless fullscreen uses
 * the current monitor bounds, preserves the HWND and surface, and restores placement, frame
 * styles, visibility and stacking; hidden and fixed-size windows are accepted. Display topology
 * and video modes are read-only. Keyboard events use scan codes for physical positions and virtual
 * keys for system keys, track repeat and release held keys on focus loss; logical keys remain null.
 * Committed text arrives through a per-window TSF receiver, with deferred application writeback,
 * UTF-16 character handling and composition cancellation on focus loss or close; preedit text is
 * not emitted as committed text. Pointer input covers movement, buttons, entry/leave,
 * multi-button drag capture and line/pixel scrolling. Cursor icons and visibility are independent
 * per window. Pointer lock combines foreground raw input with owner-scoped cursor confinement,
 * coalesced raw motion and focus/close restoration. Cursor positioning and exclusive fullscreen
 * remain unimplemented.
 */
public class Win32Toolkit : DesktopToolkit {
    override val platform: PlatformName get() = PlatformName.WINDOWS

    override fun supports(capability: Capability): Boolean = capability in SUPPORTED_CAPABILITIES

    override fun createEventLoop(config: EventLoopConfig): EventLoop {
        require(!config.anyThread) {
            "Win32 event loops are confined to their creating thread; EventLoopConfig.anyThread=true is unsupported"
        }
        return Win32EventLoop(ownerThread = Thread.currentThread())
    }

    private companion object {
        val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.WINDOW_CHROME,
            Capability.WINDOW_POSITION,
            Capability.DECORATIONS,
            Capability.DISPLAY_TOPOLOGY,
            Capability.KEYBOARD,
            Capability.POINTER,
            Capability.CURSOR_ICON,
            Capability.POINTER_LOCK,
        )
    }
}
