package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.objc.appkit.CGDisplayModeSnapshot

class AppKitDisplayModesTest {
    @Test
    fun snapshotMappingPreservesNativeIdentityAndPixelGeometry() {
        val mode = snapshot(refreshRateHz = 60.0).toAppKitDisplayMode()

        assertEquals(7L, mode.identity)
        assertEquals(PhysicalSize(1920, 1080), mode.size)
        assertEquals(60.0, mode.refreshRateHz)
        assertEquals(3L, mode.ioFlags)
    }

    @Test
    fun refreshRateIsRoundedToExactMilliHertz() {
        val mode = snapshot(refreshRateHz = 59.94).toAppKitDisplayMode().toVideoMode()

        assertEquals(VideoMode(PhysicalSize(1920, 1080), 59_940), mode)
    }

    @Test
    fun unknownRefreshMapsToZero() {
        val mode = snapshot(refreshRateHz = null).toAppKitDisplayMode().toVideoMode()

        assertEquals(0, mode.refreshRateMilliHertz)
        assertEquals(0.0, mode.refreshRateHertz)
    }

    @Test
    fun missingDisplayIdDoesNotQueryNativeModes() {
        var queries = 0
        val source = FakeModeSource(
            all = { queries++; emptyList() },
            current = { queries++; FakeModeLease(mode(identity = 1L)) },
        )
        val monitor = displays(displayId = null, source = source).monitors().single()

        assertEquals(emptyList(), monitor.videoModes())
        assertNull(monitor.currentVideoMode())
        assertEquals(0, queries)
    }

