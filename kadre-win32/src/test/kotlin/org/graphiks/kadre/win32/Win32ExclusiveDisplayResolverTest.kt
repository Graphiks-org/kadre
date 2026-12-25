package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.win32.managed.Win32WindowRect

class Win32ExclusiveDisplayResolverTest {
    @Test
    fun currentMonitorWithNullModeResolvesUniqueEnumeratedIdentity() {
        val current = exclusiveMode(key = -1L)
        val enumerated = exclusiveMode(key = 7L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(enumerated), current = current)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertEquals(exclusiveTarget(harness.samples.single(), enumerated), result.getOrNull())
    }

    @Test
    fun uniquePublicModeResolvesToSingleNativeIdentity() {
        val requested = exclusiveMode(key = 7L)
        val other = exclusiveMode(key = 8L, width = 1280, height = 720)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(requested, other), current = requested)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(
            null,
            FullscreenMode.Exclusive(monitor, requested.toVideoMode()),
        )

        assertEquals(exclusiveTarget(harness.samples.single(), requested), result.getOrNull())
    }

    @Test
    fun publicModeSharedByTwoNativeIdentitiesIsRejectedAsAmbiguous() {
        val first = exclusiveMode(key = 7L, bits = 32)
        val second = exclusiveMode(key = 8L, bits = 16)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(first, second), current = first)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(
            null,
            FullscreenMode.Exclusive(monitor, first.toVideoMode()),
        )

        val error = assertInvalidResult(result)
        assertTrue(error.message.contains("ambiguous"), error.message)
    }

    @Test
    fun ambiguousCurrentPublicModeIsRejectedInsteadOfChoosingAnIdentity() {
        val first = exclusiveMode(key = 7L)
        val second = exclusiveMode(key = 8L)
        val current = exclusiveMode(key = -1L)
        val harness = Harness(
            listOf(exclusiveSample(modes = listOf(first, second), current = current)),
        )
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
    }

    @Test
    fun publicModeWithNoNativeMatchIsRejected() {
        val available = exclusiveMode(key = 7L, width = 1280, height = 720)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(available), current = available)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(
            null,
            FullscreenMode.Exclusive(
                monitor,
                VideoMode(PhysicalSize(1920, 1080), 60_000),
            ),
        )

        assertInvalidResult(result)
    }

    @Test
    fun currentModeMissingFromEnumeratedModesIsAPlatformFailure() {
        val available = exclusiveMode(key = 7L, width = 1280, height = 720)
        val current = exclusiveMode(key = -1L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(available), current = current)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertPlatformResult(result, 0L)
    }

    @Test
    fun currentModeWithoutCurrentReadingIsAPlatformFailure() {
        val available = exclusiveMode(key = 7L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(available), current = null)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertPlatformResult(result, 0L)
    }

    @Test
    fun staleMonitorIsRejectedBeforeResolverRead() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(mode), current = mode)))
        val monitor = harness.topology.monitors().single()
        harness.samples = emptyList()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
    }

    @Test
    fun foreignMonitorIsRejectedEvenWhenItsReadingIsIdentical() {
        val mode = exclusiveMode(key = 7L)
        val samples = listOf(exclusiveSample(modes = listOf(mode), current = mode))
        val harness = Harness(samples)
        val foreign = Win32DisplayTopology { samples }.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(foreign, null))

        assertInvalidResult(result)
    }

    @Test
    fun requestedMonitorTakesPrecedenceOverWindowBounds() {
        val firstMode = exclusiveMode(key = 7L)
        val secondMode = exclusiveMode(key = 8L)
        val first = exclusiveSample(monitor = 42L, modes = listOf(firstMode), current = firstMode)
        val second = exclusiveSample(
            monitor = 43L,
            left = 2_000,
            modes = listOf(secondMode),
            current = secondMode,
        )
        val harness = Harness(listOf(first, second))
        val monitor = harness.topology.monitors().first()

        val result = harness.resolver.resolve(
            second.bounds(),
            FullscreenMode.Exclusive(monitor, null),
        )

        assertEquals(42L, result.getOrNull()?.monitor)
    }

    @Test
    fun nullMonitorResolvesThroughExactWindowBounds() {
        val firstMode = exclusiveMode(key = 7L)
        val secondMode = exclusiveMode(key = 8L)
        val first = exclusiveSample(monitor = 42L, modes = listOf(firstMode), current = firstMode)
        val second = exclusiveSample(
            monitor = 43L,
            left = 2_000,
            modes = listOf(secondMode),
            current = secondMode,
        )
        val harness = Harness(listOf(first, second))

        val result = harness.resolver.resolve(
            second.bounds(),
            FullscreenMode.Exclusive(null, null),
        )

        assertEquals(exclusiveTarget(second, secondMode), result.getOrNull())
    }

    @Test
    fun unknownWindowBoundsAreRejected() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(mode), current = mode)))

        val result = harness.resolver.resolve(
            Win32WindowRect(9_000, 9_000, 100, 100),
            FullscreenMode.Exclusive(null, null),
        )

        assertInvalidResult(result)
    }

    @Test
    fun nullMonitorAndNullBoundsAreRejected() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(mode), current = mode)))

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(null, null))

        assertInvalidResult(result)
    }

    @Test
    fun missingDeviceNameIsUnsupported() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(
            listOf(exclusiveSample(deviceName = null, modes = listOf(mode), current = mode)),
        )
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertUnsupportedResult(result)
    }

    @Test
    fun freshSampleMismatchIsRejected() {
        val mode = exclusiveMode(key = 7L)
        val topologySamples = listOf(exclusiveSample(modes = listOf(mode), current = mode))
        val topology = Win32DisplayTopology { topologySamples }
        val monitor = topology.monitors().single()
        val resolver = Win32ExclusiveDisplayResolver(topology) {
            listOf(exclusiveSample(deviceName = "OTHER", modes = listOf(mode), current = mode))
        }

        val result = resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
    }

    @Test
    fun nativeReadFailureIsAPlatformFailure() {
        val mode = exclusiveMode(key = 7L)
        val samples = listOf(exclusiveSample(modes = listOf(mode), current = mode))
        val topology = Win32DisplayTopology { samples }
        val monitor = topology.monitors().single()
        val resolver = Win32ExclusiveDisplayResolver(topology) { error("stale display") }

        val result = resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        val error = assertPlatformResult(result, 0L)
        assertEquals("stale display", error.message)
    }

    @Test
    fun invalidNativeModeIsAPlatformFailure() {
        val valid = exclusiveMode(key = 7L)
        val invalid = exclusiveMode(key = 8L, hz = -1)
        val harness = Harness(listOf(exclusiveSample(modes = listOf(valid, invalid), current = valid)))
        val monitor = harness.topology.monitors().single()

        val result = harness.resolver.resolve(
            null,
            FullscreenMode.Exclusive(monitor, VideoMode(PhysicalSize(1920, 1080), 0)),
        )

        assertPlatformResult(result, 0L)
    }
}

private class Harness(
    var samples: List<Win32DisplaySample>,
) {
    val topology = Win32DisplayTopology { samples }
    val resolver = Win32ExclusiveDisplayResolver(topology) { samples }
}
