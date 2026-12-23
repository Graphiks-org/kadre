package org.graphiks.kadre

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

/** A physical display. Handles are stable for the lifetime of the [DisplayTopology] that produced them. */
public interface Monitor {
    /** Platform-provided name when there is one; `null` otherwise. */
    public val name: String?

    public val sizePx: PhysicalSize

    public val scale: ScaleFactor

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
     */
    public data class Exclusive(
        public val monitor: Monitor? = null,
        public val mode: VideoMode? = null,
    ) : FullscreenMode
}
