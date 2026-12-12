@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.appkit

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.graphiks.kadre.application.LifecycleState
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.internal.runtime.SurfaceMetrics
import org.graphiks.kadre.internal.runtime.SurfaceRedrawGeneration
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.surface.PhysicalPoint
import org.graphiks.kadre.surface.PhysicalRect
import org.graphiks.kadre.surface.PhysicalSize
import org.graphiks.kadre.surface.SurfaceAttachmentState
import org.graphiks.kadre.surface.SurfaceEvent
import org.graphiks.kadre.window.WindowPhase
import org.graphiks.kadre.window.WindowEvent
import org.graphiks.kadre.window.WindowProperty
import org.graphiks.kadre.window.WindowSpec
import org.graphiks.kadre.window.WindowRequestOutcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

class AppKitWindowSessionIntegrationTest {
    @Test
    fun surfaceStimuliStayWithTheDriverThatOpenedTheirPeer() = runBlocking {
        val firstPort = DeterministicAppKitNativeWindowPort(
            "first-surface-session",
            initialSurfaceSnapshot = deterministicSurfaceSnapshot(LogicalSize(200.0, 100.0), 1.0),
        )
        val secondPort = DeterministicAppKitNativeWindowPort(
            "second-surface-session",
            initialSurfaceSnapshot = deterministicSurfaceSnapshot(LogicalSize(300.0, 150.0), 2.0),
        )
        val first = AppKitWindowRuntimeDriverFactory { firstPort }.create(
            KadrePolicies.Default.resources,
            publicSurfaceCapabilities = true,
        )
        val second = AppKitWindowRuntimeDriverFactory { secondPort }.create(
            KadrePolicies.Default.resources,
            publicSurfaceCapabilities = true,
        )

        try {
            val firstWindow = assertNotNull(
                first.manager.requestWindow(WindowSpec(title = "first-surface"))
                    .appKitSuccessValue()
                    .await() as? WindowRequestOutcome.OpenedHere,
            ).window
            val secondWindow = assertNotNull(
                second.manager.requestWindow(WindowSpec(title = "second-surface"))
                    .appKitSuccessValue()
                    .await() as? WindowRequestOutcome.OpenedHere,
            ).window
            val firstResize = deterministicMetrics(LogicalSize(640.0, 360.0), 2.0)
            val secondResize = deterministicMetrics(LogicalSize(800.0, 450.0), 1.0)
            val firstRedrawCompletion = async(start = CoroutineStart.UNDISPATCHED) {
                firstWindow.surface.events.first { it is SurfaceEvent.RedrawRequested }
            }

            firstPort.emitSurfaceMetrics("first-surface", firstResize)
            secondPort.emitSurfaceMetrics("second-surface", secondResize)
            assertEquals(KadreResult.Success(Unit), firstWindow.surface.requestRedraw())
            withTimeout(2.seconds) {
                while (firstPort.requestedSurfaceRedrawGenerations != listOf(0L)) yield()
            }
            val wrongDriverAcknowledgement = async(start = CoroutineStart.UNDISPATCHED) {
                firstWindow.surface.events.first { it is SurfaceEvent.RedrawRequested }
            }
            secondPort.emitSurfaceRedrawConsumed("second-surface", 0L)
            secondPort.emitSurfaceMetrics("second-surface", secondResize)
            withTimeout(2.seconds) {
                secondWindow.surface.state.first { it.logicalSize == LogicalSize(800.0, 450.0) }
            }
            assertFalse(wrongDriverAcknowledgement.isCompleted)
            wrongDriverAcknowledgement.cancel()

            firstPort.emitSurfaceRedrawConsumed("first-surface", 0L)
            assertIs<SurfaceEvent.RedrawRequested>(withTimeout(2.seconds) { firstRedrawCompletion.await() })
            val secondFirstDriverRedraw = async(start = CoroutineStart.UNDISPATCHED) {
                firstWindow.surface.events.first { it is SurfaceEvent.RedrawRequested }
            }
            assertEquals(KadreResult.Success(Unit), firstWindow.surface.requestRedraw())
            withTimeout(2.seconds) {
                while (firstPort.requestedSurfaceRedrawGenerations != listOf(0L, 1L)) yield()
            }
            firstPort.emitSurfaceRedrawConsumed("first-surface", 1L)
            assertIs<SurfaceEvent.RedrawRequested>(withTimeout(2.seconds) { secondFirstDriverRedraw.await() })
            assertEquals(emptyList(), secondPort.requestedSurfaceRedrawGenerations)

            withTimeout(2.seconds) {
                firstWindow.surface.state.first { it.logicalSize == LogicalSize(640.0, 360.0) }
                secondWindow.surface.state.first { it.logicalSize == LogicalSize(800.0, 450.0) }
            }
            assertEquals(firstResize, firstWindow.surface.state.value.metrics())
            assertEquals(secondResize, secondWindow.surface.state.value.metrics())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun closingAWindowRejectsEveryLateSurfaceStimulus() = runBlocking {
        val port = DeterministicAppKitNativeWindowPort("late-surface")
        val driver = AppKitWindowRuntimeDriverFactory { port }.create(KadrePolicies.Default.resources)
        val resizeBeforeClose = deterministicMetrics(LogicalSize(640.0, 360.0), 2.0)
        val resizeAfterClose = deterministicMetrics(LogicalSize(800.0, 450.0), 1.0)

        try {
            val window = assertNotNull(
                driver.manager.requestWindow(WindowSpec(title = "late-surface"))
                    .appKitSuccessValue()
                    .await() as? WindowRequestOutcome.OpenedHere,
            ).window
            port.emitSurfaceMetrics("late-surface", resizeBeforeClose)
            withTimeout(2.seconds) {
                window.surface.state.first { it.logicalSize == LogicalSize(640.0, 360.0) }
            }

            port.emitNativeClosed("late-surface")
            withTimeout(2.seconds) {
                driver.manager.state.first { it.windows.isEmpty() }
            }
            port.forceLateSurfaceMetrics("late-surface", resizeAfterClose)
            yield()

            assertEquals(resizeBeforeClose, window.surface.state.value.metrics())
        } finally {
            driver.close()
        }
    }

    @Test
    fun closingAWindowRejectsEveryLateGeometryStimulus() = runBlocking {
        val port = DeterministicAppKitNativeWindowPort("late-geometry")
        val driver = AppKitWindowRuntimeDriverFactory { port }.create(
            resources = KadrePolicies.Default.resources,
            publicAppKitCapabilities = true,
            enabledWindowUpdateCapabilities = setOf(WindowProperty.Title, WindowProperty.OuterPosition),
        )
        val beforeClose = AppKitWindowGeometrySnapshot(
            contentSize = LogicalSize(640.0, 360.0),
            minimumSize = null,
            maximumSize = null,
            resizable = true,
            outerBounds = PhysicalRect(PhysicalPoint(-1_920, 120), PhysicalSize(1_920, 1_080)),
        )
        val afterClose = beforeClose.copy(
            outerBounds = PhysicalRect(PhysicalPoint(2_048, 240), PhysicalSize(2_560, 1_440)),
        )

        try {
            val outcome =
                driver.manager.requestWindow(WindowSpec(title = "late-geometry"))
                    .appKitSuccessValue()
                    .await()
            assertTrue(outcome is WindowRequestOutcome.OpenedHere, "unexpected window outcome: $outcome")
            val window = outcome.window
            val geometryEvents = mutableListOf<WindowEvent.GeometryChanged>()
            val geometryCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.filterIsInstance<WindowEvent.GeometryChanged>().collect(geometryEvents::add)
            }
            port.emitExternalGeometry("late-geometry", beforeClose)
            withTimeout(2.seconds) {
                window.state.first { it.outerBounds == beforeClose.outerBounds }
                while (geometryEvents.isEmpty()) yield()
            }
            assertEquals(beforeClose.outerBounds, geometryEvents.single().state.outerBounds)

            port.emitNativeClosed("late-geometry")
            withTimeout(2.seconds) {
                driver.manager.state.first { it.windows.isEmpty() }
            }
            port.forceLateGeometry("late-geometry", afterClose)
            yield()

            assertEquals(WindowPhase.Closed, window.state.value.phase)
            assertEquals(beforeClose.outerBounds, window.state.value.outerBounds)
            assertEquals(listOf(beforeClose.outerBounds), geometryEvents.map { it.state.outerBounds })
            geometryCollector.cancel()
        } finally {
            driver.close()
        }
    }

    @Test
    fun nativeSurfaceCallbackQueuesBehindTheSerializerWithoutWaitingForTheRuntimeOrAppKitOwner() = runBlocking {
        val serializerEntered = CountDownLatch(1)
        val releaseSerializer = CountDownLatch(1)
        val port = OwnerThreadAppKitNativeWindowPort("callback-isolation")
        val driver = AppKitWindowRuntimeDriverFactory { port }.create(
            KadrePolicies.Default.resources,
            beforeCommitDelivery = { spec ->
                if (spec.title == "serializer-barrier") {
                    serializerEntered.countDown()
                    check(releaseSerializer.await(2, TimeUnit.SECONDS))
                }
            },
        )

        try {
            val window = assertNotNull(
                driver.manager.requestWindow(WindowSpec(title = "callback-isolation"))
                    .appKitSuccessValue()
                    .await() as? WindowRequestOutcome.OpenedHere,
            ).window
            val blockedOpen = async(start = CoroutineStart.UNDISPATCHED) {
                driver.manager.requestWindow(WindowSpec(title = "serializer-barrier"))
                    .appKitSuccessValue()
            }
            assertTrue(serializerEntered.await(2, TimeUnit.SECONDS))
            val callback = port.submitOnOwnerThread {
                port.emitSurfaceMetrics(
                    "callback-isolation",
                    deterministicMetrics(LogicalSize(640.0, 360.0), 2.0),
                )
            }

            callback.get(2, TimeUnit.SECONDS)
            assertEquals(LogicalSize(320.0, 240.0), window.surface.state.value.logicalSize)
            releaseSerializer.countDown()
            withTimeout(2.seconds) {
                window.surface.state.first { it.logicalSize == LogicalSize(640.0, 360.0) }
            }
            blockedOpen.await()
            Unit
        } finally {
            releaseSerializer.countDown()
            driver.close()
            port.close()
        }
    }

    @Test
    fun inFlightRedrawAcknowledgementDoesNotDelayDriverTeardown() = runBlocking {
        val serializerEntered = CountDownLatch(1)
        val releaseSerializer = CountDownLatch(1)
        val port = OwnerThreadAppKitNativeWindowPort("redraw-teardown")
        val driver = AppKitWindowRuntimeDriverFactory { port }.create(
            KadrePolicies.Default.resources,
            publicSurfaceCapabilities = true,
            beforeCommitDelivery = { spec ->
                if (spec.title == "teardown-barrier") {
                    serializerEntered.countDown()
                    check(releaseSerializer.await(2, TimeUnit.SECONDS))
                }
            },
        )

        try {
            val window = assertNotNull(
                driver.manager.requestWindow(WindowSpec(title = "redraw-teardown"))
                    .appKitSuccessValue()
                    .await() as? WindowRequestOutcome.OpenedHere,
            ).window
            assertEquals(KadreResult.Success(Unit), window.surface.requestRedraw())
            withTimeout(2.seconds) {
                while (port.requestedSurfaceRedrawGenerations != listOf(0L)) yield()
            }
            val blockedOpen = async(start = CoroutineStart.UNDISPATCHED) {
                driver.manager.requestWindow(WindowSpec(title = "teardown-barrier"))
                    .appKitSuccessValue()
            }
            assertTrue(serializerEntered.await(2, TimeUnit.SECONDS))
            val acknowledgement = port.submitOnOwnerThread {
                port.emitSurfaceRedrawConsumed("redraw-teardown", 0L)
            }
            acknowledgement.get(2, TimeUnit.SECONDS)
            val close = port.submitOnOwnerThread(driver::close)

            close.get(2, TimeUnit.SECONDS)
            assertEquals(emptyList(), driver.manager.state.value.windows)
            assertEquals(SurfaceAttachmentState.Detached, window.surface.state.value.attachment)
            assertEquals(WindowPhase.Closed, window.state.value.phase)
            releaseSerializer.countDown()
            val blockedRequest = blockedOpen.await()
            assertEquals(
                WindowRequestOutcome.RequesterDetached,
                withTimeout(2.seconds) { blockedRequest.await() },
            )
            withTimeout(2.seconds) {
                while ("teardown-barrier" !in port.closedWindowTitles) yield()
            }
            assertEquals(emptyList(), driver.manager.state.value.windows)
            Unit
        } finally {
            releaseSerializer.countDown()
            driver.close()
            port.close()
        }
    }

    @Test
    fun nativeRedrawGenerationRejectsNegativeValues() {
        assertFailsWith<IllegalArgumentException> { SurfaceRedrawGeneration.fromNative(-1L) }
    }

    @Test
    fun driversKeepPeersStimuliAndTeardownSessionLocal() = runBlocking {
        val firstPort = DeterministicAppKitNativeWindowPort("first-session")
        val secondPort = DeterministicAppKitNativeWindowPort("second-session")
        val first = AppKitWindowRuntimeDriverFactory { firstPort }.create(KadrePolicies.Default.resources)
        val second = AppKitWindowRuntimeDriverFactory { secondPort }.create(KadrePolicies.Default.resources)

        try {
            first.manager.requestWindow(WindowSpec(title = "first-window")).appKitSuccessValue().await()
            second.manager.requestWindow(WindowSpec(title = "second-window")).appKitSuccessValue().await()

            assertEquals(listOf(AppKitWindowPeerId(0L)), firstPort.createdPeerIds)
            assertEquals(listOf(AppKitWindowPeerId(0L)), secondPort.createdPeerIds)

            assertFalse(firstPort.requestNativeClose("first-window"))
            assertEquals(1, first.manager.state.value.windows.size)
            assertEquals(1, second.manager.state.value.windows.size)

            firstPort.emitNativeClosed("first-window")

            withTimeout(2.seconds) {
                first.manager.state.first { state -> state.windows.isEmpty() }
                while (firstPort.closedWindowTitles != listOf("first-window")) yield()
            }

            assertEquals(emptyList(), first.manager.state.value.windows)
            assertEquals(1, second.manager.state.value.windows.size)
            assertEquals(listOf("first-window"), firstPort.closedWindowTitles)
            assertEquals(emptyList(), secondPort.closedWindowTitles)

            first.close()

            assertEquals(1, second.manager.state.value.windows.size)
            assertEquals(emptyList(), secondPort.closedWindowTitles)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun standaloneDriverDoesNotAcquireOrReleaseTheProcessLease() = runBlocking {
        val broker = AppKitProcessBroker()
        val lease = assertNotNull(broker.tryAcquireStandalone())
        val firstPort = DeterministicAppKitNativeWindowPort("standalone-first")
        val first = AppKitWindowRuntimeDriverFactory { firstPort }.create(KadrePolicies.Default.resources)

        first.manager.requestWindow(WindowSpec(title = "standalone-window")).appKitSuccessValue().await()
        first.close()

        // Driver teardown can drain asynchronously; the lease assertion belongs after the
        // deterministic port has observed the native close, not merely after close() returns.
        withTimeout(2.seconds) {
            while (firstPort.closedWindowTitles.toList() != listOf("standalone-window")) yield()
        }
        assertEquals(listOf("standalone-window"), firstPort.closedWindowTitles.toList())
        assertNull(broker.tryAcquireStandalone())

        lease.close()
        val replacementLease = assertNotNull(broker.tryAcquireStandalone())
        val secondPort = DeterministicAppKitNativeWindowPort("standalone-second")
        val second = AppKitWindowRuntimeDriverFactory { secondPort }.create(KadrePolicies.Default.resources)
        try {
            second.manager.requestWindow(WindowSpec(title = "replacement-window"))
                .appKitSuccessValue()
                .await()
            firstPort.emitNativeClosed("standalone-window")

            assertEquals(listOf(AppKitWindowPeerId(0L)), firstPort.createdPeerIds)
            assertEquals(listOf(AppKitWindowPeerId(0L)), secondPort.createdPeerIds)
            assertEquals(1, second.manager.state.value.windows.size)
            assertEquals(emptyList(), secondPort.closedWindowTitles)
        } finally {
            second.close()
            replacementLease.close()
        }
    }
}

private fun deterministicMetrics(logicalSize: LogicalSize, scaleFactor: Double): SurfaceMetrics =
    deterministicSurfaceSnapshot(logicalSize, scaleFactor).metrics

private fun org.graphiks.kadre.surface.SurfaceState.metrics(): SurfaceMetrics = SurfaceMetrics(
    logicalSize = logicalSize,
    physicalSize = physicalSize,
    scaleFactor = scaleFactor,
    safeAreaInsets = safeAreaInsets,
)

private class PassiveLifecycleTarget(
    initialState: LifecycleState,
) : AppKitLifecycleTarget {
    var state: LifecycleState = initialState
        private set

    override fun updateLifecycle(state: LifecycleState) {
        this.state = state
    }

    override fun detach() = Unit
}
