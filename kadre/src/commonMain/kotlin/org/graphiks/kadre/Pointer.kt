package org.graphiks.kadre

/**
 * Pointer confinement.
 *
 * Present as a non-null capability only on platforms that can lock the pointer. Locking also enables
 * [DeviceEvent.RawPointerMotion]; on Wayland it needs the `relative-pointer` and
 * `pointer-constraints` protocols, on Windows `ClipCursor` plus raw input, on macOS an event tap.
 */
public interface PointerLock {
    public val isLocked: Boolean

    /**
     * Lock or unlock the pointer.
     *
     * On the web this requires a user gesture and reports [RequestError.Invalid] otherwise. On
     * Wayland a compositor may grant confinement without effects; that is reported as success.
     */
    public fun setLocked(locked: Boolean): RequestResult<Unit>
}

/** Pointer appearance and position. */
public interface CursorControl {
    /** Replace the cursor shape. Absent support reports [RequestError.Unsupported]. */
    public fun setIcon(icon: CursorIcon): RequestResult<Unit>

    /** Hide or show the cursor without releasing the pointer lock. */
    public fun setVisible(visible: Boolean): RequestResult<Unit>

    /** Warp the cursor. Unsupported on Wayland. */
    public fun setPosition(position: PhysicalPosition): RequestResult<Unit>
}

/** The cursor shapes a game realistically needs. Anything else stays platform-specific. */
public enum class CursorIcon {
    DEFAULT,
    CROSSHAIR,
    POINTER,
    TEXT,
    MOVE,
    NOT_ALLOWED,
    WAIT,
    HELP,
    RESIZE_VERTICAL,
    RESIZE_HORIZONTAL,
    RESIZE_DIAGONAL_NWSE,
    RESIZE_DIAGONAL_NESW,
    NONE,
}
