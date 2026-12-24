package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode

/**
 * The resolution of a public [FullscreenMode.Exclusive] request to one native target.
 *
 * The mode source and the screen readings are injected fakes, so none of this needs AppKit: what
 * is checked is the mapping rule — a current monitor or a matching screen address picks the
 * display, a null mode copies the current native identity, and a public mode must map to exactly
 * one native identity, never an arbitrary pick among several.
 */
class AppKitExclusiveDisplayResolverTest {

    @Test
    fun currentMonitorWithNullModeResolvesToTheCurrentNativeIdentity() {
        val lease = FakeExclusiveModeLease(mode(identity = 7L))
        val source = FakeExclusiveModeSource(current = { lease })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val target = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, null),
        )

        assertEquals(AppKitExclusiveTarget(displayId = 42, modeIdentity = 7L), target.getOrNull())
        assertEquals(listOf(42), source.currentRequests)
        assertEquals(emptyList(), source.allRequests)
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun uniquePublicModeResolvesToTheSingleMatchingNativeIdentity() {
        val publicMode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val source = FakeExclusiveModeSource(all = {
            listOf(
                mode(identity = 7L),
                mode(identity = 8L, size = PhysicalSize(1280, 720)),
                mode(identity = 9L, refreshRateHz = 120.0),
            )
        })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val target = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, publicMode),
        )

        assertEquals(AppKitExclusiveTarget(displayId = 42, modeIdentity = 7L), target.getOrNull())
        assertEquals(listOf(42), source.allRequests)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun unknownNativeRefreshMatchesAPublicModeWithRefreshZero() {
        val publicMode = VideoMode(PhysicalSize(1920, 1080), 0)
        val source = FakeExclusiveModeSource(all = { listOf(mode(identity = 7L, refreshRateHz = null)) })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val target = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, publicMode),
        )

        assertEquals(AppKitExclusiveTarget(displayId = 42, modeIdentity = 7L), target.getOrNull())
    }

    @Test
    fun publicModeSharedByTwoNativeIdentitiesIsRejectedAsAmbiguous() {
        val sharedPublicMode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val source = FakeExclusiveModeSource(all = {
            listOf(
                mode(identity = 7L, ioFlags = 1L),
                mode(identity = 8L, ioFlags = 2L),
            )
        })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val ambiguous = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, sharedPublicMode),
        )

        val error = assertInvalid(ambiguous)
        assertTrue(error.message.contains("ambiguous"), error.message)
    }

    @Test
    fun publicModeWithNoNativeMatchIsRejected() {
        val publicMode = VideoMode(PhysicalSize(1920, 1080), 60_000)
        val source = FakeExclusiveModeSource(all = {
            listOf(mode(identity = 7L, size = PhysicalSize(1280, 720)))
        })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, publicMode),
        )

        assertInvalid(result)
    }

    @Test
    fun staleMonitorIsRejected() {
        var readings = listOf(screenReading(displayId = 42))
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { readings }
        val monitor = harness.displays.monitors().single()

        readings = emptyList()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, null),
        )

        assertInvalid(result)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun foreignMonitorIsRejectedEvenWhenItsReadingIsIdentical() {
        val readings = listOf(screenReading(displayId = 42))
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { readings }
        val foreign = AppKitDisplays(read = { readings }, modeSource = source).monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(foreign, null),
        )

        assertInvalid(result)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun monitorTakesPrecedenceOverTheScreenArgument() {
        val lease = FakeExclusiveModeLease(mode(identity = 7L))
        val source = FakeExclusiveModeSource(current = { lease })
        val readings = listOf(
            screenReading(displayId = 42, address = 1L),
            screenReading(displayId = 43, address = 2L),
        )
        val harness = Harness(source) { readings }
        val monitor = harness.displays.monitors().first()

        val target = harness.resolver.resolve(
            MemorySegment.ofAddress(2L),
            FullscreenMode.Exclusive(monitor, null),
        )

        assertEquals(AppKitExclusiveTarget(displayId = 42, modeIdentity = 7L), target.getOrNull())
        assertEquals(listOf(42), source.currentRequests)
    }

    @Test
    fun currentMonitorWithoutDisplayIdIsUnsupported() {
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { listOf(screenReading(displayId = null)) }
        val monitor = harness.displays.monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, null),
        )

        assertUnsupported(result)
        assertEquals(emptyList(), source.allRequests)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun nullMonitorWithNullScreenIsAPlatformFailure() {
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }

        val result = harness.resolver.resolve(MemorySegment.NULL, FullscreenMode.Exclusive(null, null))

        assertPlatform(result, 0L)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun nullMonitorResolvesThroughTheMatchingScreenAddress() {
        val lease = FakeExclusiveModeLease(mode(identity = 7L))
        val source = FakeExclusiveModeSource(current = { lease })
        val readings = listOf(
            screenReading(displayId = 42, address = 1L),
            screenReading(displayId = 43, address = 2L),
        )
        val harness = Harness(source) { readings }

        val target = harness.resolver.resolve(
            MemorySegment.ofAddress(2L),
            FullscreenMode.Exclusive(null, null),
        )

        assertEquals(AppKitExclusiveTarget(displayId = 43, modeIdentity = 7L), target.getOrNull())
        assertEquals(listOf(43), source.currentRequests)
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun nullMonitorWithAnUnknownScreenIsRejected() {
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { listOf(screenReading(displayId = 42, address = 1L)) }

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(99L),
            FullscreenMode.Exclusive(null, null),
        )

        assertInvalid(result)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun nullMonitorScreenWithoutDisplayIdIsUnsupported() {
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { listOf(screenReading(displayId = null, address = 1L)) }

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(null, null),
        )

        assertUnsupported(result)
        assertEquals(emptyList(), source.allRequests)
        assertEquals(emptyList(), source.currentRequests)
    }

    @Test
    fun nativeModeListFailureIsAPlatformFailure() {
        val source = FakeExclusiveModeSource(all = { error("stale display") })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, VideoMode(PhysicalSize(1920, 1080), 60_000)),
        )

        val error = assertPlatform(result, 0L)
        assertEquals("stale display", error.message)
    }

    @Test
    fun nativeCurrentModeFailureIsAPlatformFailure() {
        val source = FakeExclusiveModeSource(current = { error("stale display") })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, null),
        )

        val error = assertPlatform(result, 0L)
        assertEquals("stale display", error.message)
    }

    @Test
    fun currentModeLeaseClosesWhenTheNativeReadFails() {
        val lease = FakeExclusiveModeLease { error("conversion failed") }
        val source = FakeExclusiveModeSource(current = { lease })
        val harness = Harness(source) { listOf(screenReading(displayId = 42)) }
        val monitor = harness.displays.monitors().single()

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(monitor, null),
        )

        val error = assertPlatform(result, 0L)
        assertEquals("conversion failed", error.message)
        assertEquals(1, lease.closeCount)
    }

    @Test
    fun nativeScreenReadFailureIsAPlatformFailure() {
        val source = FakeExclusiveModeSource()
        val harness = Harness(source) { error("screen read failed") }

        val result = harness.resolver.resolve(
            MemorySegment.ofAddress(1L),
            FullscreenMode.Exclusive(null, null),
        )

        val error = assertPlatform(result, 0L)
        assertEquals("screen read failed", error.message)
    }
}

/** Wires one fake reading source and mode source into both the topology and the resolver. */
private class Harness(
    source: AppKitDisplayModeSource,
    readScreens: () -> List<ScreenReading>,
) {
    val displays = AppKitDisplays(read = readScreens, modeSource = source)
    val resolver = AppKitExclusiveDisplayResolver(
        displays = displays,
        modeSource = source,
        readScreens = readScreens,
    )
}

private fun assertInvalid(result: RequestResult<AppKitExclusiveTarget>): RequestError.Invalid {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Invalid, result.toString())
    return error
}

private fun assertUnsupported(result: RequestResult<AppKitExclusiveTarget>) {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Unsupported, result.toString())
}

private fun assertPlatform(
    result: RequestResult<AppKitExclusiveTarget>,
    code: Long,
): RequestError.Platform {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Platform, result.toString())
    assertEquals(code, error.code)
    return error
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

private class FakeExclusiveModeSource(
    private val all: (Int) -> List<AppKitDisplayMode> = { emptyList() },
    private val current: (Int) -> AppKitDisplayModeLease = { error("no current mode") },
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

private class FakeExclusiveModeLease(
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
