package org.graphiks.kadre

import kotlin.jvm.JvmInline

/** A display mode, as reported by [Monitor.videoModes]. */
public data class VideoMode(
    public val size: PhysicalSize,
    /**
     * Refresh rate in millihertz, to keep the value exact without floating point.
     * A value of `0` means that the platform did not report a refresh rate.
     */
    public val refreshRateMilliHertz: Int,
) {
    public val refreshRateHertz: Double get() = refreshRateMilliHertz / 1000.0
}

/**
 * Opaque stable identity of a monitor for its continuous presence.
 *
 * The identifier does not depend on the name, mode or scale: it survives state refreshes and
 * changes when the display is unplugged and plugged back in within the same session. Backends
 * that do not track display identity leave [Monitor.id] `null`.
 */
@JvmInline
public value class MonitorId(public val value: String)

/**
 * An immutable snapshot of one monitor at a point in time.
 *
 * Every field is captured at construction; later topology changes never mutate a published
 * snapshot. The modes list is defensively copied, so mutating a list the caller passed after
 * construction cannot change a snapshot already handed out. Equality and hash code cover every
 * portable field, which is what lets a backend compare two snapshots to decide whether a
 * [DisplayEvent.Changed] is due. [DisplayEvent] variants carry these snapshots so a consumer can
 * inspect the state that triggered the event without re-querying the backend.
 */
public class MonitorSnapshot(
    override val id: MonitorId,
    override val name: String?,
    override val sizePx: PhysicalSize,
    override val scale: ScaleFactor,
    modes: List<VideoMode>,
    currentMode: VideoMode?,
    override val bounds: LogicalBounds? = null,
) : Monitor {
    private val modes: List<VideoMode> = modes.toList()
    private val currentMode: VideoMode? = currentMode

    override fun videoModes(): List<VideoMode> = modes

    override fun currentVideoMode(): VideoMode? = currentMode

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MonitorSnapshot) return false
        return id == other.id &&
            name == other.name &&
            sizePx == other.sizePx &&
            scale == other.scale &&
            bounds == other.bounds &&
            modes == other.modes &&
            currentMode == other.currentMode
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + sizePx.hashCode()
        result = 31 * result + scale.hashCode()
        result = 31 * result + (bounds?.hashCode() ?: 0)
        result = 31 * result + modes.hashCode()
        result = 31 * result + (currentMode?.hashCode() ?: 0)
        return result
    }
}

/** A physical display. Handles are stable for the lifetime of the [DisplayTopology] that produced them. */
public interface Monitor {
    /**
     * Stable identity for the continuous presence of this display, `null` when the backend does
     * not track one. A backend claiming [Capability.DISPLAY_HOTPLUG] guarantees a non-null value
     * on every monitor it reports.
     */
    public val id: MonitorId? get() = null

    /** Platform-provided name when there is one; `null` otherwise. */
    public val name: String?

    public val sizePx: PhysicalSize

    public val scale: ScaleFactor

    /**
     * Full display bounds in the global, primary-relative, top-left logical point space that
     * [LogicalPosition] and [WindowChrome.setPosition] use.
     *
     * `null` when the backend cannot honestly provide that space; a consumer must not
     * substitute a fabricated origin such as `(0, 0)`. Backends that do not sample the complete
     * native display frame keep this default.
     */
    public val bounds: LogicalBounds? get() = null

    public fun videoModes(): List<VideoMode>

    public fun currentVideoMode(): VideoMode?
}

/**
 * The set of displays and their configuration.
 *
 * Optional because mobile and web have no meaningful display topology: `null` from
 * [ApplicationHost.displays] is the answer, and that is not an error.
 */
public interface DisplayTopology {
    public fun monitors(): List<Monitor>

    public val primary: Monitor?
}

/**
 * Fullscreen intent.
 *
 * [Borderless] changes only the window; [Exclusive] asks the platform for a specific mode on a
 * specific display, which is what most games want for latency and for refresh-rate control.
 */
public sealed interface FullscreenMode {
    /** Borderless fullscreen on the monitor the window currently occupies. */
    public data object Borderless : FullscreenMode

    /**
     * Exclusive or dedicated fullscreen on [monitor] (the current one when `null`), using [mode]
     * when the platform can be asked for one, or the current resolution when `null`.
     *
     * The request resolves to exactly one native display and one native mode identity before any
     * capture, and resolution only reads: it opens no lease and leaves the current mode untouched.
     * A [monitor] that is not one of the current displays is refused, and a [mode] is refused when
     * no native mode matches it or when several distinct native identities share its public value.
     * [VideoMode] deliberately omits the native identity, so choosing among identities that share a
     * size and refresh rate would set a mode the caller did not ask for; ambiguity is rejected
     * rather than resolved arbitrarily.
     *
     * AppKit honours this on macOS 26 and later only, where it reports
     * [Capability.EXCLUSIVE_FULLSCREEN]; earlier systems answer [RequestError.Unsupported].
     */
    public data class Exclusive(
        public val monitor: Monitor? = null,
        public val mode: VideoMode? = null,
    ) : FullscreenMode
}
