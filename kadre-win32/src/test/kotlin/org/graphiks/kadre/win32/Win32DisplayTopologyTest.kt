package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

class Win32DisplayTopologyTest {
    @Test
    fun handlesSurviveRepeatedQueriesAndReadingChanges() {
        var current = listOf(sample(1), sample(2))
        val displays = Win32DisplayTopology { current }
        val first = displays.monitors()
        val second = displays.monitors()

        assertSame(first[0], second[0])
        assertSame(first[1], second[1])

        current = listOf(sample(1, width = 1024, height = 768), sample(2))
        val after = displays.monitors()
        assertSame(first[0], after[0])
        assertSame(first[1], after[1])
        assertEquals(PhysicalSize(1024, 768), after[0].sizePx)
    }

    @Test
    fun unpluggedAndRepluggedMonitorsRetireTheirHandles() {
        var current = listOf(sample(1), sample(2))
        val displays = Win32DisplayTopology { current }
        val first = displays.monitors()

        current = listOf(sample(2))
        val remaining = displays.monitors()
        assertSame(first[1], remaining.single())
        assertNull(displays.currentMonitor(first[0]))

        current = emptyList()
        assertEquals(emptyList(), displays.monitors())

        current = listOf(sample(1))
        val replugged = displays.monitors().single()
        assertNotSame(first[0], replugged)
        assertEquals(first[0].sizePx, replugged.sizePx)
    }

    @Test
    fun primaryFollowsTheNativeFlagInsteadOfEnumerationOrder() {
        var current = listOf(sample(1), sample(2, primary = true))
        val displays = Win32DisplayTopology { current }
        val first = displays.monitors()
        assertSame(first[1], displays.primary)

        current = listOf(sample(1, primary = true), sample(2))
        val after = displays.monitors()
        assertSame(first[0], after[0])
        assertSame(first[1], after[1])
        assertSame(after[0], displays.primary)
    }

    @Test
    fun aForeignTopologyHandleIsNotCurrent() {
        val first = Win32DisplayTopology { listOf(sample(1)) }
        val second = Win32DisplayTopology { listOf(sample(1)) }
        val foreign = second.monitors().single()

        assertNull(first.currentMonitor(foreign))
    }

    @Test
    fun publicModesAreDeduplicatedWithoutLosingNativeIdentities() {
        val first = nativeMode(key = 1, hz = 59)
        val duplicate = nativeMode(key = 2, hz = 59)
        val other = nativeMode(key = 3, width = 1280, height = 720, hz = 60)
        val displays = Win32DisplayTopology {
            listOf(sample(1, modes = listOf(first, duplicate, other), current = first))
        }
        val monitor = displays.monitors().single() as Win32Monitor

        assertEquals(listOf(first.toVideoMode(), other.toVideoMode()), monitor.videoModes())
        assertEquals(first.toVideoMode(), monitor.currentVideoMode())
        assertEquals(listOf(1L, 2L, 3L), monitor.currentReading()?.modes?.map { it.key })
    }

    @Test
    fun modesAreRefreshedOnEveryQuery() {
        var reads = 0
        val displays = Win32DisplayTopology {
            reads++
            val mode = nativeMode(key = reads.toLong())
            listOf(sample(1, modes = listOf(mode), current = mode))
        }
        val monitor = displays.monitors().single() as Win32Monitor
        val initialReads = reads

        monitor.videoModes()
        monitor.videoModes()
        monitor.currentVideoMode()

        assertEquals(initialReads + 3, reads)
    }

    @Test
    fun aStaleMonitorReturnsNoModesAndNoCurrentMode() {
        var current = listOf(
            sample(1, modes = listOf(nativeMode()), current = nativeMode()),
        )
        val displays = Win32DisplayTopology { current }
        val monitor = displays.monitors().single() as Win32Monitor

        current = emptyList()

        assertEquals(emptyList(), monitor.videoModes())
        assertNull(monitor.currentVideoMode())
        assertNull(monitor.currentReading())
    }

    @Test
    fun nativeModeQueryFailuresAreContained() {
        var failure: RuntimeException? = null
        val displays = Win32DisplayTopology {
            failure?.let { throw it }
            listOf(sample(1, modes = listOf(nativeMode()), current = nativeMode()))
        }
        val monitor = displays.monitors().single() as Win32Monitor
        failure = IllegalStateException("display disappeared")

        assertEquals(emptyList(), monitor.videoModes())
        assertNull(monitor.currentVideoMode())
    }

    @Test
    fun videoModeMappingUsesExactMilliHertzAndValidatesNativeValues() {
        assertEquals(59_000, nativeMode(hz = 59).toVideoMode().refreshRateMilliHertz)
        assertEquals(0, nativeMode(hz = 0).toVideoMode().refreshRateMilliHertz)
        assertFailsWith<IllegalArgumentException> { nativeMode(hz = -1).toVideoMode() }
        assertFailsWith<IllegalArgumentException> { nativeMode(hz = Int.MAX_VALUE).toVideoMode() }
        assertFailsWith<IllegalArgumentException> { nativeMode(width = -1).toVideoMode() }
    }
}

private fun sample(
    monitor: Long,
    primary: Boolean = false,
    width: Int = 800,
    height: Int = 500,
    deviceName: String? = "DISPLAY$monitor",
    modes: List<Win32NativeVideoMode> = emptyList(),
    current: Win32NativeVideoMode? = null,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    deviceName = deviceName,
    primary = primary,
    left = 0,
    top = 0,
    right = width,
    bottom = height,
    sizePx = PhysicalSize(width, height),
    scale = ScaleFactor.ONE,
    modes = modes,
    current = current,
)

private fun nativeMode(
    key: Long = 1L,
    width: Int = 1920,
    height: Int = 1080,
    hz: Int = 60,
    bits: Int = 32,
): Win32NativeVideoMode = Win32NativeVideoMode(
    key = key,
    width = width,
    height = height,
    hz = hz,
    bits = bits,
)
