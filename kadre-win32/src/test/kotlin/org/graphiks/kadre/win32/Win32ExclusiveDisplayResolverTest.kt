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
        harness.tracker.refresh()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
        assertEquals(0, harness.freshReads)
    }

    @Test
    fun earlierSnapshotResolvesTheLatestSampleOfTheSameContinuousPresence() {
        val initialMode = exclusiveMode(key = 7L)
        val harness = Harness(
            listOf(exclusiveSample(modes = listOf(initialMode), current = initialMode)),
        )
        val monitor = harness.topology.monitors().single()
        val latestMode = exclusiveMode(key = 8L, width = 1280, height = 720)
        harness.samples = listOf(
            exclusiveSample(modes = listOf(latestMode), current = latestMode),
        )
        harness.tracker.refresh()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertEquals(exclusiveTarget(harness.samples.single(), latestMode), result.getOrNull())
        assertEquals(1, harness.freshReads)
    }

    @Test
    fun foreignMonitorIsRejectedEvenWhenItsReadingIsIdentical() {
        val mode = exclusiveMode(key = 7L)
        val samples = listOf(exclusiveSample(modes = listOf(mode), current = mode))
        val harness = Harness(samples)
        val foreign = Win32DisplayTracker { samples }.topology().monitors().single()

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
        val tracker = Win32DisplayTracker { topologySamples }
        val monitor = tracker.topology().monitors().single()
        val resolver = Win32ExclusiveDisplayResolver(tracker) {
            listOf(exclusiveSample(deviceName = "OTHER", modes = listOf(mode), current = mode))
        }

        val result = resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
    }

    @Test
    fun nativeReadFailureIsAPlatformFailure() {
        val mode = exclusiveMode(key = 7L)
        val samples = listOf(exclusiveSample(modes = listOf(mode), current = mode))
        val tracker = Win32DisplayTracker { samples }
        val monitor = tracker.topology().monitors().single()
        val resolver = Win32ExclusiveDisplayResolver(tracker) { error("stale display") }

        val result = resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        val error = assertPlatformResult(result, 0L)
        assertEquals("stale display", error.message)
    }

    @Test
    fun retiredMonitorIsRejectedBeforeResolverRead() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(
            listOf(exclusiveSample(identity = "presence-a", modes = listOf(mode), current = mode)),
        )
        val monitor = harness.topology.monitors().single()
        harness.tracker.retire("presence-a")

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
        assertEquals(0, harness.freshReads)
    }

    @Test
    fun sameHandleWithDifferentIdentityIsRejected() {
        val mode = exclusiveMode(key = 7L)
        val harness = Harness(
            listOf(
                exclusiveSample(
                    identity = "presence-a",
                    deviceName = "DISPLAY",
                    modes = listOf(mode),
                    current = mode,
                ),
            ),
        )
        val monitor = harness.topology.monitors().single()
        harness.samples = listOf(
            exclusiveSample(
                identity = "presence-b",
                deviceName = "DISPLAY",
                modes = listOf(mode),
                current = mode,
            ),
        )

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertInvalidResult(result)
        assertEquals(1, harness.freshReads)
    }

    @Test
    fun sameIdentityAcrossHandleChangeResolvesTheLatestNativeTarget() {
        val initialMode = exclusiveMode(key = 7L)
        val harness = Harness(
            listOf(
                exclusiveSample(
                    monitor = 42L,
                    identity = "shared",
                    deviceName = "DISPLAY",
                    modes = listOf(initialMode),
                    current = initialMode,
                ),
            ),
        )
        val monitor = harness.topology.monitors().single()
        val latestMode = exclusiveMode(key = 8L, width = 1280, height = 720)
        harness.samples = listOf(
            exclusiveSample(
                monitor = 43L,
                identity = "shared",
                deviceName = "DISPLAY",
                modes = listOf(latestMode),
                current = latestMode,
            ),
        )
        harness.tracker.refresh()

        val result = harness.resolver.resolve(null, FullscreenMode.Exclusive(monitor, null))

        assertEquals(43L, result.getOrNull()?.monitor)
        assertEquals(latestMode, result.getOrNull()?.mode)
        assertEquals(1, harness.freshReads)
    }

    @Test
    fun duplicateWindowBoundsAreRejected() {
        val firstMode = exclusiveMode(key = 7L)
        val secondMode = exclusiveMode(key = 8L)
        val first = exclusiveSample(
            monitor = 42L,
            identity = "presence-a",
            modes = listOf(firstMode),
            current = firstMode,
        )
        val second = exclusiveSample(
            monitor = 43L,
            identity = "presence-b",
            modes = listOf(secondMode),
            current = secondMode,
        )
        val harness = Harness(listOf(first, second))

        val result = harness.resolver.resolve(
            second.bounds(),
            FullscreenMode.Exclusive(null, null),
        )

        assertInvalidResult(result)
        assertEquals(0, harness.freshReads)
    }

    @Test
    fun freshDuplicateWindowBoundsAreRejected() {
        val firstMode = exclusiveMode(key = 7L)
        val secondMode = exclusiveMode(key = 8L)
        val first = exclusiveSample(
            monitor = 42L,
            identity = "presence-a",
            modes = listOf(firstMode),
            current = firstMode,
        )
        val second = exclusiveSample(
            monitor = 43L,
            identity = "presence-b",
            modes = listOf(secondMode),
            current = secondMode,
        )
        val harness = Harness(listOf(first))
        assertEquals(1, harness.topology.monitors().size)
        harness.samples = listOf(first, second)

        val result = harness.resolver.resolve(
            first.bounds(),
            FullscreenMode.Exclusive(null, null),
        )

        assertInvalidResult(result)
        assertEquals(1, harness.freshReads)
    }
}

private class Harness(
    var samples: List<Win32DisplaySample>,
) {
    val tracker = Win32DisplayTracker { samples }
    val topology: Win32DisplayTopology get() = tracker.topology()
    var freshReads: Int = 0
        private set
    val resolver = Win32ExclusiveDisplayResolver(tracker) {
        freshReads++
        samples
    }
}
