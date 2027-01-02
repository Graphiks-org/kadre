@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.PhysicalBounds
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode

/**
 * One reading of one screen, as a Kotlin value.
 *
 * [address] is the identity of the `NSScreen` instance AppKit currently returns for the display; it is
 * carried for comparison only, never dereferenced, so a reading that outlives the pool it was taken
 * in is safe to keep.
 */
internal data class ScreenReading(
    val address: Long,
    val name: String?,
    val scale: ScaleFactor,
    val sizePx: PhysicalSize,
    val bounds: LogicalBounds? = null,
    val boundsPx: PhysicalBounds? = null,
    val displayId: Int? = null,
)

/**
 * The geometry captured from one complete `NSScreen.frame()` sample: the rounded physical size
 * rendering uses, and the exact logical bounds in the global top-left point space.
 */
internal data class ScreenFrameGeometry(
    val sizePx: PhysicalSize,
    val bounds: LogicalBounds?,
)

/**
 * Converts one raw AppKit screen frame into its [ScreenFrameGeometry].
 *
 * The origin flips from AppKit's bottom-left space into the contract's global top-left space
 * with the main display height, and the logical size is the exact frame size: deriving it back
 * from the rounded [PhysicalSize] would lose fractional points at non-integer scales. When the
 * frame or the main display height cannot produce an honest origin, [ScreenFrameGeometry.bounds]
 * is `null` and no zero origin is fabricated. The [ScreenFrameGeometry.sizePx] rounding is the
 * pre-existing rendering behavior and still rejects a negative or non-finite frame size
 * eagerly, like the inline computation it replaces.
 */
internal fun captureScreenFrameGeometry(
    frameOriginX: Double,
    frameOriginY: Double,
    frameWidth: Double,
    frameHeight: Double,
    scale: ScaleFactor,
    mainDisplayHeight: Double,
): ScreenFrameGeometry {
    val origin = appKitFrameOriginToLogicalTopLeft(frameOriginX, frameOriginY, frameHeight, mainDisplayHeight)
    val sizeIsUsable = frameWidth.isFinite() && frameHeight.isFinite() &&
        frameWidth >= 0.0 && frameHeight >= 0.0
    val bounds = if (origin != null && sizeIsUsable) {
        LogicalBounds(origin, LogicalSize(frameWidth, frameHeight))
    } else {
        null
    }
    val sizePx = PhysicalSize(
        (frameWidth * scale.value).roundToInt(),
        (frameHeight * scale.value).roundToInt(),
    )
    return ScreenFrameGeometry(sizePx, bounds)
}

/**
 * The displays AppKit reports, sampled on every query.
 *
 * The contract promises a [Monitor] handle that is stable for the lifetime of the topology that
 * produced it, and AppKit gives no callback this backend can rely on: invalidating on
 * `NSApplicationDidChangeScreenParametersNotification` would tie the freshness of the cache to the
 * delivery of a notification, and this backend does not run `-[NSApplication run]` — it pumps events
 * and turns the run loop by hand, see [AppKitEventPump], so delivery is not guaranteed at the moment
 * a consumer asks. Sampling and comparing keeps the answer true at the moment of the question, which
 * is what a consumer choosing a fullscreen display needs.
 *
 * A sample costs tens of microseconds, and the contract has no per-frame display query: a window's
 * own size and scale come from `SurfaceHost`, not from here.
 *
 * Reads must happen on the main thread, like every other AppKit call in this backend.
 */
internal class AppKitDisplays(
    private val modeSource: AppKitDisplayModeSource = AppKitCoreGraphicsDisplayModeSource,
    private val read: () -> List<ScreenReading> = AppKitScreens::read,
) : DisplayTopology {
    private var reading: List<ScreenReading> = emptyList()
    private var cached: List<AppKitMonitor> = emptyList()

    override fun monitors(): List<Monitor> = refreshed()

    override val primary: Monitor? get() = refreshed().firstOrNull()

    /**
     * The handle of the current topology that is [monitor], or null when the monitor is stale
     * (its display left the topology) or foreign (another topology produced it).
     *
     * Comparison is by object identity against a fresh sample, never by value: two topologies can
     * report equal readings for the same display, and only the handle this topology handed out
     * resolves.
     */
    internal fun currentMonitor(monitor: Monitor): AppKitMonitor? =
        refreshed().firstOrNull { it === monitor }

    /**
     * The monitors of the current topology.
     *
     * A screen that is still reported at the same address keeps its handle, even when its mode or its
     * name changed; a screen that disappears loses its handle, and the same display plugged back in
     * gets a new one. That is the contract's definition of a topology: a display that left and came
     * back is not the topology that produced the old handle.
     */
    private fun refreshed(): List<AppKitMonitor> {
        val current = read()
        if (current == reading) return cached

        val previous = cached.associateBy { it.address }
        cached = current.map { sample ->
            previous[sample.address]?.also { it.update(sample) }
                ?: AppKitMonitor(sample, modeSource)
        }
        reading = current
        return cached
    }
}

/** Reads `NSScreen` into Kotlin values, inside one pool per sample. */
internal object AppKitScreens {
    /**
     * `+[NSScreen screens]` hands back an autoreleased array and `-localizedName` an autoreleased
     * string. This backend never calls `-[NSApplication run]`, so nothing would drain them: every read
     * happens inside a pool, and everything that escapes is a Kotlin value rather than a native
     * pointer.
     */
    fun read(): List<ScreenReading> = read(::readMainDisplayHeight)

