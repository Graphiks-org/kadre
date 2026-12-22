package org.graphiks.kadre.wayland

import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.wayland.managed.WaylandOutputState

/**
 * The display topology as Wayland reports it.
 *
 * Wayland output state is pushed, never queried: the snapshot a [Monitor] exposes is whatever the
 * last `wl_output.done` delivered, which is why every read goes through [WaylandMonitor.state]
 * rather than being cached here.
 */
internal class WaylandDisplays(
    private val bound: List<WaylandMonitor>,
) : DisplayTopology {
    override fun monitors(): List<Monitor> = bound

    override val primary: Monitor? get() = bound.firstOrNull()
}

internal class WaylandMonitor : Monitor {
    internal var state: WaylandOutputState? = null

    override var name: String? = null
        private set

    override val sizePx: PhysicalSize
        get() {
            val current = currentMode() ?: return PhysicalSize(0, 0)
            return current.size
        }

    override val scale: ScaleFactor
        get() = ScaleFactor((state?.scale ?: 1).toDouble())

    override fun videoModes(): List<VideoMode> =
        state?.modes?.map { VideoMode(PhysicalSize(it.width, it.height), it.refreshMillihertz) }
            ?: emptyList()

    override fun currentVideoMode(): VideoMode? = currentMode()

    internal fun accept(snapshot: WaylandOutputState) {
        state = snapshot
        name = snapshot.name
    }

    private fun currentMode(): VideoMode? {
        val snapshot = state ?: return null
        val index = snapshot.currentModeIndex
        // -1 is the documented "no current mode yet"; indexing with it would read the last entry.
        val mode = snapshot.modes.getOrNull(index) ?: return null
        return VideoMode(PhysicalSize(mode.width, mode.height), mode.refreshMillihertz)
    }
}