    @Test
    fun equalPublicModesAreDeduplicatedAndCurrentModeIsClosed() {
        val first = mode(identity = 1L, ioFlags = 1L)
        val duplicate = mode(identity = 2L, ioFlags = 2L)
        val lease = FakeModeLease(first)
        val source = FakeModeSource(
            all = { listOf(first, duplicate) },
            current = { lease },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        val modes = monitor.videoModes()
        val current = monitor.currentVideoMode()

        assertEquals(listOf(first.toVideoMode()), modes)
        assertEquals(first.toVideoMode(), current)
        assertTrue(modes.contains(current))
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun modesAreSampledOnEveryQuery() {
        val source = FakeModeSource(
            all = { emptyList() },
            current = { FakeModeLease(mode(identity = 1L)) },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        monitor.videoModes()
        monitor.videoModes()

        assertEquals(listOf(42, 42), source.allRequests)
    }

    @Test
    fun staleDisplayReturnsEmptyAndNull() {
        val source = FakeModeSource(
            all = { error("stale display") },
            current = { error("stale display") },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        assertEquals(emptyList(), monitor.videoModes())
        assertNull(monitor.currentVideoMode())
    }

    @Test
    fun currentModeLeaseClosesWhenPublicConversionFails() {
        val lease = FakeModeLease(mode(identity = 1L, refreshRateHz = Double.NaN))
        val source = FakeModeSource(
            all = { emptyList() },
            current = { lease },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        assertNull(monitor.currentVideoMode())
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun currentModeLeaseClosesWhenNativeConversionFails() {
        val lease = FakeModeLease {
            appKitDisplayMode(
                identity = 1L,
                pixelWidth = Long.MAX_VALUE,
                pixelHeight = 1080L,
                refreshRateHz = 60.0,
                ioFlags = 1L,
            )
        }
        val source = FakeModeSource(
            all = { emptyList() },
            current = { lease },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        assertNull(monitor.currentVideoMode())
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun videoModesUseNativePixelSizesInsteadOfMonitorSize() {
        val currentMode = mode(identity = 1L)
        val otherMode = mode(identity = 2L, size = PhysicalSize(1280, 720))
        val source = FakeModeSource(
            all = { listOf(currentMode, otherMode) },
            current = { FakeModeLease(currentMode) },
        )
        val monitor = displays(displayId = 42, source = source).monitors().single()

        assertEquals(
            listOf(PhysicalSize(1920, 1080), PhysicalSize(1280, 720)),
            monitor.videoModes().map { it.size },
        )
        assertEquals(PhysicalSize(1920, 1080), monitor.currentVideoMode()?.size)
    }

    @Test
    fun displayIdChangeUpdatesTheExistingHandle() {
        var reading = screenReading(displayId = 10)
        val lease = FakeModeLease(mode(identity = 1L))
        val source = FakeModeSource(
            all = { emptyList() },
            current = { lease },
        )
        val displays = AppKitDisplays(read = { listOf(reading) }, modeSource = source)
        val before = displays.monitors().single()

        reading = screenReading(displayId = 11)
        val after = displays.monitors().single()
        after.videoModes()
        after.currentVideoMode()

        assertSame(before, after)
        assertEquals(listOf(11), source.allRequests)
        assertEquals(listOf(11), source.currentRequests)
        assertEquals(1, lease.closeCount)

        reading = screenReading(displayId = null)
        val withoutId = displays.monitors().single()
        assertSame(after, withoutId)
        assertEquals(emptyList(), withoutId.videoModes())
        assertNull(withoutId.currentVideoMode())
        assertEquals(listOf(11), source.allRequests)
        assertEquals(listOf(11), source.currentRequests)
    }

    @Test
    fun monitorsRouteTheirOwnDisplayIds() {
        val readings = listOf(
            screenReading(displayId = 10, address = 1L),
            screenReading(displayId = 20, address = 2L),
        )
        val leases = mutableListOf<FakeModeLease>()
        val source = FakeModeSource(
            all = { id -> listOf(mode(identity = id.toLong())) },
            current = { id ->
                FakeModeLease(mode(identity = id.toLong())).also { leases += it }
            },
        )
        val monitors = AppKitDisplays(read = { readings }, modeSource = source).monitors()

        monitors[0].videoModes()
        monitors[1].videoModes()
        monitors[0].currentVideoMode()
        monitors[1].currentVideoMode()

        assertEquals(listOf(10, 20), source.allRequests)
        assertEquals(listOf(10, 20), source.currentRequests)
        assertEquals(listOf(1, 1), leases.map { it.closeCount })
    }

    private fun snapshot(refreshRateHz: Double?): CGDisplayModeSnapshot = CGDisplayModeSnapshot(
        modeIdentity = 7L,
        pixelWidth = 1920L,
        pixelHeight = 1080L,
        refreshRateHz = refreshRateHz,
        ioFlags = 3L,
    )
}

private fun mode(
    identity: Long,
    size: PhysicalSize = PhysicalSize(1920, 1080),
    refreshRateHz: Double? = 60.0,
    ioFlags: Long = identity,
): AppKitDisplayMode = AppKitDisplayMode(
    identity = identity,
    size = size,
    refreshRateHz = refreshRateHz,
    ioFlags = ioFlags,
)

private fun screenReading(displayId: Int?, address: Long = 1L): ScreenReading = ScreenReading(
    address = address,
    name = "Screen $address",
    scale = ScaleFactor.ONE,
    sizePx = PhysicalSize(960, 540),
    displayId = displayId,
)

private fun displays(
    displayId: Int?,
    source: AppKitDisplayModeSource,
): AppKitDisplays = AppKitDisplays(
    read = { listOf(screenReading(displayId)) },
    modeSource = source,
)

private class FakeModeSource(
    private val all: (Int) -> List<AppKitDisplayMode>,
    private val current: (Int) -> AppKitDisplayModeLease,
) : AppKitDisplayModeSource {
    val allRequests = mutableListOf<Int>()
    val currentRequests = mutableListOf<Int>()

    override fun allModes(displayId: Int): List<AppKitDisplayMode> {
        allRequests += displayId
        return all(displayId)
    }

    override fun currentMode(displayId: Int): AppKitDisplayModeLease {
        currentRequests += displayId
        return current(displayId)
    }
}

private class FakeModeLease(
    private val readMode: () -> AppKitDisplayMode,
) : AppKitDisplayModeLease {
    constructor(mode: AppKitDisplayMode) : this({ mode })

    override val mode: AppKitDisplayMode get() = readMode()

    var closeCount: Int = 0
        private set

    override fun close() {
        closeCount++
    }
}
