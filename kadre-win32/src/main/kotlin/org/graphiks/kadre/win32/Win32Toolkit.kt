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
 * and video modes are read-only. Initial monitors are visible during `onStart`. Canonical QDC/GDI
 * identities correlate presence, retired generations receive fresh portable IDs, and consecutive
 * notifications are coalesced before one loop-thread sample. Final immutable snapshots are
 * published before `Added`, `Changed` and `Removed` delivery; coherent zero inventories are empty,
 * while clone, duplicate, missing or ambiguous reads fail closed. Unobserved ABA transitions and
 * physical unplug/replug are not hardware-certified. Keyboard events use scan codes for physical
 * positions and virtual
 * keys for system keys, track repeat and release held keys on focus loss. Logical keys come from
 * KFFI's active-layout `ToUnicodeEx` snapshot: printable characters, named keys and dead keys use
 * the portable `Key` vocabulary, modifier/toggle transitions and unmatched releases are `null`,
 * and releases reuse their press value. Dead-key composition remains owned by the text session.
 * Committed text arrives through a per-window TSF receiver, with deferred application writeback,
 * UTF-16 character handling and composition cancellation on focus loss or close; preedit text is
 * not emitted as committed text. Standard XInput gamepads are exposed through `GamepadSource` and
 * `Capability.GAMEPAD`: initial pads are visible during `onStart`, each `Connected` is followed by
 * the recognized button/axis snapshot, and detached native events wake the loop through a locked
 * FIFO. A full standard pad reports 16 buttons and 6 axes, without an invented `HOME` or name.
 * Trigger buttons use threshold 30; stick deadzones are 7849 and 8689. Observed reconnections
 * receive fresh portable IDs, while close drops undelivered events. Non-standard subtypes are
 * ignored and rumble is unsupported; physical hotplug and replacement between polls are not
 * hardware-certified. Pointer input covers movement, buttons, entry/leave,
 * multi-button drag capture and line/pixel scrolling. Cursor icons and visibility are independent
 * per window. Pointer lock combines foreground raw input with owner-scoped cursor confinement,
 * coalesced raw motion and focus/close restoration. Cursor positioning uses physical screen
 * coordinates and preserves the active clip. Exclusive fullscreen runs on KFFI's display-mode
 * lease and HWND presentation lease: a request resolves one current monitor and one enumerated
 * native mode from read-only samples, refuses unknown monitors and unavailable or ambiguous modes
 * before any capture, presents the owned HWND over the chosen monitor, and restores the opening
 * display mode, placement, frame styles, visibility and stacking on exit. A partial entry or exit
 * keeps every unrestored lease owned, and the event loop retries that cleanup before any new
 * fullscreen work. Creation with an exclusive request still requires a visible window, and a
 * direct borderless ↔ exclusive switch is refused. Routine automated coverage uses injected fakes
 * and read-only guards; real exclusive apply/restore on physical hardware is exercised by a
 * dedicated opt-in native scenario, so the routine suite never changes display modes.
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
            Capability.DISPLAY_HOTPLUG,
            Capability.KEYBOARD,
            Capability.POINTER,
            Capability.CURSOR_ICON,
            Capability.CURSOR_POSITION,
            Capability.POINTER_LOCK,
            Capability.GAMEPAD,
            Capability.EXCLUSIVE_FULLSCREEN,
        )
    }
}
