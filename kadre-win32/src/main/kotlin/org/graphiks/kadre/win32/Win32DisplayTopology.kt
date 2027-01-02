package org.graphiks.kadre.win32

import java.util.concurrent.atomic.AtomicLong
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kadre.PhysicalBounds
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.win32.managed.Win32DisplayIdentity
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue
import org.graphiks.kffi.win32.managed.Win32DisplaySnapshotValue
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32IdentifiedDisplaySnapshot

/**
 * Tracks observed Win32 monitor presences and publishes immutable topologies.
 *
 * The canonical QDC device-interface identity correlates one continuous presence; native handles
 * and mode keys never allocate a portable identity. A removal notification retires that presence
 * before the next sample. Reappearance allocates a fresh portable identity even when the canonical
 * path and every portable value are unchanged. Missing, non-canonical or duplicate identities fail
 * the read instead of guessing a mapping.
 */
internal class Win32DisplayTracker(
    private val allocateId: () -> MonitorId = {
        MonitorId("win32-display-${NEXT_IDENTITY.getAndIncrement()}")
    },
    private val read: () -> List<Win32DisplaySample> = ::readWin32Displays,
) {
    private data class Entry(
        val sample: Win32DisplaySample,
        val snapshot: MonitorSnapshot,
    )

    private var entries: List<Entry> = emptyList()
    private var published: Win32DisplayTopology = Win32DisplayTopology(emptyList(), null)
    private val retiredIdentities = mutableSetOf<String>()
    private var initialized: Boolean = false
    private var closed: Boolean = false

    /** Samples and publishes the initial baseline without producing application events. */
    internal fun initialize() {
        if (initialized || closed) return
        val samples = read()
        requireDistinctSamples(samples)
        val current = samples.map { sample ->
            Entry(sample, sample.toMonitorSnapshot(allocateId()))
        }
        entries = current
        published = publish(current)
        initialized = true
    }

    /** Returns the current immutable topology, sampling the initial baseline on first use. */
    internal fun topology(): Win32DisplayTopology {
        initialize()
        return published
    }

    /** Retires one canonical presence before the next sample, without publishing a partial topology. */
    internal fun retire(identity: String) {
        if (closed) return
        retiredIdentities += Win32DisplayIdentity.canonical(identity)
    }

    /**
     * Samples once and publishes before returning the net transitions against the last baseline.
     * A failed read or conversion leaves the previous entries and topology untouched. Retired
     * identities never reuse their former portable identity, including during a same-sample replug.
     */
    internal fun refresh(): List<DisplayEvent> {
        if (closed) return emptyList()
        initialize()
        if (closed) return emptyList()
        val previous = entries
        val samples = read()
        requireDistinctSamples(samples)
        val currentIdentities = samples.map(::requireIdentity)
        val previousByIdentity = previous.associateBy { requireIdentity(it.sample) }
        val retiredBeforeRead = retiredIdentities.toSet()
        val current = samples.map { sample ->
            val identity = requireIdentity(sample)
            val previousEntry = previousByIdentity[identity]
            val reuse = previousEntry != null && identity !in retiredBeforeRead
            val id = if (reuse) checkNotNull(previousEntry).snapshot.id else allocateId()
            val candidate = sample.toMonitorSnapshot(id)
            val snapshot = if (reuse) {
                checkNotNull(previousEntry).snapshot.takeIf { it == candidate } ?: candidate
            } else {
                candidate
            }
            Entry(sample, snapshot)
        }

        val missingIdentities = previous.map { requireIdentity(it.sample) }.toSet() - currentIdentities.toSet()
        retiredIdentities += missingIdentities
        retiredIdentities -= currentIdentities.toSet()
        if (current == previous) return emptyList()

        val events = transitions(previous, current)
        entries = current
        published = publish(current)
        return events
    }

    /** Resolves a portable identity only while its presence generation is current. */
    internal fun currentSample(monitor: Monitor): Win32DisplaySample? {
        val id = monitor.id ?: return null
        initialize()
        val entry = entries.firstOrNull { it.snapshot.id == id } ?: return null
        return entry.sample.takeIf { requireIdentity(it) !in retiredIdentities }
    }

    /** Current native samples in publication order, used by read-only fullscreen resolution. */
    internal fun currentSamples(): List<Win32DisplaySample> {
        initialize()
        return entries.map { it.sample }.filter { requireIdentity(it) !in retiredIdentities }
    }

    /** Stops future refreshes without synthesizing removals; idempotent. */
    internal fun close() {
        closed = true
    }

    private fun transitions(
        previous: List<Entry>,
        current: List<Entry>,
    ): List<DisplayEvent> {
        val previousById = previous.associateBy { it.snapshot.id }
        val currentIds = current.mapTo(HashSet()) { it.snapshot.id }
        val events = mutableListOf<DisplayEvent>()
        for (entry in current) {
            val before = previousById[entry.snapshot.id]
            when {
                before == null -> events += DisplayEvent.Added(entry.snapshot)
                before.snapshot != entry.snapshot -> events += DisplayEvent.Changed(entry.snapshot)
            }
        }
        for (entry in previous) {
            if (entry.snapshot.id !in currentIds) {
                events += DisplayEvent.Removed(entry.snapshot)
            }
        }
        return events
    }

    private fun publish(current: List<Entry>): Win32DisplayTopology = Win32DisplayTopology(
        current.map { it.snapshot },
        current.firstOrNull { it.sample.primary }?.snapshot,
    )

    private fun requireDistinctSamples(samples: List<Win32DisplaySample>) {
        val identities = samples.map(::requireIdentity)
        require(identities.distinct().size == samples.size) {
            "a Win32 display sample contains a duplicate canonical identity"
        }
        require(samples.map { it.monitor }.distinct().size == samples.size) {
            "a Win32 display sample contains a duplicate native monitor handle"
        }
    }

    private fun requireIdentity(sample: Win32DisplaySample): String {
        val identity = sample.identity
        require(!identity.isNullOrBlank()) { "a Win32 display sample requires a canonical identity" }
        val canonical = Win32DisplayIdentity.canonical(identity)
        require(canonical == identity) { "a Win32 display identity must already be canonical" }
        return canonical
    }

    private companion object {
        val NEXT_IDENTITY = AtomicLong(1L)
    }
}

