package org.graphiks.kadre

import kotlin.jvm.JvmInline

/** The windowing backend actually in use, resolved at runtime, not a compile-time choice. */
public enum class PlatformName {
    LINUX_X11,
    LINUX_WAYLAND,
    WINDOWS,
    MACOS,
    ANDROID,
    IOS,
    HEADLESS,
}

/**
 * Optional capabilities a [Toolkit] may provide.
 *
 * This enum exists for diagnostics and for tests that assert what a platform claims to support. It
 * is never a substitute for the API itself: the authoritative check is the presence of the
 * corresponding property on [Window], which is `null` when unsupported.
 */
public enum class Capability {
    /** [WindowChrome] is available: title, visibility, decorations, level. */
    WINDOW_CHROME,

    /** The window can be moved programmatically. False on Wayland. */
    WINDOW_POSITION,

    /** Server-side or client-side decorations can be toggled at runtime. */
    DECORATIONS,

    /** [DisplayTopology] is available. */
    DISPLAY_TOPOLOGY,

    /**
     * [DisplayEvent] topology changes are delivered through [Application.onDeviceEvent], every
     * reported [Monitor] has a non-null [Monitor.id], and [ApplicationHost.displays] returns a
     * fresh immutable topology after each event. Claimed only when all three hold.
     */
    DISPLAY_HOTPLUG,

    /**
     * [WindowEvent.Key] is delivered.
     *
     * Not universal, which is why it is claimed: a Wayland compositor can advertise no `wl_seat`,
     * and a backend whose event pump is not wired yet delivers nothing. Without this flag that
     * absence is indistinguishable from a keyboard nobody touched.
     */
    KEYBOARD,

    /** [WindowEvent.PointerMoved], [WindowEvent.PointerButton] and [WindowEvent.Scroll] are delivered. */
    POINTER,

    /** [FullscreenMode.Exclusive] can be honoured. */
    EXCLUSIVE_FULLSCREEN,

    /** [PointerLock] is available. */
    POINTER_LOCK,

    /** [CursorControl.setIcon] is available. */
    CURSOR_ICON,

    /** [CursorControl.setPosition] is available. */
    CURSOR_POSITION,

    /** The window can host a surface provided by the host application. */
    EXTERNAL_SURFACE,

    /** [GamepadSource] is available. */
    GAMEPAD,

    /** Touch input is delivered. */
    TOUCH,
}

/**
 * Opaque native pointer or handle, as an integer so that it survives every Kotlin target.
 *
 * The windowing layer never dereferences it. It is handed to the consumer, which passes it to its
 * rendering API; the consumer is responsible for converting it to whatever type that API expects
 * (a Panama `MemorySegment`, a `CPointer`, a `Long`).
 */
@JvmInline
public value class NativeAddress(public val raw: Long) {
    public companion object {
        public val NULL: NativeAddress = NativeAddress(0L)
    }
}
