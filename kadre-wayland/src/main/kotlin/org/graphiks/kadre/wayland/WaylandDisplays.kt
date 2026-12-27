package org.graphiks.kadre.wayland

import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.wayland.managed.WaylandOutputMode
import org.graphiks.kffi.wayland.managed.WaylandOutputState

/**
 * One published display topology: an immutable list of monitors in bind order.
 *
 * Wayland output state is pushed, never queried: a monitor enters the topology at the first
 * `wl_output.done` that delivered its state, and every later publication is a new instance, so a
 * topology already handed out never changes under its reader.
 */
internal class WaylandDisplays(
    private val snapshots: List<Monitor>,
) : DisplayTopology {
    override fun monitors(): List<Monitor> = snapshots

    override val primary: Monitor? get() = snapshots.firstOrNull()
}

/** Builds the portable snapshot of one output state under the identity its binding was given. */
internal fun WaylandOutputState.toMonitorSnapshot(id: MonitorId): MonitorSnapshot {
    val videoModes = modes.map { VideoMode(PhysicalSize(it.width, it.height), it.refreshMillihertz) }
    // -1 is the documented "no current mode yet"; getOrNull keeps it from reading the last entry.
    val current = videoModes.getOrNull(currentModeIndex)
    return MonitorSnapshot(
        id = id,
        name = name,
        sizePx = current?.size ?: PhysicalSize(0, 0),
        scale = ScaleFactor(scale.toDouble()),
        modes = videoModes,
        currentMode = current,
    )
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