/** One immutable published topology; later native samples never mutate this instance. */
internal class Win32DisplayTopology(
    monitors: List<MonitorSnapshot>,
    private val primaryMonitor: MonitorSnapshot?,
) : DisplayTopology {
    private val monitors: List<MonitorSnapshot> = java.util.List.copyOf(monitors)

    override fun monitors(): List<Monitor> = monitors

    override val primary: Monitor? get() = primaryMonitor
}

/** Captures every portable field, including modes, in one detached immutable snapshot. */
private fun Win32DisplaySample.toMonitorSnapshot(id: MonitorId): MonitorSnapshot = MonitorSnapshot(
    id = id,
    name = deviceName,
    sizePx = sizePx,
    scale = scale,
    bounds = bounds,
    boundsPx = boundsPx,
    modes = modes.map(Win32NativeVideoMode::toVideoMode).distinct(),
    currentMode = current?.toVideoMode(),
)

/** Copied display scalars; identity is null only for legacy plain reads used for native bounds. */
internal data class Win32DisplaySample(
    val monitor: Long,
    val identity: String?,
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
    val bounds: LogicalBounds? = null,
    val boundsPx: PhysicalBounds? = null,
) {
    internal companion object {
        fun from(snapshot: Win32DisplaySnapshotValue): Win32DisplaySample = fromValues(
            monitor = snapshot.monitor,
            identity = null,
            deviceName = snapshot.deviceName,
            primary = snapshot.primary,
            left = snapshot.left,
            top = snapshot.top,
            right = snapshot.right,
            bottom = snapshot.bottom,
            scale = snapshot.scale,
            modes = snapshot.modes,
            current = snapshot.current,
        )

        fun from(snapshot: Win32IdentifiedDisplaySnapshot): Win32DisplaySample = fromValues(
            monitor = snapshot.monitor,
            identity = snapshot.identity,
            deviceName = snapshot.deviceName,
            primary = snapshot.primary,
            left = snapshot.left,
            top = snapshot.top,
            right = snapshot.right,
            bottom = snapshot.bottom,
            scale = snapshot.scale,
            modes = snapshot.modes,
            current = snapshot.current,
        )

        private fun fromValues(
            monitor: Long,
            identity: String?,
            deviceName: String?,
            primary: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            scale: Double,
            modes: List<Win32DisplayModeValue>,
            current: Win32DisplayModeValue?,
        ): Win32DisplaySample {
            val width = checkedExtent(left, right)
            val height = checkedExtent(top, bottom)
            return Win32DisplaySample(
                monitor = monitor,
                identity = identity,
                deviceName = deviceName,
                primary = primary,
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                sizePx = PhysicalSize(width, height),
                scale = ScaleFactor(scale),
                modes = modes.map(Win32NativeVideoMode::from),
                current = current?.let(Win32NativeVideoMode::from),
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

/**
 * Computes global logical bounds only when one scale describes the whole topology.
 * Mixed-DPI samples keep null bounds because a primary-relative origin would otherwise be fabricated.
 */
internal fun List<Win32DisplaySample>.withWin32LogicalBounds(): List<Win32DisplaySample> {
    if (isEmpty()) return this
    forEach { sample ->
        require(sample.scale.value.isFinite() && sample.scale.value > 0.0) {
            "a Win32 display scale must be finite and positive"
        }
    }
    val primary = firstOrNull { it.primary } ?: return map { it.copy(bounds = null) }
    val scale = primary.scale.value
    if (any { it.scale.value != scale }) return map { it.copy(bounds = null) }
    return map { sample ->
        val origin = LogicalPosition(
            (sample.left.toLong() - primary.left.toLong()) / scale,
            (sample.top.toLong() - primary.top.toLong()) / scale,
        )
        val size = LogicalSize(
            sample.sizePx.width / scale,
            sample.sizePx.height / scale,
        )
        require(
            origin.x.isFinite() && origin.y.isFinite() &&
                size.width.isFinite() && size.height.isFinite(),
        ) { "the Win32 logical display bounds are not finite" }
        sample.copy(bounds = LogicalBounds(origin, size))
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
    Win32Displays.snapshotWithIdentities().map(Win32DisplaySample::from)
        .withWin32LogicalBounds()
        .withWin32PhysicalBounds()

/**
 * Computes global physical bounds in every topology from the exact native monitor rectangles.
 *
 * Unlike [withWin32LogicalBounds], the physical space needs no scale division: the Win32 virtual
 * screen is already physical pixels and globally coherent, even when scale factors differ between
 * displays, so mixed-DPI topologies are filled too. The origin stays primary-relative like the
 * logical pass (the primary display sits at (0, 0) in virtual-screen coordinates, so the
 * subtraction is a no-op there but keeps the contract formulation identical). A topology without
 * a primary display keeps null bounds rather than fabricating an origin.
 */
internal fun List<Win32DisplaySample>.withWin32PhysicalBounds(): List<Win32DisplaySample> {
    if (isEmpty()) return this
    val primary = firstOrNull { it.primary } ?: return map { it.copy(boundsPx = null) }
    return map { sample ->
        val originX = sample.left.toLong() - primary.left.toLong()
        val originY = sample.top.toLong() - primary.top.toLong()
        require(
            originX >= Int.MIN_VALUE.toLong() && originX <= Int.MAX_VALUE.toLong() &&
                originY >= Int.MIN_VALUE.toLong() && originY <= Int.MAX_VALUE.toLong(),
        ) { "the Win32 physical display origin is outside the integer range" }
        sample.copy(
            boundsPx = PhysicalBounds(
                origin = PhysicalPosition(originX.toInt(), originY.toInt()),
                size = sample.sizePx,
            ),
        )
    }
}
