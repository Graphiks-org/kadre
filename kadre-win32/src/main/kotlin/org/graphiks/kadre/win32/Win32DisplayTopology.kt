package org.graphiks.kadre.win32

import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue
import org.graphiks.kffi.win32.managed.Win32DisplaySnapshotValue
import org.graphiks.kffi.win32.managed.Win32Displays

/** A freshly sampled Win32 topology whose public monitor handles retain their identity. */
internal class Win32DisplayTopology(
    private val read: () -> List<Win32DisplaySample> = ::readWin32Displays,
) : DisplayTopology {
    private var reading: List<Win32DisplaySample> = emptyList()
    private var cached: List<Win32Monitor> = emptyList()

    override fun monitors(): List<Monitor> = refreshed()

    override val primary: Monitor?
        get() = refreshed().firstOrNull { it.reading.primary }

    /** Return [monitor] only when this topology still produces that exact handle. */
    internal fun currentMonitor(monitor: Monitor): Win32Monitor? =
        refreshed().firstOrNull { it === monitor }

    private fun refreshed(): List<Win32Monitor> {
        val current = read()
        if (current == reading) return cached
        val previous = cached.associateBy { it.identity }
        cached = current.map { sample ->
            previous[sample.monitor]?.also { it.update(sample) } ?: Win32Monitor(this, sample)
        }
        reading = current
        return cached
    }
}

/** One monitor handle and the latest native reading associated with it. */
internal class Win32Monitor(
    private val owner: Win32DisplayTopology,
    sample: Win32DisplaySample,
) : Monitor {
    internal val identity: Long = sample.monitor

    internal var reading: Win32DisplaySample = sample
        private set

    override var name: String? = sample.deviceName
        private set

    override var sizePx: PhysicalSize = sample.sizePx
        private set

    override var scale: ScaleFactor = sample.scale
        private set

    override fun videoModes(): List<VideoMode> = try {
        currentReading()?.modes?.map(Win32NativeVideoMode::toVideoMode)?.distinct() ?: emptyList()
    } catch (_: RuntimeException) {
        emptyList()
    }

    override fun currentVideoMode(): VideoMode? = try {
        currentReading()?.current?.toVideoMode()
    } catch (_: RuntimeException) {
        null
    }

    /** Refresh and return this handle's reading, or null when it is stale or foreign. */
    internal fun currentReading(): Win32DisplaySample? = owner.currentMonitor(this)?.reading

    internal fun update(sample: Win32DisplaySample) {
        require(sample.monitor == identity) { "a Win32 monitor handle changed identity" }
        reading = sample
        name = sample.deviceName
        sizePx = sample.sizePx
        scale = sample.scale
    }
}

/** Copied display scalar values with structural equality and no borrowed native memory. */
internal data class Win32DisplaySample(
    val monitor: Long,
    val deviceName: String?,
    val primary: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val sizePx: PhysicalSize,
    val scale: ScaleFactor,
    val modes: List<Win32NativeVideoMode>,
    val current: Win32NativeVideoMode?,
) {
    internal companion object {
        fun from(snapshot: Win32DisplaySnapshotValue): Win32DisplaySample {
            val width = checkedExtent(snapshot.left, snapshot.right)
            val height = checkedExtent(snapshot.top, snapshot.bottom)
            return Win32DisplaySample(
                monitor = snapshot.monitor,
                deviceName = snapshot.deviceName,
                primary = snapshot.primary,
                left = snapshot.left,
                top = snapshot.top,
                right = snapshot.right,
                bottom = snapshot.bottom,
                sizePx = PhysicalSize(width, height),
                scale = ScaleFactor(snapshot.scale),
                modes = snapshot.modes.map(Win32NativeVideoMode::from),
                current = snapshot.current?.let(Win32NativeVideoMode::from),
            )
        }

        private fun checkedExtent(start: Int, end: Int): Int {
            val extent = end.toLong() - start.toLong()
            require(extent >= 0L && extent <= Int.MAX_VALUE.toLong()) {
                "the Win32 monitor rectangle has an invalid extent"
            }
            return extent.toInt()
        }
    }
}

/** One native mode identity; public mapping deliberately omits that identity. */
internal data class Win32NativeVideoMode(
    val key: Long,
    val width: Int,
    val height: Int,
    val hz: Int,
    val bits: Int,
) {
    internal fun toVideoMode(): VideoMode {
        require(width >= 0 && height >= 0) { "the Win32 video mode size must not be negative" }
        require(hz >= 0 && hz <= Int.MAX_VALUE / 1_000) {
            "the Win32 refresh rate is outside the millihertz range"
        }
        return VideoMode(PhysicalSize(width, height), hz * 1_000)
    }

    internal companion object {
        fun from(mode: Win32DisplayModeValue): Win32NativeVideoMode = Win32NativeVideoMode(
            key = mode.key,
            width = mode.width,
            height = mode.height,
            hz = mode.hz,
            bits = mode.bits,
        )
    }
}

internal fun readWin32Displays(): List<Win32DisplaySample> =
    Win32Displays.snapshot().map(Win32DisplaySample::from)