    /**
     * Samples every screen of one complete pass against a single [mainDisplayHeight] reading,
     * taken once per sample so a mid-sample change of the main display cannot tear the origins
     * of that sample. The height supplier is injectable for deterministic tests; the production
     * entry point passes [readMainDisplayHeight].
     */
    fun read(mainDisplayHeight: () -> Double): List<ScreenReading> {
        // CGDirectDisplayID is a macOS 26 selector. Calling it on an older system raises an
        // unrecognized-selector exception, so sample the OS gate once before reading any screen.
        val displayIdsAvailable = appKitIsMacOs26OrLater()
        val readings = autoreleasePool {
            val array = NSArray(NSScreen.screens())
            val count = array.count()
            val mainHeight = mainDisplayHeight()
            (0 until count).map { index ->
                val screen = NSScreen(array.objectAtIndex(index))
                // A window that is between screens reports 0 while AppKit reconfigures it; the contract
                // requires a strictly positive factor, and 1 is the honest reading of "unknown".
                val scale = ScaleFactor(screen.backingScaleFactor().coerceAtLeast(1.0))
                val frame = screen.frame()
                val geometry = captureScreenFrameGeometry(
                    frameOriginX = frame.origin.x,
                    frameOriginY = frame.origin.y,
                    frameWidth = frame.size.width,
                    frameHeight = frame.size.height,
                    scale = scale,
                    mainDisplayHeight = mainHeight,
                )
                ScreenReading(
                    address = screen.ptr.address(),
                    name = readName(screen),
                    scale = scale,
                    sizePx = geometry.sizePx,
                    bounds = geometry.bounds,
                    displayId = if (displayIdsAvailable) screen.CGDirectDisplayID() else null,
                )
            }
        }
        return readings.withAppKitPhysicalBounds()
    }

    private fun readName(screen: NSScreen): String? {
        val localized = screen.localizedName()
        return if (localized == MemorySegment.NULL) null else ObjCRuntime.toJavaString(localized)
    }
}

internal class AppKitMonitor(
    reading: ScreenReading,
    private val modeSource: AppKitDisplayModeSource,
) : Monitor {
    val address: Long = reading.address

    override var name: String? = reading.name
        private set

    override var scale: ScaleFactor = reading.scale
        private set

    override var sizePx: PhysicalSize = reading.sizePx
        private set

    override var bounds: LogicalBounds? = reading.bounds
        private set

    override var boundsPx: PhysicalBounds? = reading.boundsPx
        private set

    private var sampledDisplayId: Int? = reading.displayId

    /** The CoreGraphics display ID of this screen, null when the system did not report one. */
    internal val displayId: Int?
        get() = sampledDisplayId

    fun update(reading: ScreenReading) {
        name = reading.name
        scale = reading.scale
        sizePx = reading.sizePx
        bounds = reading.bounds
        boundsPx = reading.boundsPx
        sampledDisplayId = reading.displayId
    }

    override fun videoModes(): List<VideoMode> {
        val id = displayId ?: return emptyList()
        return try {
            // Public equality deliberately excludes the native identity and I/O flags.
            modeSource.allModes(id).map { it.toVideoMode() }.distinct()
        } catch (_: RuntimeException) {
            // The display may have been unplugged since the last NSScreen sample.
            emptyList()
        }
    }

    /** Returns null before macOS 26, without a display ID, or when CoreGraphics cannot read the mode. */
    override fun currentVideoMode(): VideoMode? {
        val id = displayId ?: return null
        return try {
            modeSource.currentMode(id).use { lease -> lease.mode.toVideoMode() }
        } catch (_: RuntimeException) {
            // This also covers conversion and owner-close failures; no native pointer escapes.
            null
        }
    }
}

/**
 * Computes global physical bounds when one scale factor describes the whole topology.
 *
 * The AppKit global space is logical points, coherent across displays; a global PHYSICAL pixel
 * space is only coherent when every screen shares one scale factor, so mixed-DPI topologies keep
 * null physical bounds rather than fabricating an origin. Under a uniform scale the physical
 * bounds derive from the exact logical bounds — origin × scale, rounded the same way
 * [captureScreenFrameGeometry] rounds the physical size — and the rounded [ScreenReading.sizePx].
 * A reading without honest logical bounds keeps null physical bounds too.
 */
internal fun List<ScreenReading>.withAppKitPhysicalBounds(): List<ScreenReading> {
    if (isEmpty()) return this
    forEach { reading ->
        require(reading.scale.value.isFinite() && reading.scale.value > 0.0) {
            "an AppKit display scale must be finite and positive"
        }
    }
    val scale = first().scale.value
    if (any { it.scale.value != scale }) return map { it.copy(boundsPx = null) }
    return map { reading ->
        val bounds = reading.bounds ?: return@map reading.copy(boundsPx = null)
        val originX = bounds.origin.x * scale
        val originY = bounds.origin.y * scale
        require(originX.isFinite() && originY.isFinite()) {
            "the AppKit physical display origin is not finite"
        }
        reading.copy(
            boundsPx = PhysicalBounds(
                origin = PhysicalPosition(originX.roundToInt(), originY.roundToInt()),
                size = reading.sizePx,
            ),
        )
    }
}
