package org.graphiks.kadre

/**
 * What happens to a window.
 *
 * A deliberately closed set for the game-oriented contract: geometry, lifecycle, focus, keyboard,
 * pointer. Text input is one event ([Text]) and not a subsystem, so a game never pays for an IME it
 * does not use; a desktop application opts into the richer text capability separately.
 */
public sealed interface WindowEvent {
    /** Logical size changed. [SurfaceEvent.Resized] carries the drawable size. */
    public data class Resized(
        public val sizeLogical: LogicalSize,
        public val scale: ScaleFactor,
    ) : WindowEvent

    /** The scale factor changed, possibly with the logical size unchanged. */
    public data class ScaleFactorChanged(
        public val scale: ScaleFactor,
        public val sizePx: PhysicalSize,
    ) : WindowEvent

    /** Surface creation, resize or loss. Consumed by whoever owns the swapchain. */
    public data class Surface(public val event: SurfaceEvent) : WindowEvent

    /**
     * The window may be drawn to now. Delivered per window under that window's [WindowId] and
     * coalesced to at most one per window per turn. On AppKit it is produced by
     * [Window.requestRedraw] rather than by native display or vsync callbacks; it requests a
     * callback, not presentation. On AppKit, a request pending on a window that is closed before the
     * next turn is discarded.
     */
    public data object RedrawRequested : WindowEvent

    /** The user asked to close the window. The window is not closed until [Window.close]. */
    public data object CloseRequested : WindowEvent

    public data class Focused(public val focused: Boolean) : WindowEvent

    /**
     * A key changed state.
     *
     * Physical identity is always present; [logical] is `null` when the layout cannot map it.
     * [repeat] is `true` when the platform reports auto-repeat rather than a new physical press.
     * Backends forward that information instead of synthesizing extra presses. A consumer with its
     * own repeat policy can filter flagged events; a platform that owns repeat, such as Wayland,
     * may still deliver them.
     */
    public data class Key(
        public val physical: PhysicalKey,
        public val logical: org.graphiks.kadre.Key?,
        public val state: ButtonState,
        public val repeat: Boolean,
        public val modifiers: Modifiers,
    ) : WindowEvent

    /** Composed text: the only correct way to read typed characters. */
    public data class Text(public val text: String) : WindowEvent

    public data class PointerButton(
        public val button: MouseButton,
        public val state: ButtonState,
        public val position: PhysicalPosition,
    ) : WindowEvent

    /** Pointer position in physical pixels, relative to the surface. */
    public data class PointerMoved(public val position: PhysicalPosition) : WindowEvent

    public data class PointerEntered(public val entered: Boolean) : WindowEvent

    public data class Scroll(
        public val delta: ScrollDelta,
        public val position: PhysicalPosition,
    ) : WindowEvent

    /** A finger touched, moved or left the surface. */
    public data class Touch(
        public val phase: TouchPhase,
        public val id: Long,
        public val position: PhysicalPosition,
    ) : WindowEvent
}

public enum class TouchPhase {
    STARTED, MOVED, ENDED, CANCELLED,
}

/**
 * Events not tied to a window.
 *
 * [RawPointerMotion] only arrives while the pointer is locked or when the consumer asked for raw
 * motion: it is the deltas a first-person camera integrates, not a cursor position.
 */
public sealed interface DeviceEvent {
    /**
     * Relative unaccelerated pointer motion, not a cursor position. Positive [dx] points right and
     * positive [dy] points down. A delivered value may coalesce several native events: [dx] and
     * [dy] are sums since the previous drain, not per-native-event or fixed-per-frame quantities.
     * Units are backend-native unaccelerated values; no portable physical-pixel/point conversion
     * or cross-backend magnitude equality is implied. On AppKit the lock has one process-wide
     * owner, so the stream carries no [WindowId]: it belongs to that owner rather than to
     * whichever window is under the cursor.
     */
    public data class RawPointerMotion(public val dx: Double, public val dy: Double) : DeviceEvent

    public data class GamepadConnected(public val id: GamepadId) : DeviceEvent

    public data class GamepadDisconnected(public val id: GamepadId) : DeviceEvent

    public data class GamepadButtonChanged(
        public val id: GamepadId,
        public val button: GamepadButton,
        public val state: ButtonState,
    ) : DeviceEvent

    /** Stick or trigger value in `-1.0..1.0` for sticks, `0.0..1.0` for triggers. */
    public data class GamepadAxisChanged(
        public val id: GamepadId,
        public val axis: GamepadAxis,
        public val value: Double,
    ) : DeviceEvent
}

/**
 * Display topology changes, delivered through [Application.onDeviceEvent].
 *
 * [Added] arrives when an output appears, [Removed] when it disappears (carrying the last known
 * state), and [Changed] when its portable fields — name, size, scale, modes — differ from the
 * previous snapshot. After any of these is delivered, [ApplicationHost.displays] returns the
 * current topology: the identifier of an [Added] or [Changed] is present, that of a [Removed]
 * is absent.
 */
public sealed interface DisplayEvent : DeviceEvent {
    public data class Added(public val monitor: MonitorSnapshot) : DisplayEvent

    public data class Removed(public val monitor: MonitorSnapshot) : DisplayEvent

    public data class Changed(public val monitor: MonitorSnapshot) : DisplayEvent
}
