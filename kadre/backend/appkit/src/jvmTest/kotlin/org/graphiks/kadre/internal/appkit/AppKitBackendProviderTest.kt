@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.appkit

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSApplicationActivationPolicy
import org.graphiks.kffi.objc.NSButton
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSArray_arrayWithObject
import org.graphiks.kffi.objc.NSDragOperation
import org.graphiks.kffi.objc.NSPasteboard
import org.graphiks.kffi.objc.asNSDraggingDestination
import org.graphiks.kffi.objc.registeredDraggedTypes
import org.graphiks.kffi.objc.managed.ObjCManagedClass
import org.graphiks.kffi.objc.managed.ObjCMethodSignatures
import org.graphiks.kffi.objc.managed.ObjCStrongRef
import org.graphiks.kffi.objc.managed.retainStrong
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSDate_distantFuture
import org.graphiks.kffi.objc.NSDate_date
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSEventPhase
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.CGMomentumScrollPhase
import org.graphiks.kffi.objc.CGScrollEventUnit
import org.graphiks.kffi.objc.CGScrollPhase
import org.graphiks.kffi.objc.CGWindowLevelForKey
import org.graphiks.kffi.objc.CGWindowLevelKey
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowButton
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.appkit.AppKitScrollWheelEvent
import org.graphiks.kffi.objc.appkit.postScrollWheelEvent
import org.graphiks.kffi.objc.nextEventMatchingMask_untilDate_inMode_dequeue
import org.graphiks.kadre.application.KadreApplication
import org.graphiks.kadre.application.KadreApplicationFactory
import org.graphiks.kadre.application.KadreLifecycle
import org.graphiks.kadre.application.KadreScope
import org.graphiks.kadre.application.KadreSession
import org.graphiks.kadre.application.SystemSignal
import org.graphiks.kadre.application.MemoryPressureLevel
import org.graphiks.kadre.application.SessionOutcome
import org.graphiks.kadre.application.SessionStopReason
import org.graphiks.kadre.capture.CaptureCapabilities
import org.graphiks.kadre.capture.CaptureCursorMode
import org.graphiks.kadre.capture.CaptureManager
import org.graphiks.kadre.capture.CapturePermissionScope
import org.graphiks.kadre.capture.CapturePermissionState
import org.graphiks.kadre.capture.CaptureRequest
import org.graphiks.kadre.capture.CaptureSession
import org.graphiks.kadre.capture.CaptureSourceKind
import org.graphiks.kadre.capture.CaptureTarget
import org.graphiks.kadre.capture.CaptureSources
import org.graphiks.kadre.capture.CaptureTargetConstraints
import org.graphiks.kadre.capture.PixelFormat
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResourceKind
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.display.DisplayInventory
import org.graphiks.kadre.display.DisplayManager
import org.graphiks.kadre.input.DeviceInventory
import org.graphiks.kadre.input.DeviceLifecycleEvent
import org.graphiks.kadre.input.DeviceManager
import org.graphiks.kadre.input.GamepadEffect
import org.graphiks.kadre.input.GamepadButton
import org.graphiks.kadre.input.GamepadButtonValue
import org.graphiks.kadre.input.GamepadCapabilities
import org.graphiks.kadre.input.GamepadDescriptor
import org.graphiks.kadre.input.GamepadEvent
import org.graphiks.kadre.input.GamepadMapping
import org.graphiks.kadre.input.GamepadRoutingState
import org.graphiks.kadre.input.GamepadState
import org.graphiks.kadre.input.InputDeviceDescriptor
import org.graphiks.kadre.input.InputDeviceKind
import org.graphiks.kadre.internal.runtime.DisplayPort
import org.graphiks.kadre.internal.runtime.DisplayPortDisplay
import org.graphiks.kadre.internal.runtime.DisplayPortMode
import org.graphiks.kadre.internal.runtime.DisplayPortSnapshot
import org.graphiks.kadre.internal.runtime.CapturePort
import org.graphiks.kadre.internal.runtime.CapturePortReservation
import org.graphiks.kadre.internal.runtime.CapturePortSource
import org.graphiks.kadre.internal.runtime.CapturePortSourceKey
import org.graphiks.kadre.internal.runtime.CapturePortSnapshot
import org.graphiks.kadre.internal.runtime.CapturePortTarget
import org.graphiks.kadre.internal.runtime.GamepadPort
import org.graphiks.kadre.internal.runtime.GamepadPortEffect
import org.graphiks.kadre.internal.runtime.GamepadPortEvent
import org.graphiks.kadre.internal.runtime.GamepadPortGamepad
import org.graphiks.kadre.internal.runtime.GamepadPortRouting
import org.graphiks.kadre.internal.runtime.InputDevicePort
import org.graphiks.kadre.internal.runtime.InputDevicePortDevice
import org.graphiks.kadre.internal.runtime.InputDevicePortEvent
import org.graphiks.kadre.internal.runtime.RawInputPort
import org.graphiks.kadre.internal.runtime.RawInputPortInput
import org.graphiks.kadre.internal.runtime.RawInputPortLease
import org.graphiks.kadre.internal.runtime.RawInputPortLeaseEvent
import org.graphiks.kadre.internal.runtime.desktop.DesktopBackendKind
import org.graphiks.kadre.internal.runtime.desktop.DesktopBackendProvider
import org.graphiks.kadre.internal.runtime.desktop.DesktopRunRequest
import org.graphiks.kadre.input.InputEvent
import org.graphiks.kadre.input.DropOfferState
import org.graphiks.kadre.input.DropOfferTerminationReason
import org.graphiks.kadre.input.RawInputAccess
import org.graphiks.kadre.input.RawInputUnit
import org.graphiks.kadre.interaction.InteractionAction
import org.graphiks.kadre.interaction.InteractionEvent
import org.graphiks.kadre.interaction.InteractionHandler
import org.graphiks.kadre.input.InputStateResetReason
import org.graphiks.kadre.input.KeyState
import org.graphiks.kadre.input.PhysicalKey
import org.graphiks.kadre.platform.desktop.DesktopNativeWindowHandle
import org.graphiks.kadre.platform.desktop.withDesktopHandle
import org.graphiks.kadre.policy.ContinuousDelivery
import org.graphiks.kadre.policy.ContinuousOverflowAction
import org.graphiks.kadre.policy.CollectorOverflowAction
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.policy.KadrePolicy
import org.graphiks.kadre.policy.SlowCollectorCancellationException
import org.graphiks.kadre.surface.CursorStyle
import org.graphiks.kadre.surface.HitTestingMode
import org.graphiks.kadre.surface.InputDefaultBehavior
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.surface.PhysicalPoint
import org.graphiks.kadre.surface.PhysicalRect
import org.graphiks.kadre.surface.PhysicalSize
import org.graphiks.kadre.surface.PropertyChange
import org.graphiks.kadre.surface.SurfaceAttachmentState
import org.graphiks.kadre.surface.SurfaceAppearance
import org.graphiks.kadre.surface.SurfaceContrast
import org.graphiks.kadre.surface.SurfaceEvent
import org.graphiks.kadre.surface.SurfaceFocus
import org.graphiks.kadre.surface.SurfaceOcclusion
import org.graphiks.kadre.surface.SurfaceProperty
import org.graphiks.kadre.surface.SurfaceState
import org.graphiks.kadre.surface.SurfaceTheme
import org.graphiks.kadre.surface.SurfaceUpdate
import org.graphiks.kadre.surface.SurfaceUpdateOutcome
import org.graphiks.kadre.window.FullscreenKind
import org.graphiks.kadre.window.FullscreenMode
import org.graphiks.kadre.window.LogicalSizeRange
import org.graphiks.kadre.window.Window
import org.graphiks.kadre.window.WindowAttention
import org.graphiks.kadre.window.WindowCloseDecision
import org.graphiks.kadre.window.WindowCloseOutcome
import org.graphiks.kadre.window.WindowCloseResponseOutcome
import org.graphiks.kadre.window.WindowCreationMode
import org.graphiks.kadre.window.WindowDecorations
import org.graphiks.kadre.window.WindowEvent
import org.graphiks.kadre.window.WindowLevel
import org.graphiks.kadre.window.WindowManager
import org.graphiks.kadre.window.WindowPhase
import org.graphiks.kadre.window.WindowProperty
import org.graphiks.kadre.window.WindowRequestOutcome
import org.graphiks.kadre.window.WindowRequestState
import org.graphiks.kadre.window.WindowSpec
import org.graphiks.kadre.window.WindowSystemButtons
import org.graphiks.kadre.window.WindowUpdate
import org.graphiks.kadre.window.WindowUpdateOutcome
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

class AppKitBackendProviderTest {
    @BeforeTest
    fun installProcessMainDispatcher() {
        // The tests approximate the owned root scope's main dispatcher with
        // Dispatchers.Main stood up on the Default pool. Production wires no Main at
        // all: the desktop facade owns a dedicated single-thread dispatcher per run and
        // hands it to the boot (RuntimeBootRequest.mainDispatcher).
        Dispatchers.setMain(Dispatchers.Default)
    }

    @AfterTest
    fun resetProcessMainDispatcher() {
        Dispatchers.resetMain()
    }

    /**
     * Runs one ownership-first proof session: [exercise] runs inside the booted application,
     * then the helper closes whatever windows remain and requests the stop, so the owned OS
     * loop returns and the session tears down. Returns the session's outcome; asserts made
     * after the call observe the fully torn-down process (ports closed, drivers released).
     */
    private fun runStandaloneProof(
        provider: AppKitBackendProvider,
        policy: KadrePolicy = KadrePolicies.Default,
        exercise: suspend KadreScope.() -> Unit,
    ): SessionOutcome {
        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    KadreApplication {
                        try {
                            exercise()
                        } finally {
                            windows.state.value.windows.forEach { window ->
                                if (window.state.value.phase != WindowPhase.Closed) {
                                    window.close().appKitSuccessValue()
                                    withTimeout(5.seconds) {
                                        window.state.first { it.phase == WindowPhase.Closed }
                                    }
                                }
                            }
                            requestStop()
                        }
                    }
                },
                policy = policy,
            ),
        )
        return assertIs<KadreResult.Success<SessionOutcome>>(result).value
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
        org.graphiks.kffi.objc.PlatformAvailability::class,
    )
    @Test
    fun standalonePublicSessionPublishesExclusiveFullscreenAfterDisplayEnumerationWithoutCapture() {
        val displayNative = ProviderExclusiveDisplayNative()
        var captureAttempts = 0
        val broker = AppKitProcessBroker(
            displayBrokerFactory = { AppKitDisplayBroker(displayNative) },
            exclusiveDisplayBridge = object : AppKitExclusiveDisplayBridge {
                override val availability: AppKitExclusiveBridgeAvailability = AppKitExclusiveBridgeAvailability.Available

                override fun open(displayKey: Long, modeKey: Long): AppKitExclusiveDisplayOpenResult {
                    captureAttempts += 1
                    error("the capability proof must not capture a display")
                }
            },
        )
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = StandaloneLoopNativeApplication(),
            broker = broker,
            windowDriverFactory = AppKitWindowRuntimeDriverFactory {
                DeterministicAppKitNativeWindowPort("public-exclusive-capability")
            },
            displayPortFactory = broker::openDisplayPort,
            availability = { true },
        )

        runStandaloneProof(provider) {
            assertIs<DisplayInventory.Enumerated>(displays.requestAccess().appKitSuccessValue().inventory)

            val window = assertIs<WindowRequestOutcome.OpenedHere>(
                withTimeout(2.seconds) {
                    windows.requestWindow(WindowSpec(title = "public-exclusive-capability"))
                        .appKitSuccessValue()
                        .await()
                },
            ).window
            assertEquals(
                Capability.Supported(
                    setOf(FullscreenKind.Borderless, FullscreenKind.Exclusive),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.fullscreen,
            )
            assertEquals(0, captureAttempts)
        }
    }

    @Test
    fun standaloneSessionRoutesUserAttentionThroughTheNativeBroker() {
        val native = StandaloneLoopNativeApplication()
        val provider = AppKitBackendProvider.forTesting(
            native,
            AppKitProcessBroker(),
            AppKitWindowRuntimeDriverFactory { DeterministicAppKitNativeWindowPort("attention-standalone") },
        ) { true }

        runStandaloneProof(provider) {
            val window = assertIs<WindowRequestOutcome.OpenedHere>(
                windows.requestWindow(WindowSpec(title = "attention-standalone")).appKitSuccessValue().await(),
            ).window

            assertEquals(
                Capability.Supported(
                    setOf(WindowAttention.None, WindowAttention.Informational, WindowAttention.Critical),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.attention,
            )
            assertEquals(KadreResult.Success(Unit), window.requestAttention(WindowAttention.Critical))
            assertEquals(listOf(WindowAttention.Critical), native.attentionRequests)
        }
        assertEquals(listOf(1L), native.cancelledAttentionTokens)
    }

    @Test
    fun discoveryAndAvailabilityDoNotTouchTheNativeBridge() {
        val providers = ServiceLoader.load(DesktopBackendProvider::class.java).toList()
        val provider = providers.single { it.backend == DesktopBackendKind.AppKit }

        assertEquals(isMacOs(), provider.isAvailable())
    }

    @Test
    fun runRejectsInvalidHostStateBeforeFactoryCreation() {
        var factoryInvoked = false
        val native = RecordingNativeApplication(mainThread = false)
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }
        val factory = KadreApplicationFactory {
            factoryInvoked = true
            KadreApplication { }
        }

        assertEquals(
            KadreResult.Failure(KadreFailure.InvalidRequest("options")),
            provider.run(DesktopRunRequest(factory, KadrePolicies.Default)),
        )
        assertFalse(factoryInvoked)
        assertEquals(0, native.runCount)
    }

    @Test
    fun privateWindowDriversDoNotReplaceThePublicSessionOwnedManager() {
        val publicPort = DeterministicAppKitNativeWindowPort("public-session")
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = StandaloneLoopNativeApplication(),
            broker = AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { publicPort },
        ) { true }
        val first = AppKitWindowRuntimeDriverFactory {
            DeterministicAppKitNativeWindowPort("private-first")
        }.create(KadrePolicies.Default.resources)
        val second = AppKitWindowRuntimeDriverFactory {
            DeterministicAppKitNativeWindowPort("private-second")
        }.create(KadrePolicies.Default.resources)

        try {
            runStandaloneProof(provider) {
                assertNotSame(first.manager, windows)
                assertNotSame(second.manager, windows)
                assertEquals("RuntimeWindowManager", windows::class.simpleName)
                assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "public-owned"))
                        .appKitSuccessValue()
                        .await(),
                )
                assertEquals(listOf("public-owned"), publicPort.createdWindowTitles)
                assertEquals(emptyList(), first.manager.state.value.windows)
                assertEquals(emptyList(), second.manager.state.value.windows)
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun publicAppKitSessionCancelsAPendingRequestWithoutLeavingNativeOrManagerResidue() {
        val preparationStarted = CountDownLatch(1)
        val allowPreparation = CountDownLatch(1)
        val port = DeterministicAppKitNativeWindowPort(
            name = "public-cancellation",
            beforeCreateWindow = {
                preparationStarted.countDown()
                check(allowPreparation.await(2, TimeUnit.SECONDS))
            },
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                assertEquals(
                    Capability.Supported(setOf(WindowCreationMode.OpenedHere), FeatureAvailability.Available),
                    windows.state.value.capabilities.requestWindow,
                )
                val request = windows.requestWindow(WindowSpec(title = "cancel-before-commit")).appKitSuccessValue()
                assertEquals(WindowRequestState.Pending, request.state.value)
                assertTrue(preparationStarted.await(2, TimeUnit.SECONDS))

                assertEquals(
                    org.graphiks.kadre.window.WindowCancellationOutcome.CancellationRequested,
                    request.cancel(),
                )
                allowPreparation.countDown()

                assertEquals(WindowRequestOutcome.Cancelled, withTimeout(2.seconds) { request.await() })
                withTimeout(2.seconds) {
                    while (port.closedWindowTitles != listOf("cancel-before-commit")) yield()
                }
                assertEquals(emptyList(), windows.state.value.windows)
        }
        allowPreparation.countDown()
    }

    @Test
    fun publicAppKitSessionKeepsAdmissionOrderAndMovesPrimaryOnlyAfterClosure() {
        val port = DeterministicAppKitNativeWindowPort("public-membership")
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val first = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "first")).appKitSuccessValue().await(),
                ).window
                val second = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "second")).appKitSuccessValue().await(),
                ).window

                assertEquals(listOf(first, second), windows.state.value.windows)
                assertSame(first, windows.state.value.primary)
                assertEquals(
                    Capability.Supported(Unit, FeatureAvailability.Available),
                    first.capabilities.value.title,
                )
                assertIs<Capability.Unsupported>(first.surface.capabilities.value.platformAccess)

                first.close()
                val afterClose = withTimeout(2.seconds) {
                    windows.state.first { it.windows == listOf(second) }
                }

                assertEquals(WindowPhase.Closed, first.state.value.phase)
                assertEquals(listOf(second), afterClose.windows)
                assertSame(second, afterClose.primary)
        }
    }

    @Test
    fun publicAppKitSurfacePublishesSnapshotBeforeEventsAndCoalescesRedrawBursts() {
        val initial = deterministicSurfaceSnapshot(
            logicalSize = LogicalSize(300.0, 200.0),
            scaleFactor = 2.0,
        ).copy(
            focus = SurfaceFocus.Focused,
            visibility = org.graphiks.kadre.surface.SurfaceVisibility.Hidden,
            occlusion = SurfaceOcclusion.Occluded,
            appearance = SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.Normal),
        )
        val port = DeterministicAppKitNativeWindowPort(
            name = "public-surface-ordering",
            initialSurfaceSnapshot = initial,
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "surface-ordering"))
                        .appKitSuccessValue()
                        .await(),
                ).window
                val surface = window.surface
                val initialState = surface.state.value
                assertEquals(SurfaceAttachmentState.Attached, initialState.attachment)
                assertEquals(initial.metrics.logicalSize, initialState.logicalSize)
                assertEquals(initial.metrics.physicalSize, initialState.physicalSize)
                assertEquals(initial.metrics.scaleFactor, initialState.scaleFactor)
                assertEquals(initial.metrics.safeAreaInsets, initialState.safeAreaInsets)
                assertEquals(initial.focus, initialState.focus)
                assertEquals(initial.visibility, initialState.visibility)
                assertEquals(initial.occlusion, initialState.occlusion)
                assertEquals(initial.appearance, initialState.appearance)

                val events = Channel<SurfaceEvent>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    surface.events.collect(events::send)
                }
                try {
                    val resized = deterministicSurfaceSnapshot(
                        logicalSize = LogicalSize(420.0, 260.0),
                        scaleFactor = 1.5,
                    ).metrics
                    port.emitSurfaceMetrics("surface-ordering", resized)
                    val metricsEvent = withTimeout(2.seconds) {
                        assertIs<SurfaceEvent.MetricsChanged>(events.receive())
                    }
                    assertEquals(metricsEvent.state, surface.state.value)
                    assertEquals(resized.logicalSize, metricsEvent.state.logicalSize)
                    assertEquals(resized.physicalSize, metricsEvent.state.physicalSize)
                    assertTrue(metricsEvent.state.revision.value > initialState.revision.value)

                    port.emitSurfaceFocus("surface-ordering", SurfaceFocus.Unfocused)
                    val focusEvent = withTimeout(2.seconds) {
                        assertIs<SurfaceEvent.FocusChanged>(events.receive())
                    }
                    assertEquals(focusEvent.state, surface.state.value)
                    assertEquals(SurfaceFocus.Unfocused, focusEvent.state.focus)
                    assertTrue(focusEvent.state.revision.value > metricsEvent.state.revision.value)

                    repeat(8) {
                        assertEquals(KadreResult.Success(Unit), surface.requestRedraw())
                    }
                    withTimeout(2.seconds) {
                        while (port.requestedSurfaceRedrawGenerations != listOf(0L)) yield()
                    }
                    port.emitSurfaceRedrawConsumed("surface-ordering", 0L)
                    val redrawEvent = withTimeout(2.seconds) {
                        assertIs<SurfaceEvent.RedrawRequested>(events.receive())
                    }
                    assertEquals(surface.state.value.revision, redrawEvent.stateRevision)
                    yield()
                    assertTrue(events.tryReceive().isFailure)
                } finally {
                    collector.cancel()
                }
        }
    }

    @Test
    fun publicAppKitSurfacePublishesAppearanceStateBeforeItsEventAndIgnoresLateCallbacks() {
        val port = DeterministicAppKitNativeWindowPort(
            name = "public-surface-appearance",
            initialSurfaceSnapshot = deterministicSurfaceSnapshot().copy(
                appearance = SurfaceAppearance(SurfaceTheme.Light, SurfaceContrast.Normal),
            ),
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "surface-appearance"))
                        .appKitSuccessValue()
                        .await(),
                ).window
                val surface = window.surface
                val events = Channel<Pair<SurfaceEvent, SurfaceState>>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    surface.events.collect { event ->
                        events.send(event to surface.state.value)
                    }
                }
                try {
                    val appearance = SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.High)
                    port.emitSurfaceAppearance("surface-appearance", appearance)

                    val (received, stateAtEventPublication) = withTimeout(2.seconds) { events.receive() }
                    val event = assertIs<SurfaceEvent.AppearanceChanged>(received)
                    assertEquals(appearance, event.state.appearance)
                    assertEquals(event.state, stateAtEventPublication)

                    port.emitSurfaceAppearance("surface-appearance", appearance)
                    yield()
                    assertTrue(events.tryReceive().isFailure)

                    window.close().appKitSuccessValue()
                    val terminal = withTimeout(2.seconds) {
                        surface.state.first { it.attachment == SurfaceAttachmentState.Detached }
                    }
                    port.forceLateSurfaceAppearance(
                        "surface-appearance",
                        SurfaceAppearance(SurfaceTheme.Light, SurfaceContrast.Normal),
                    )
                    yield()
                    assertEquals(terminal, surface.state.value)
                    assertTrue(events.tryReceive().isFailure)
                } finally {
                    collector.cancel()
                }
        }
    }

    @Test
    fun publicAppKitSurfaceIgnoresLateNativeValuesAfterTerminalClose() {
        val port = DeterministicAppKitNativeWindowPort(
            name = "public-surface-terminal",
            initialSurfaceSnapshot = deterministicSurfaceSnapshot().copy(
                focus = SurfaceFocus.Unfocused,
            ),
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "surface-terminal"))
                        .appKitSuccessValue()
                        .await(),
                ).window
                val surface = window.surface
                val events = async(start = CoroutineStart.UNDISPATCHED) { surface.events.toList() }

                port.emitSurfaceFocus("surface-terminal", SurfaceFocus.Focused)
                withTimeout(2.seconds) { surface.state.first { it.focus == SurfaceFocus.Focused } }
                // AppKit may publish the terminal callback either before or after the close
                // dispatch returns. The assertion below verifies the invariant this test owns:
                // no late native surface value can revive the already terminal surface.
                window.close().appKitSuccessValue()
                val terminal = withTimeout(2.seconds) {
                    surface.state.first { it.attachment == SurfaceAttachmentState.Detached }
                }
                val terminalEvents = withTimeout(2.seconds) { events.await() }

                val lateMetrics = deterministicSurfaceSnapshot(
                    logicalSize = LogicalSize(999.0, 777.0),
                    scaleFactor = 1.0,
                ).metrics
                port.forceLateSurfaceMetrics("surface-terminal", lateMetrics)
                yield()

                assertEquals(terminal, surface.state.value)
                assertEquals(1, terminalEvents.size)
                assertIs<SurfaceEvent.FocusChanged>(terminalEvents.single())
                assertEquals(
                    KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface)),
                    surface.requestRedraw(),
                )
        }
    }

    @Test
    fun publicAppKitWindowStateCommitsSupportedTransparencyAndLeavesUnsupportedPropertiesUnavailable() {
        val port = DeterministicAppKitNativeWindowPort("public-effective-state")
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
            fullscreenAvailability = AppKitFullscreenAvailability("10.7.0"),
            displayAvailability = AppKitDisplayAvailability("26.0"),
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(
                        WindowSpec(
                            title = "effective",
                            contentSize = LogicalSize(320.0, 180.0),
                            minimumSize = LogicalSize(100.0, 80.0),
                            maximumSize = LogicalSize(640.0, 360.0),
                            level = WindowLevel.Floating,
                            transparent = true,
                        ),
                    ).appKitSuccessValue().await(),
                ).window

                assertEquals("effective", window.state.value.title)
                assertEquals(LogicalSize(320.0, 180.0), window.state.value.contentSize)
                assertEquals(LogicalSize(100.0, 80.0), window.state.value.minimumSize)
                assertEquals(LogicalSize(640.0, 360.0), window.state.value.maximumSize)
                assertEquals(FullscreenMode.Windowed, window.state.value.fullscreen)
                assertEquals(WindowDecorations.System, window.state.value.decorations)
                assertEquals(WindowSystemButtons.All, window.state.value.systemButtons)
                assertEquals(WindowLevel.Floating, window.state.value.level)
                assertTrue(window.state.value.transparent)
                assertFalse(window.state.value.blurBehind)
                assertFalse(window.state.value.contentProtection)

                val windowCapabilities = window.capabilities.value
                assertEquals(
                    Capability.Supported(Unit, FeatureAvailability.Available),
                    windowCapabilities.title,
                )
                assertEquals(
                    Capability.Supported(
                        setOf(WindowDecorations.System, WindowDecorations.Borderless),
                        FeatureAvailability.Available,
                    ),
                    windowCapabilities.decorations,
                )
                assertEquals(
                    Capability.Supported(
                        setOf(
                            WindowSystemButtons.All,
                            WindowSystemButtons.CloseOnly,
                            WindowSystemButtons.None,
                        ),
                        FeatureAvailability.Available,
                    ),
                    windowCapabilities.systemButtons,
                )
                assertEquals(
                    Capability.Supported(
                        setOf(WindowLevel.Normal, WindowLevel.Floating, WindowLevel.Modal),
                        FeatureAvailability.Available,
                    ),
                    windowCapabilities.level,
                )
                assertEquals(
                    Capability.Supported(
                        setOf(FullscreenKind.Borderless),
                        FeatureAvailability.Available,
                    ),
                    windowCapabilities.fullscreen,
                )
                assertEquals(
                    Capability.Supported(Unit, FeatureAvailability.Available),
                    windowCapabilities.transparency,
                )
                assertEquals(
                    Capability.Supported(Unit, FeatureAvailability.Available),
                    windowCapabilities.outerPosition,
                )
                listOf<Capability<*>>(
                    windowCapabilities.blurBehind,
                    windowCapabilities.icon,
                    windowCapabilities.attention,
                    windowCapabilities.contentProtection,
                ).forEach { capability -> assertIs<Capability.Unsupported>(capability) }
                assertIs<Capability.Supported<*>>(windowCapabilities.contentSize)
                assertIs<Capability.Supported<*>>(windowCapabilities.minimumSize)
                assertIs<Capability.Supported<*>>(windowCapabilities.maximumSize)
                assertIs<Capability.Supported<*>>(windowCapabilities.resizable)
                assertIs<Capability.Supported<*>>(windowCapabilities.closeInterception)
                assertIs<Capability.Supported<*>>(windowCapabilities.platformAccess)

                val surfaceCapabilities = window.surface.capabilities.value
                listOf<Capability<*>>(
                    surfaceCapabilities.cursor,
                    surfaceCapabilities.customCursor,
                    surfaceCapabilities.pointerCapture,
                    surfaceCapabilities.hitTesting,
                    surfaceCapabilities.inputDefaultBehavior,
                    surfaceCapabilities.armedInteractions,
                    surfaceCapabilities.platformAccess,
                ).forEach { capability -> assertIs<Capability.Unsupported>(capability) }
                assertEquals(
                    Capability.Supported(
                        setOf(
                            org.graphiks.kadre.interaction.InteractionKind.BeginWindowMove,
                            org.graphiks.kadre.interaction.InteractionKind.AcceptDrop,
                        ),
                        FeatureAvailability.Available,
                    ),
                    surfaceCapabilities.handlerInteractions,
                )
                val stateBeforeUnsupportedUpdate = window.surface.state.value
                val unsupportedUpdate = assertIs<SurfaceUpdateOutcome.PartiallyApplied>(
                    window.surface.apply(
                        SurfaceUpdate(
                            cursor = PropertyChange.Set(CursorStyle.Hidden),
                            hitTesting = PropertyChange.Set(HitTestingMode.Disabled),
                            inputDefaultBehavior = PropertyChange.Set(
                                InputDefaultBehavior.SuppressWhenPossible,
                            ),
                        ),
                    ).appKitSuccessValue(),
                )
                assertEquals(
                    setOf(SurfaceProperty.Cursor, SurfaceProperty.HitTesting, SurfaceProperty.InputDefaultBehavior),
                    unsupportedUpdate.rejected.map { it.field }.toSet(),
                )
                unsupportedUpdate.rejected.forEach { rejected ->
                    assertEquals(
                        KadreFailure.Unsupported(KadreOperation.UpdateSurface),
                        rejected.failure,
                    )
                }
                assertEquals(stateBeforeUnsupportedUpdate, unsupportedUpdate.state)
                assertEquals(stateBeforeUnsupportedUpdate, window.surface.state.value)
                assertEquals(
                    KadreResult.Success(Unit),
                    window.surface.requestRedraw(),
                )
                val inputCapabilities = window.surface.input.state.value.capabilities
                assertEquals(FeatureAvailability.Unsupported, inputCapabilities.keyboard)
                assertEquals(FeatureAvailability.Unsupported, inputCapabilities.pointer)
                assertEquals(FeatureAvailability.Unsupported, inputCapabilities.touch)
                assertEquals(
                    KadreFailure.Unsupported(KadreOperation.GestureInput),
                    assertIs<Capability.Unsupported>(inputCapabilities.gestures).failure,
                )
                assertEquals(FeatureAvailability.Available, inputCapabilities.dragAndDrop)
                assertIs<Capability.Unsupported>(inputCapabilities.textInput)
                assertIs<Capability.Unsupported>(inputCapabilities.rawInput)
                Unit
        }
    }

    @Test
    fun publicAppKitWindowDefersNativeCloseAndUsesTheFirstApplicationResponse() {
        val nativeCloseStarted = CountDownLatch(1)
        val allowNativeClose = CountDownLatch(1)
        val port = DeterministicAppKitNativeWindowPort(
            "public-native-close",
            beforeCloseWindow = {
                nativeCloseStarted.countDown()
                check(allowNativeClose.await(2, TimeUnit.SECONDS))
            },
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "intercepted")).appKitSuccessValue().await(),
                ).window
                val rejectedEvent = async(start = CoroutineStart.UNDISPATCHED) {
                    window.events.filterIsInstance<WindowEvent.CloseRequested>().first()
                }

                assertFalse(port.requestNativeClose("intercepted"))
                val rejected = withTimeout(2.seconds) { rejectedEvent.await() }
                assertEquals(
                    WindowCloseResponseOutcome.KeptOpen,
                    window.respondToCloseRequest(rejected.requestId, WindowCloseDecision.Reject).appKitSuccessValue(),
                )
                assertEquals(WindowPhase.Open, window.state.value.phase)
                assertEquals(emptyList(), port.closedWindowTitles)

                val acceptedEvent = async(start = CoroutineStart.UNDISPATCHED) {
                    window.events.filterIsInstance<WindowEvent.CloseRequested>().first()
                }
                assertFalse(port.requestNativeClose("intercepted"))
                val accepted = withTimeout(2.seconds) { acceptedEvent.await() }
                val response = assertIs<WindowCloseResponseOutcome.Closing>(
                    window.respondToCloseRequest(accepted.requestId, WindowCloseDecision.Accept).appKitSuccessValue(),
                )
                assertTrue(nativeCloseStarted.await(2, TimeUnit.SECONDS))
                assertEquals(
                    WindowCloseResponseOutcome.Closing(response.operationId),
                    window.respondToCloseRequest(accepted.requestId, WindowCloseDecision.Accept).appKitSuccessValue(),
                )
                assertEquals(
                    WindowCloseResponseOutcome.AlreadyResolved,
                    window.respondToCloseRequest(accepted.requestId, WindowCloseDecision.Reject).appKitSuccessValue(),
                )

                allowNativeClose.countDown()
                withTimeout(2.seconds) { window.state.first { it.phase == WindowPhase.Closed } }
                assertEquals(listOf("intercepted"), port.closedWindowTitles)
                assertEquals(listOf("intercepted"), port.windowWillCloseTitles)
                val afterClose = withTimeout(2.seconds) {
                    windows.state.first { it.windows.isEmpty() }
                }
                assertEquals(emptyList(), afterClose.windows)
        }
        allowNativeClose.countDown()
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun repeatedNativeCloseCallbacksStayCoalescedUntilThePendingRequestIsRejected() {
        val blockerCloseStarted = CountDownLatch(1)
        val allowBlockerClose = CountDownLatch(1)
        val betweenCallbacksStarted = CountDownLatch(1)
        val allowBetweenCallbacks = CountDownLatch(1)
        val port = DeterministicAppKitNativeWindowPort(
            name = "coalesced-native-close",
            beforeCloseWindow = { title ->
                if (title == "blocker") {
                    blockerCloseStarted.countDown()
                    check(allowBlockerClose.await(2, TimeUnit.SECONDS))
                }
            },
        )
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }
        val closeRequests = Channel<WindowEvent.CloseRequested>(Channel.UNLIMITED)
        var collector: kotlinx.coroutines.Job? = null

        try {
            runStandaloneProof(provider) {
                val windows = windows
                val blocker = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "blocker")).appKitSuccessValue().await(),
                ).window
                val target = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "target")).appKitSuccessValue().await(),
                ).window
                collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    target.events.filterIsInstance<WindowEvent.CloseRequested>().collect(closeRequests::send)
                }

                assertIs<WindowCloseOutcome.Accepted>(blocker.close().appKitSuccessValue())
                assertTrue(blockerCloseStarted.await(2, TimeUnit.SECONDS))
                assertFalse(port.requestNativeClose("target"))
                val betweenCallbacks = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    target.withDesktopHandle {
                        betweenCallbacksStarted.countDown()
                        check(allowBetweenCallbacks.await(2, TimeUnit.SECONDS))
                    }
                }
                assertFalse(port.requestNativeClose("target"))

                allowBlockerClose.countDown()
                val first = withTimeout(2.seconds) { closeRequests.receive() }
                assertTrue(betweenCallbacksStarted.await(2, TimeUnit.SECONDS))
                assertEquals(
                    WindowCloseResponseOutcome.KeptOpen,
                    target.respondToCloseRequest(first.requestId, WindowCloseDecision.Reject).appKitSuccessValue(),
                )
                val afterCallbacks = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    target.withDesktopHandle { }
                }
                allowBetweenCallbacks.countDown()
                assertEquals(KadreResult.Success(Unit), betweenCallbacks.await())
                assertEquals(KadreResult.Success(Unit), afterCallbacks.await())
                assertNull(closeRequests.tryReceive().getOrNull())

                assertFalse(port.requestNativeClose("target"))
                val accepted = withTimeout(2.seconds) { closeRequests.receive() }
                assertIs<WindowCloseResponseOutcome.Closing>(
                    target.respondToCloseRequest(accepted.requestId, WindowCloseDecision.Accept).appKitSuccessValue(),
                )
                withTimeout(2.seconds) { target.state.first { it.phase == WindowPhase.Closed } }
                Unit
            }
        } finally {
            allowBlockerClose.countDown()
            allowBetweenCallbacks.countDown()
            collector?.cancel()
            closeRequests.close()
        }
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun forcedNativeTerminalWinsBeforeAQueuedRejectResponse() {
        val port = DeterministicAppKitNativeWindowPort("forced-native-terminal")
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = StandaloneLoopNativeApplication(),
            broker = AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }
        val leaseStarted = CountDownLatch(1)
        val allowLeaseToReturn = CountDownLatch(1)

        runStandaloneProof(provider) {
            val windows = windows
            val window = assertIs<WindowRequestOutcome.OpenedHere>(
                windows.requestWindow(WindowSpec(title = "forced")).appKitSuccessValue().await(),
            ).window
            val closeRequested = async(start = CoroutineStart.UNDISPATCHED) {
                window.events.filterIsInstance<WindowEvent.CloseRequested>().first()
            }
            assertFalse(port.requestNativeClose("forced"))
            val request = withTimeout(2.seconds) { closeRequested.await() }
            val lease = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                window.withDesktopHandle {
                    leaseStarted.countDown()
                    check(allowLeaseToReturn.await(2, TimeUnit.SECONDS))
                }
            }
            assertTrue(leaseStarted.await(2, TimeUnit.SECONDS))

            port.emitNativeClosed("forced")

            assertEquals(
                WindowCloseResponseOutcome.TooLate,
                window.respondToCloseRequest(request.requestId, WindowCloseDecision.Reject)
                    .appKitSuccessValue(),
            )
            assertIs<WindowCloseOutcome.Accepted>(window.close().appKitSuccessValue())
            assertEquals(
                WindowCloseResponseOutcome.TooLate,
                window.respondToCloseRequest(request.requestId, WindowCloseDecision.Accept)
                    .appKitSuccessValue(),
            )
            allowLeaseToReturn.countDown()
            assertEquals(KadreResult.Success(Unit), lease.await())
            withTimeout(2.seconds) { window.state.first { it.phase == WindowPhase.Closed } }
            withTimeout(2.seconds) { windows.state.first { it.windows.isEmpty() } }
            Unit
        }
        allowLeaseToReturn.countDown()
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitDesktopHandleRunsOnTheOwnerThreadAndCloseWaitsForItsLease() {
        val port = OwnerThreadAppKitNativeWindowPort("public-desktop-handle")
        val callbackStarted = CountDownLatch(1)
        val allowCallbackToReturn = CountDownLatch(1)
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        try {
            runStandaloneProof(provider) {
            val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "public-leased")).appKitSuccessValue().await(),
                ).window
                val lease = async(Dispatchers.Default) {
                    window.withDesktopHandle { handle ->
                        assertTrue(port.isMainThread())
                        val appKitHandle = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                        assertEquals(0xA11uL, appKitHandle.nsWindowAddress)
                        assertEquals(0xB22uL, appKitHandle.nsViewAddress)
                        callbackStarted.countDown()
                        check(allowCallbackToReturn.await(2, TimeUnit.SECONDS))
                        "leased"
                    }
                }
                assertTrue(callbackStarted.await(2, TimeUnit.SECONDS))

                assertIs<WindowCloseOutcome.Accepted>(window.close().appKitSuccessValue())
                assertEquals(emptyList(), port.closedWindowTitles)

                allowCallbackToReturn.countDown()
                assertEquals(KadreResult.Success("leased"), lease.await())
                withTimeout(2.seconds) { window.state.first { it.phase == WindowPhase.Closed } }
                assertEquals(listOf("public-leased"), port.closedWindowTitles)
                assertEquals(
                    KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Window)),
                    window.withDesktopHandle { error("closed windows must not invoke the callback") },
                )
            }
        } finally {
            allowCallbackToReturn.countDown()
            port.close()
        }
    }

    @Test
    fun standaloneLastWindowPolicyIgnoresHeadlessStartupAndStopsAfterItsArmedTransition() {
        val native = StopDrivenNativeApplication()
        val port = DeterministicAppKitNativeWindowPort("standalone-last-window")
        val provider = AppKitBackendProvider.forTesting(
            native,
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    KadreApplication {
                        assertEquals(0, native.stopCount)
                        val window = assertIs<WindowRequestOutcome.OpenedHere>(
                            windows.requestWindow(WindowSpec(title = "armed")).appKitSuccessValue().await(),
                        ).window
                        assertEquals(0, native.stopCount)
                        window.close()
                        window.state.first { it.phase == WindowPhase.Closed }
                        kotlinx.coroutines.awaitCancellation()
                    }
                },
                KadrePolicies.Default,
            ),
        )

        // The fixed last-container rule ends the session as Completed when its only
        // window closes (the old world mapped this to a host-requested stop).
        assertEquals(
            KadreResult.Success(SessionOutcome.Completed),
            result,
        )
        assertEquals(1, native.stopCount)
        assertEquals(listOf("armed"), port.closedWindowTitles)
    }

    @Test
    fun publicAppKitSessionTeardownDetachesPendingThenCommittedWindowsBeforeDelegateRevocation() {
        val logicalStateAtRevocation = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val pendingPreparationStarted = CountDownLatch(1)
        val allowPendingPreparation = CountDownLatch(1)
        val observedManager = AtomicReference<WindowManager>()
        val port = DeterministicAppKitNativeWindowPort(
            name = "public-teardown",
            beforeCreateWindow = { spec ->
                if (spec.title == "pending") {
                    pendingPreparationStarted.countDown()
                    check(allowPendingPreparation.await(2, TimeUnit.SECONDS))
                }
            },
            onDelegateRevoked = { _ ->
                logicalStateAtRevocation += observedManager.get().state.value.windows.map { it.state.value.title }
            },
        )
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = StandaloneLoopNativeApplication(),
            broker = AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        try {
            runStandaloneProof(provider) {
                observedManager.set(windows)
                windows.requestWindow(WindowSpec(title = "first")).appKitSuccessValue().await()
                windows.requestWindow(WindowSpec(title = "second")).appKitSuccessValue().await()
                val pending = windows.requestWindow(WindowSpec(title = "pending")).appKitSuccessValue()
                assertTrue(pendingPreparationStarted.await(2, TimeUnit.SECONDS))

                // The stop ends the process's session; the teardown asserts must survive the
                // application's own cancellation, so they run non-cancellable and observe the
                // terminal teardown exactly like the embedder did in the attach world.
                requestStop()
                withContext(kotlinx.coroutines.NonCancellable) {
                    assertEquals(WindowRequestOutcome.RequesterDetached, pending.await())
                    allowPendingPreparation.countDown()
                    withTimeout(2.seconds) {
                        while (port.closedWindowTitles.size < 3 || logicalStateAtRevocation.size < 3) yield()
                    }

                    assertEquals(listOf("pending", "second", "first"), port.closedWindowTitles)
                    assertTrue(logicalStateAtRevocation.all(List<String>::isEmpty))
                    assertEquals(emptyList(), observedManager.get().state.value.windows)
                }
            }
        } finally {
            allowPendingPreparation.countDown()
        }
    }

    @Test
    fun unavailableProviderDoesNotTouchTheNativeBridgeOrFactory() {
        var factoryInvoked = false
        val native = RecordingNativeApplication()
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { false }

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    factoryInvoked = true
                    KadreApplication { }
                },
                KadrePolicies.Default,
            ),
        )

        assertEquals(
            KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.HostAttach)),
            result,
        )
        assertEquals(0, native.mainThreadCheckCount)
        assertEquals(0, native.runCount)
        assertFalse(factoryInvoked)
    }

    @Test
    fun applicationStopStopsTheNativeLoopAndReturnsTheSessionOutcome() {
        val native = StopDrivenNativeApplication()
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory { KadreApplication { requestStop() } },
                KadrePolicies.Default,
            ),
        )

        assertEquals(
            KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.ApplicationRequested)),
            result,
        )
        assertEquals(2, native.trace.size)
        assertEquals(1, native.trace.count { it == "run" })
        assertEquals(1, native.trace.count { it == "stop" })
        assertEquals(1, native.stopCount)
    }

    @Test
    fun nativeStopFailureBecomesASessionOutcomeAndReleasesOwnership() {
        val broker = AppKitProcessBroker()
        val native = FailingStopNativeApplication()
        val provider = AppKitBackendProvider.forTesting(native, broker) { true }
        val executor = Executors.newSingleThreadExecutor()

        try {
            val result = executor.submit<KadreResult<SessionOutcome>> {
                provider.run(
                    DesktopRunRequest(
                        KadreApplicationFactory { KadreApplication { requestStop() } },
                        KadrePolicies.Default,
                    ),
                )
            }.get(2, TimeUnit.SECONDS)

            assertEquals(
                KadreResult.Success(
                    SessionOutcome.Failed(
                        KadreFailure.PlatformFailure(
                            KadrePlatform.AppKit,
                            "appkit-host",
                            "stop-exception",
                        ),
                    ),
                ),
                result,
            )
            assertEquals(1, native.stopCount)
            assertEquals(1, native.emergencyStopCount)
            assertTrue(broker.tryAcquireStandalone()?.also { it.close() } != null)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun nativeCancellationAfterAdmissionReturnsSystemTerminationAndReleasesOwnership() {
        val cancellation = kotlinx.coroutines.CancellationException("cancelled")
        val applicationStarted = CountDownLatch(1)
        val applicationCancelled = CountDownLatch(1)
        val broker = AppKitProcessBroker()
        val native = CancellationNativeApplication(applicationStarted, cancellation)
        val provider = AppKitBackendProvider.forTesting(native, broker) { true }

        // The native loop waits for this application to start, proving that cancellation occurs
        // after session admission and must therefore be represented by the session outcome.
        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    KadreApplication {
                        applicationStarted.countDown()
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            applicationCancelled.countDown()
                        }
                    }
                },
                KadrePolicies.Default,
            ),
        )

        assertEquals(
            KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.SystemTermination)),
            result,
        )
        assertTrue(applicationCancelled.await(2, TimeUnit.SECONDS))
        assertEquals(0, native.stopCount)
        assertTrue(broker.tryAcquireStandalone()?.also { it.close() } != null)
    }

    @Test
    fun nativeFailureAfterAdmissionBecomesASessionOutcome() {
        val nativeFailure = IllegalStateException("native")
        val native = RecordingNativeApplication(runFailure = nativeFailure)
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory { KadreApplication { kotlinx.coroutines.awaitCancellation() } },
                KadrePolicies.Default,
            ),
        )

        assertEquals(
            KadreResult.Success(
                SessionOutcome.Failed(
                    KadreFailure.PlatformFailure(KadrePlatform.AppKit, "appkit-host", "run-exception"),
                ),
            ),
            result,
        )
        assertEquals(0, native.stopCount)
    }

    @Test
    fun applicationFailureStopsTheNativeLoopAndReturnsTheSessionOutcome() {
        val native = StopDrivenNativeApplication()
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    KadreApplication { throw IllegalStateException("application") }
                },
                KadrePolicies.Default,
            ),
        )

        assertEquals(
            KadreResult.Success(SessionOutcome.Failed(KadreFailure.ApplicationFailure)),
            result,
        )
        assertEquals(2, native.trace.size)
        assertEquals(1, native.trace.count { it == "run" })
        assertEquals(1, native.trace.count { it == "stop" })
        assertEquals(1, native.stopCount)
    }

    @Test
    fun standaloneOwnershipReturnsBusyAndCanBeReused() {
        val broker = AppKitProcessBroker()
        val first = broker.tryAcquireStandalone()
        assertIs<AppKitProcessBroker.StandaloneLease>(first)
        assertNull(broker.tryAcquireStandalone())

        val provider = AppKitBackendProvider.forTesting(RecordingNativeApplication(), broker) { true }
        assertEquals(
            KadreResult.Failure(KadreFailure.AlreadyInUse(KadreResourceKind.Host)),
            provider.run(
                DesktopRunRequest(
                    KadreApplicationFactory { KadreApplication { } },
                    KadrePolicies.Default,
                ),
            ),
        )

        first.close()
        val second = broker.tryAcquireStandalone()
        assertIs<AppKitProcessBroker.StandaloneLease>(second)
        first.close()
        assertNull(broker.tryAcquireStandalone())
        second.close()
        assertTrue(broker.tryAcquireStandalone()?.also { it.close() } != null)
    }

    @Test
    fun sequentialRunsReleaseAllProcessAndSessionState() {
        val native = RecordingNativeApplication()
        val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }
        val request = DesktopRunRequest(
            KadreApplicationFactory { KadreApplication { kotlinx.coroutines.awaitCancellation() } },
            KadrePolicies.Default,
        )

        // The native run loop returns immediately on the recording native; the owned OS
        // loop ending is a system termination of the process (the old world detached the
        // host instead).
        assertEquals(
            KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.SystemTermination)),
            provider.run(request),
        )
        assertEquals(
            KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.SystemTermination)),
            provider.run(request),
        )
        assertEquals(2, native.runCount)
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowActivatesTheElevenProvenUpdateCapabilitiesOnMacOs26() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow("public-geometry-capabilities")
            val range = LogicalSizeRange(null, null, null)

            assertEquals(
                Capability.Supported(Unit, FeatureAvailability.Available),
                window.capabilities.value.title,
            )
            assertEquals(
                Capability.Supported(range, FeatureAvailability.Available),
                window.capabilities.value.contentSize,
            )
            assertEquals(
                Capability.Supported(range, FeatureAvailability.Available),
                window.capabilities.value.minimumSize,
            )
            assertEquals(
                Capability.Supported(range, FeatureAvailability.Available),
                window.capabilities.value.maximumSize,
            )
            assertEquals(
                Capability.Supported(Unit, FeatureAvailability.Available),
                window.capabilities.value.resizable,
            )
            assertEquals(
                Capability.Supported(
                    setOf(WindowDecorations.System, WindowDecorations.Borderless),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.decorations,
            )
            assertEquals(
                Capability.Supported(
                    setOf(
                        WindowSystemButtons.All,
                        WindowSystemButtons.CloseOnly,
                        WindowSystemButtons.None,
                    ),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.systemButtons,
            )
            assertEquals(
                Capability.Supported(
                    setOf(WindowLevel.Normal, WindowLevel.Floating, WindowLevel.Modal),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.level,
            )
            assertEquals(
                Capability.Supported(
                    setOf(FullscreenKind.Borderless),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.fullscreen,
            )
            assertEquals(
                Capability.Supported(Unit, FeatureAvailability.Available),
                window.capabilities.value.transparency,
            )
            assertEquals(
                Capability.Supported(Unit, FeatureAvailability.Available),
                window.capabilities.value.outerPosition,
            )
            assertEquals(
                Capability.Supported(
                    setOf(WindowAttention.None, WindowAttention.Informational, WindowAttention.Critical),
                    FeatureAvailability.Available,
                ),
                window.capabilities.value.attention,
            )
            assertNull(window.state.value.outerBounds)
            listOf<Capability<*>>(
                window.capabilities.value.blurBehind,
                window.capabilities.value.icon,
                window.capabilities.value.contentProtection,
            ).forEach { capability -> assertIs<Capability.Unsupported>(capability) }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowChromeUsesGeneratedBindingsAndOneCorrelatedUpdateOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow(
                WindowSpec(
                    title = "public-chrome-before",
                    decorations = WindowDecorations.System,
                    systemButtons = WindowSystemButtons.All,
                ),
            )
            val events = Channel<WindowEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.collect(events::send)
            }
            try {
                assertEquals(WindowSystemButtons.All, window.state.value.systemButtons)
                assertEquals(
                    NativePublicWindowChrome(
                        decorations = WindowDecorations.System,
                        resizable = true,
                        closeHidden = false,
                        miniaturizeHidden = false,
                        zoomHidden = false,
                    ),
                    readNativeWindowChrome(window),
                )

                val outcome = assertIs<WindowUpdateOutcome.Applied>(
                    window.apply(
                        WindowUpdate(
                            title = PropertyChange.Set("public-chrome-borderless"),
                            contentSize = PropertyChange.Set(LogicalSize(420.0, 260.0)),
                            decorations = PropertyChange.Set(WindowDecorations.Borderless),
                            systemButtons = PropertyChange.Set(WindowSystemButtons.CloseOnly),
                        ),
                    ).appKitSuccessValue(),
                )
                assertEquals(WindowDecorations.Borderless, outcome.state.decorations)
                assertEquals(WindowSystemButtons.None, outcome.state.systemButtons)
                assertEquals(outcome.state, window.state.value)
                assertEquals(
                    NativePublicWindowChrome(
                        decorations = WindowDecorations.Borderless,
                        resizable = true,
                        closeHidden = null,
                        miniaturizeHidden = null,
                        zoomHidden = null,
                    ),
                    readNativeWindowChrome(window),
                )
                val geometry = withTimeout(5.seconds) {
                    assertIs<WindowEvent.GeometryChanged>(events.receive())
                }
                val properties = withTimeout(5.seconds) {
                    assertIs<WindowEvent.PropertiesChanged>(events.receive())
                }
                assertEquals(outcome.operationId, geometry.operationId)
                assertEquals(outcome.operationId, properties.operationId)
                assertEquals(outcome.state, geometry.state)
                assertEquals(outcome.state, properties.state)
                assertEquals(
                    setOf(WindowProperty.Title, WindowProperty.Decorations, WindowProperty.SystemButtons),
                    properties.changed,
                )

                val systemOutcome = assertIs<WindowUpdateOutcome.Applied>(
                    window.apply(
                        WindowUpdate(
                            decorations = PropertyChange.Set(WindowDecorations.System),
                            systemButtons = PropertyChange.Set(WindowSystemButtons.CloseOnly),
                            resizable = PropertyChange.Set(false),
                        ),
                    ).appKitSuccessValue(),
                )
                assertEquals(WindowDecorations.System, systemOutcome.state.decorations)
                assertEquals(WindowSystemButtons.CloseOnly, systemOutcome.state.systemButtons)
                assertFalse(systemOutcome.state.resizable)
                assertEquals(
                    NativePublicWindowChrome(
                        decorations = WindowDecorations.System,
                        resizable = false,
                        closeHidden = false,
                        miniaturizeHidden = true,
                        zoomHidden = true,
                    ),
                    readNativeWindowChrome(window),
                )
                val systemProperties = withTimeout(5.seconds) {
                    var properties: WindowEvent.PropertiesChanged? = null
                    while (properties == null) {
                        when (val event = events.receive()) {
                            is WindowEvent.GeometryChanged -> {
                                assertEquals(systemOutcome.operationId, event.operationId)
                                assertEquals(systemOutcome.state, event.state)
                            }
                            is WindowEvent.PropertiesChanged -> properties = event
                            else -> error("expected correlated geometry or properties event, got $event")
                        }
                    }
                    checkNotNull(properties)
                }
                assertEquals(systemOutcome.operationId, systemProperties.operationId)
                assertEquals(systemOutcome.state, systemProperties.state)
                assertEquals(
                    setOf(WindowProperty.Decorations, WindowProperty.SystemButtons, WindowProperty.Resizable),
                    systemProperties.changed,
                )
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowLevelUsesTheGeneratedBindingAndOneCorrelatedUpdateOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow(
                WindowSpec(
                    title = "public-level-before",
                    contentSize = LogicalSize(320.0, 180.0),
                    decorations = WindowDecorations.System,
                    systemButtons = WindowSystemButtons.All,
                    level = WindowLevel.Floating,
                ),
            )
            val events = Channel<WindowEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.collect(events::send)
            }
            try {
                assertEquals(
                    Capability.Supported(
                        setOf(WindowLevel.Normal, WindowLevel.Floating, WindowLevel.Modal),
                        FeatureAvailability.Available,
                    ),
                    window.capabilities.value.level,
                )
                assertEquals(WindowLevel.Floating, window.state.value.level)
                assertEquals(
                    CGWindowLevelForKey(CGWindowLevelKey.kCGFloatingWindowLevelKey).toLong(),
                    readNativeWindowLevel(window),
                )

                val outcome = assertIs<WindowUpdateOutcome.Applied>(
                    window.apply(
                        WindowUpdate(
                            title = PropertyChange.Set("public-level-after"),
                            contentSize = PropertyChange.Set(LogicalSize(420.0, 260.0)),
                            systemButtons = PropertyChange.Set(WindowSystemButtons.CloseOnly),
                            level = PropertyChange.Set(WindowLevel.Modal),
                        ),
                    ).appKitSuccessValue(),
                )
                assertEquals("public-level-after", outcome.state.title)
                assertEquals(LogicalSize(420.0, 260.0), outcome.state.contentSize)
                assertEquals(WindowSystemButtons.CloseOnly, outcome.state.systemButtons)
                assertEquals(WindowLevel.Modal, outcome.state.level)
                assertEquals(outcome.state, window.state.value)
                assertEquals(
                    CGWindowLevelForKey(CGWindowLevelKey.kCGModalPanelWindowLevelKey).toLong(),
                    readNativeWindowLevel(window),
                )

                val geometry = withTimeout(5.seconds) {
                    assertIs<WindowEvent.GeometryChanged>(events.receive())
                }
                val properties = withTimeout(5.seconds) {
                    assertIs<WindowEvent.PropertiesChanged>(events.receive())
                }
                assertEquals(outcome.operationId, geometry.operationId)
                assertEquals(outcome.operationId, properties.operationId)
                assertEquals(outcome.state, geometry.state)
                assertEquals(outcome.state, properties.state)
                assertEquals(
                    setOf(WindowProperty.Title, WindowProperty.SystemButtons, WindowProperty.Level),
                    properties.changed,
                )
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun standalonePublicAppKitFullscreenWaitsForOneCorrelatedEffectiveState() {
        val port = DeterministicAppKitNativeWindowPort("public-fullscreen")
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = StandaloneLoopNativeApplication(),
            broker = AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
            fullscreenAvailability = AppKitFullscreenAvailability("10.7.0"),
        ) { true }
        val events = Channel<WindowEvent.PropertiesChanged>(Channel.UNLIMITED)

        try {
            runStandaloneProof(provider) {
                val windows = windows
                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(
                        WindowSpec(
                            title = "public-fullscreen",
                            level = WindowLevel.Floating,
                        ),
                    )
                        .appKitSuccessValue()
                        .await(),
                ).window
                assertEquals(
                    Capability.Supported(
                        setOf(FullscreenKind.Borderless),
                        FeatureAvailability.Available,
                    ),
                    window.capabilities.value.fullscreen,
                )
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    window.events.filterIsInstance<WindowEvent.PropertiesChanged>().collect(events::send)
                }
                try {
                    val update = async(start = CoroutineStart.UNDISPATCHED) {
                        window.apply(
                            WindowUpdate(
                                fullscreen = PropertyChange.Set(FullscreenMode.Borderless),
                            ),
                        )
                    }
                    withTimeout(2.seconds) {
                        while (port.fullscreenToggleTargets != listOf(FullscreenMode.Borderless)) yield()
                    }
                    assertFalse(update.isCompleted)
                    assertEquals(FullscreenMode.Windowed, window.state.value.fullscreen)

                    port.emitWillEnter("public-fullscreen")
                    assertIs<WindowRequestOutcome.OpenedHere>(
                        windows.requestWindow(WindowSpec(title = "public-fullscreen-will-barrier"))
                            .appKitSuccessValue()
                            .await(),
                    )
                    assertFalse(update.isCompleted)
                    assertEquals(FullscreenMode.Windowed, window.state.value.fullscreen)
                    port.emitDidEnter("public-fullscreen")

                    val outcome = assertIs<WindowUpdateOutcome.Applied>(
                        withTimeout(2.seconds) { update.await() }.appKitSuccessValue(),
                    )
                    assertEquals(FullscreenMode.Borderless, outcome.state.fullscreen)
                    assertEquals(WindowLevel.Floating, outcome.state.level)
                    assertEquals(outcome.state, window.state.value)
                    assertEquals(WindowLevel.Floating, port.level("public-fullscreen"))
                    val terminal = withTimeout(2.seconds) { events.receive() }
                    assertEquals(outcome.operationId, terminal.operationId)
                    assertEquals(outcome.state, terminal.state)
                    assertEquals(setOf(WindowProperty.Fullscreen), terminal.changed)

                    port.emitDidEnter("public-fullscreen")
                    val title = assertIs<WindowUpdateOutcome.Applied>(
                        window.apply(
                            WindowUpdate(title = PropertyChange.Set("public-fullscreen-after-duplicate")),
                        ).appKitSuccessValue(),
                    )
                    val afterDuplicate = withTimeout(2.seconds) { events.receive() }
                    assertEquals(title.operationId, afterDuplicate.operationId)
                    assertEquals(title.state, afterDuplicate.state)
                    assertEquals(setOf(WindowProperty.Title), afterDuplicate.changed)
                    assertEquals("public-fullscreen-after-duplicate", window.state.value.title)
                } finally {
                    collector.cancel()
                }
            }
        } finally {
            events.close()
        }
    }

    @Test
    fun publicAppKitRejectsInitialBorderlessFullscreenBeforeCreatingANativePeer() {
        val port = DeterministicAppKitNativeWindowPort("public-fullscreen-initial")
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                assertEquals(
                    KadreResult.Failure(KadreFailure.InvalidRequest("fullscreen")),
                    windows.requestWindow(
                        WindowSpec(
                            title = "initial-borderless",
                            fullscreen = FullscreenMode.Borderless,
                        ),
                    ),
                )
                assertEquals(emptyList(), port.createdWindowTitles)
                assertEquals(emptyList(), windows.state.value.windows)
        }
    }

    @Test
    fun publicAppKitFullscreenPreservesBorderlessCapabilityWhenOsVersionIsUnavailable() {
        val unavailable = KadreFailure.PlatformFailure(
            KadrePlatform.AppKit,
            "fullscreen",
            "os-version-unavailable",
        )
        val port = DeterministicAppKitNativeWindowPort("public-fullscreen-unavailable")
        val provider = AppKitBackendProvider.forTesting(
            StandaloneLoopNativeApplication(),
            AppKitProcessBroker(),
            windowDriverFactory = AppKitWindowRuntimeDriverFactory { port },
            fullscreenAvailability = AppKitFullscreenAvailability("10.6.8"),
        ) { true }

        runStandaloneProof(provider) {
            val windows = windows
                assertEquals(
                    KadreResult.Failure(KadreFailure.InvalidRequest("fullscreen")),
                    windows.requestWindow(
                        WindowSpec(
                            title = "unavailable-initial-borderless",
                            fullscreen = FullscreenMode.Borderless,
                        ),
                    ),
                )
                assertEquals(emptyList(), port.createdWindowTitles)

                val window = assertIs<WindowRequestOutcome.OpenedHere>(
                    windows.requestWindow(WindowSpec(title = "unavailable-fullscreen"))
                        .appKitSuccessValue()
                        .await(),
                ).window
                assertEquals(
                    Capability.Supported(
                        setOf(FullscreenKind.Borderless),
                        FeatureAvailability.Unavailable(unavailable),
                    ),
                    window.capabilities.value.fullscreen,
                )
                assertEquals(
                    KadreResult.Failure(unavailable),
                    window.apply(
                        WindowUpdate(
                            fullscreen = PropertyChange.Set(FullscreenMode.Borderless),
                        ),
                    ),
                )
                assertEquals(emptyList(), port.fullscreenToggleTargets)
        }
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowLevelPropertiesFollowTheSuppliedDiscretePolicyOnMacOs() {
        runPublicAppKitGeometrySession(
            KadrePolicies.Default.copy(
                window = KadrePolicies.Default.window.copy(
                    discreteEvents = KadrePolicies.Default.window.discreteEvents.copy(
                        collectorCapacity = 1,
                        collectorOverflow = CollectorOverflowAction.CancelSlowCollector,
                    ),
                ),
            ),
        ) {
            val window = openPublicGeometryWindow("public-level-policy")
            val enteredFirstPropertiesEvent = CompletableDeferred<Unit>()
            val releaseCollector = CompletableDeferred<Unit>()
            val collection = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    window.events
                        .onEach { event ->
                            if (
                                event is WindowEvent.PropertiesChanged &&
                                !enteredFirstPropertiesEvent.isCompleted
                            ) {
                                enteredFirstPropertiesEvent.complete(Unit)
                                releaseCollector.await()
                            }
                        }
                        .toList()
                }.exceptionOrNull()
            }
            try {
                withTimeout(5.seconds) {
                    window.apply(
                        WindowUpdate(level = PropertyChange.Set(WindowLevel.Floating)),
                    ).appKitSuccessValue()
                }
                withTimeout(5.seconds) { enteredFirstPropertiesEvent.await() }
                withTimeout(5.seconds) {
                    window.apply(
                        WindowUpdate(level = PropertyChange.Set(WindowLevel.Modal)),
                    ).appKitSuccessValue()
                }
                withTimeout(5.seconds) {
                    window.apply(
                        WindowUpdate(level = PropertyChange.Set(WindowLevel.Normal)),
                    ).appKitSuccessValue()
                }

                releaseCollector.complete(Unit)
                assertIs<SlowCollectorCancellationException>(
                    withTimeout(5.seconds) { collection.await() },
                )
                assertEquals(WindowLevel.Normal, window.state.value.level)
            } finally {
                releaseCollector.complete(Unit)
                collection.cancel()
            }
        }
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowTitleUsesTheGeneratedBindingAndOneCorrelatedUpdateOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow("public-title-before")
            val events = Channel<WindowEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.collect(events::send)
            }
            try {
                assertEquals(
                    Capability.Supported(Unit, FeatureAvailability.Available),
                    window.capabilities.value.title,
                )

                val title = "public-title-after"
                val contentSize = LogicalSize(420.0, 260.0)
                val outcome = assertIs<WindowUpdateOutcome.Applied>(
                    window.apply(
                        WindowUpdate(
                            title = PropertyChange.Set(title),
                            contentSize = PropertyChange.Set(contentSize),
                        ),
                    ).appKitSuccessValue(),
                )

                assertEquals(title, outcome.state.title)
                assertEquals(contentSize, outcome.state.contentSize)
                assertEquals(outcome.state, window.state.value)
                assertEquals(
                    KadreResult.Success(Unit),
                    window.withDesktopHandle { handle ->
                        val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                        ObjCRuntime.autoreleasePool {
                            assertEquals(
                                title,
                                NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                                    .titleAsString(),
                            )
                        }
                    },
                )

                val geometry = withTimeout(5.seconds) {
                    assertIs<WindowEvent.GeometryChanged>(events.receive())
                }
                val properties = withTimeout(5.seconds) {
                    assertIs<WindowEvent.PropertiesChanged>(events.receive())
                }
                assertEquals(outcome.operationId, geometry.operationId)
                assertEquals(outcome.operationId, properties.operationId)
                assertEquals(outcome.state, geometry.state)
                assertEquals(outcome.state, properties.state)
                assertEquals(setOf(WindowProperty.Title), properties.changed)
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowApplyUsesGeneratedNativeGeometryAndCorrelatesOperationOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow("public-geometry-apply")
            val events = Channel<WindowEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.collect(events::send)
            }
            try {
                val target = LogicalSize(420.0, 260.0)
                val minimum = LogicalSize(200.0, 120.0)
                val maximum = LogicalSize(800.0, 600.0)
                val outcome = assertIs<WindowUpdateOutcome.Applied>(
                    window.apply(
                        WindowUpdate(
                            contentSize = PropertyChange.Set(target),
                            minimumSize = PropertyChange.Set(minimum),
                            maximumSize = PropertyChange.Set(maximum),
                            resizable = PropertyChange.Set(false),
                        ),
                    ).appKitSuccessValue(),
                )
                assertEquals(target, outcome.state.contentSize)
                assertEquals(minimum, outcome.state.minimumSize)
                assertEquals(maximum, outcome.state.maximumSize)
                assertFalse(outcome.state.resizable)
                assertEquals(outcome.state, window.state.value)

                assertEquals(
                    KadreResult.Success(Unit),
                    window.withDesktopHandle { handle ->
                        val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                        ObjCRuntime.autoreleasePool {
                            val native = NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                            val effectiveContentSize = native.contentRectForFrameRect(native.frame()).size
                            assertEquals(target.width, effectiveContentSize.width)
                            assertEquals(target.height, effectiveContentSize.height)
                            val effectiveMinimum = native.contentMinSize()
                            assertEquals(minimum.width, effectiveMinimum.width)
                            assertEquals(minimum.height, effectiveMinimum.height)
                            val effectiveMaximum = native.contentMaxSize()
                            assertEquals(maximum.width, effectiveMaximum.width)
                            assertEquals(maximum.height, effectiveMaximum.height)
                            assertFalse(
                                native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable),
                            )
                        }
                    },
                )
                val geometry = withTimeout(5.seconds) {
                    assertIs<WindowEvent.GeometryChanged>(events.receive())
                }
                val properties = withTimeout(5.seconds) {
                    assertIs<WindowEvent.PropertiesChanged>(events.receive())
                }
                assertEquals(outcome.operationId, geometry.operationId)
                assertEquals(outcome.operationId, properties.operationId)
                assertEquals(outcome.state, geometry.state)
                assertEquals(outcome.state, properties.state)
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitClearOfInitialConstraintsRestoresNativeDefaultsAndPublishesNullOnMacOs() =
        runPublicAppKitGeometrySession {
            // Sentinel: the proof closes its default-constraints window and keeps observing
            // afterwards; under the fixed last-container rule a second window stays open so
            // the session survives the close-then-observe sequence.
            openPublicGeometryWindow("public-geometry-clear-sentinel")
            val defaultWindow = openPublicGeometryWindow("public-geometry-native-defaults")
            val nativeDefaults = readNativeConstraints(defaultWindow)
            assertIs<WindowCloseOutcome.Accepted>(defaultWindow.close().appKitSuccessValue())
            withTimeout(5.seconds) {
                defaultWindow.state.first { it.phase == WindowPhase.Closed }
            }
            val minimum = LogicalSize(240.0, 160.0)
            val maximum = LogicalSize(720.0, 520.0)
            val window = openPublicGeometryWindow(
                WindowSpec(
                    title = "public-geometry-clear-initial",
                    contentSize = LogicalSize(420.0, 280.0),
                    minimumSize = minimum,
                    maximumSize = maximum,
                ),
            )
            assertEquals(
                NativeWindowConstraints(
                    minimumWidth = minimum.width,
                    minimumHeight = minimum.height,
                    maximumWidth = maximum.width,
                    maximumHeight = maximum.height,
                ),
                readNativeConstraints(window),
            )

            val outcome = assertIs<WindowUpdateOutcome.Applied>(
                window.apply(
                    WindowUpdate(
                        minimumSize = PropertyChange.Clear,
                        maximumSize = PropertyChange.Clear,
                    ),
                ).appKitSuccessValue(),
            )

            assertNull(outcome.state.minimumSize)
            assertNull(outcome.state.maximumSize)
            assertEquals(outcome.state, window.state.value)
            assertEquals(nativeDefaults, readNativeConstraints(window))
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowRejectsInvalidGeometryBeforeNativeCommitOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow("public-geometry-invalid")
            val beforeState = window.state.value
            val beforeNativeSize = readNativeContentSize(window)
            val events = Channel<WindowEvent.GeometryChanged>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.filterIsInstance<WindowEvent.GeometryChanged>().collect(events::send)
            }
            try {
                assertEquals(
                    KadreResult.Failure(KadreFailure.InvalidRequest("sizeConstraints")),
                    window.apply(
                        WindowUpdate(
                            minimumSize = PropertyChange.Set(LogicalSize(600.0, 400.0)),
                            maximumSize = PropertyChange.Set(LogicalSize(500.0, 300.0)),
                        ),
                    ),
                )
                assertEquals(beforeState, window.state.value)
                assertEquals(beforeNativeSize, readNativeContentSize(window))
                assertNull(withTimeoutOrNull(200.milliseconds) { events.receive() })
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowGeometryDoesNotCrossBetweenTwoWindowsOnMacOs() =
        runPublicAppKitGeometrySession {
            val first = openPublicGeometryWindow("public-geometry-first")
            val second = openPublicGeometryWindow("public-geometry-second")
            val firstEvents = Channel<WindowEvent.GeometryChanged>(Channel.UNLIMITED)
            val secondEvents = Channel<WindowEvent.GeometryChanged>(Channel.UNLIMITED)
            val firstCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                first.events.filterIsInstance<WindowEvent.GeometryChanged>().collect(firstEvents::send)
            }
            val secondCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                second.events.filterIsInstance<WindowEvent.GeometryChanged>().collect(secondEvents::send)
            }
            try {
                val beforeSecondState = second.state.value
                val observedFirstSize = LogicalSize(380.0, 240.0)
                setNativeContentSize(first, observedFirstSize)
                val observedFirstState = withTimeout(5.seconds) {
                    first.state.first { it.contentSize == observedFirstSize }
                }
                val firstObservation = withTimeout(5.seconds) { firstEvents.receive() }
                assertNull(firstObservation.operationId)
                assertEquals(observedFirstState, firstObservation.state)
                assertEquals(observedFirstSize, readNativeContentSize(first))
                assertEquals(beforeSecondState, second.state.value)
                assertNull(withTimeoutOrNull(200.milliseconds) { secondEvents.receive() })

                val requestedSecondSize = LogicalSize(520.0, 360.0)
                val outcome = assertIs<WindowUpdateOutcome.Applied>(
                    second.apply(
                        WindowUpdate(
                            contentSize = PropertyChange.Set(requestedSecondSize),
                            minimumSize = PropertyChange.Set(LogicalSize(400.0, 280.0)),
                            maximumSize = PropertyChange.Set(LogicalSize(640.0, 480.0)),
                        ),
                    ).appKitSuccessValue(),
                )
                val secondOperation = withTimeout(5.seconds) { secondEvents.receive() }
                assertEquals(outcome.operationId, secondOperation.operationId)
                assertEquals(outcome.state, secondOperation.state)
                assertEquals(requestedSecondSize, second.state.value.contentSize)
                assertEquals(requestedSecondSize, readNativeContentSize(second))
                assertEquals(observedFirstState, first.state.value)
                assertEquals(observedFirstSize, readNativeContentSize(first))
                assertNull(withTimeoutOrNull(200.milliseconds) { firstEvents.receive() })
            } finally {
                firstCollector.cancel()
                secondCollector.cancel()
                firstEvents.close()
                secondEvents.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun nativeExternalResizeUpdatesWindowStateWithNullOperationIdOnMacOs() =
        runPublicAppKitGeometrySession {
            val window = openPublicGeometryWindow("public-geometry-external")
            val events = Channel<WindowEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.collect(events::send)
            }
            try {
                val resized = LogicalSize(380.0, 240.0)
                assertEquals(
                    KadreResult.Success(Unit),
                    window.withDesktopHandle { handle ->
                        val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                        ObjCRuntime.autoreleasePool {
                            NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                                .setContentSize(NSSize(resized.width, resized.height))
                        }
                    },
                )
                val state = withTimeout(5.seconds) {
                    window.state.first { it.contentSize == resized }
                }
                val event = withTimeout(5.seconds) {
                    assertIs<WindowEvent.GeometryChanged>(events.receive())
                }
                assertEquals(state, event.state)
                assertNull(event.operationId)
            } finally {
                collector.cancel()
                events.close()
            }
        }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun publicAppKitWindowGeometryEventsFollowSessionPolicyOnMacOs() {
        val policyWasApplied = AtomicBoolean(false)
        runPublicAppKitGeometrySession(
            KadrePolicies.Default.copy(
                window = KadrePolicies.Default.window.copy(
                    geometryChanges = ContinuousDelivery.Buffered(
                        capacity = 2,
                        onOverflow = ContinuousOverflowAction.FailSession,
                    ),
                ),
            ),
        ) {
            val window = openPublicGeometryWindow("public-geometry-policy")
            val enteredFirstEvent = CompletableDeferred<Unit>()
            val releaseCollector = CompletableDeferred<Unit>()
            val events = mutableListOf<WindowEvent.GeometryChanged>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                window.events.filterIsInstance<WindowEvent.GeometryChanged>().collect { event ->
                    events += event
                    if (!enteredFirstEvent.isCompleted) {
                        enteredFirstEvent.complete(Unit)
                        releaseCollector.await()
                    }
                }
            }
            try {
                setNativeContentSize(window, LogicalSize(340.0, 220.0))
                withTimeout(5.seconds) { enteredFirstEvent.await() }
                setNativeContentSize(window, LogicalSize(390.0, 250.0))
                val finalSize = LogicalSize(440.0, 280.0)
                setNativeContentSize(window, finalSize)
                releaseCollector.complete(Unit)

                withTimeout(5.seconds) {
                    while (events.size < 3 || window.state.value.contentSize != finalSize) yield()
                }
                assertEquals(
                    listOf(LogicalSize(340.0, 220.0), LogicalSize(390.0, 250.0), finalSize),
                    events.map { it.state.contentSize },
                )
                assertTrue(events.all { it.operationId == null })
                policyWasApplied.set(true)
            } finally {
                releaseCollector.complete(Unit)
                collector.cancel()
            }
        }
        assertTrue(policyWasApplied.get(), "the public session must use its supplied WindowDeliveryPolicy")
    }

    @OptIn(
        org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
        org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
    )
    @Test
    fun realKffiStandaloneLoopStartsAndStopsOnMacOs() {
        if (!isMacOs()) {
            assertFalse(AppKitBackendProvider().isAvailable())
            return
        }
        assertTrue(
            AppKitDisplayAvailability().isAvailable,
            "the isolated display contract proof requires macOS 26 or newer",
        )
        val native = KffiAppKitNativeApplication()
        val displaySnapshotFailure = AtomicReference<Throwable?>(null)
        val displayNative = KffiAppKitDisplayNative(
            snapshotFailureReporter = { failure -> displaySnapshotFailure.compareAndSet(null, failure) },
        )
        val broker = AppKitProcessBroker(
            displayBrokerFactory = { AppKitDisplayBroker(displayNative) },
        )
        val provider = AppKitBackendProvider.forTesting(
            nativeApplication = native,
            broker = broker,
            displayPortFactory = broker::openDisplayPort,
            availability = ::isMacOs,
        )
        val stopRequestedOffMainThread = AtomicBoolean(false)
        val publicHandleObserved = AtomicBoolean(false)
        val nativeRejectObserved = AtomicBoolean(false)
        val terminalCloseObserved = AtomicBoolean(false)
        val nativeSurfaceResizeObserved = AtomicBoolean(false)
        val nativeSurfaceFocusObserved = AtomicBoolean(false)
        val nativeSurfaceVisibilityObserved = AtomicBoolean(false)
        val nativeSurfaceRedrawObserved = AtomicBoolean(false)
        val nativeSurfaceTerminalObserved = AtomicBoolean(false)
        val nativeInputEventStateObserved = AtomicBoolean(false)
        val nativeInputFocusResetObserved = AtomicBoolean(false)
        val nativeInputIsolationObserved = AtomicBoolean(false)
        val displayCapabilityObserved = AtomicBoolean(false)
        val proofStage = AtomicReference("not-started")
        val proofFailure = AtomicReference<Throwable?>(null)

        val result = provider.run(
            DesktopRunRequest(
                KadreApplicationFactory {
                    KadreApplication {
                        var openedWindow: Window? = null
                        var sentinelWindow: Window? = null
                        try {
                        // Cross the native boundary before requesting stop so this test cannot
                        // accidentally exercise only the pre-run pending-stop handoff.
                        proofStage.set("loop-admission")
                        withTimeout(5.seconds) {
                            while (!native.isRunning()) yield()
                        }
                        proofStage.set("display-capabilities")
                        assertEquals(
                            Capability.Supported(Unit, FeatureAvailability.Available),
                            displays.state.value.capabilities.enumeration,
                        )
                        proofStage.set("display-inventory")
                        val displayState = displays.requestAccess().appKitSuccessValue()
                        val inventory = assertIs<DisplayInventory.Enumerated>(displayState.inventory)
                        assertTrue(inventory.displays.isNotEmpty())
                        assertTrue(inventory.primary in inventory.displays)
                        displayCapabilityObserved.set(true)

                        proofStage.set("window-open")
                        val window = assertIs<WindowRequestOutcome.OpenedHere>(
                            windows.requestWindow(WindowSpec(title = "Kadre O3 public window proof"))
                                .appKitSuccessValue()
                                .await(),
                        ).window
                        openedWindow = window
                        proofStage.set("surface-resize")
                        val events = Channel<WindowEvent>(Channel.UNLIMITED)
                        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                            window.events.collect(events::send)
                        }
                        val surfaceEvents = Channel<SurfaceEvent>(Channel.UNLIMITED)
                        val surfaceEventCount = AtomicInteger()
                        val surfaceEventStateWasVisible = AtomicBoolean(true)
                        val surfaceCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                            window.surface.events.collect { event ->
                                if (
                                    window.surface.state.value.revision.value < event.stateRevision.value
                                ) {
                                    surfaceEventStateWasVisible.set(false)
                                }
                                surfaceEventCount.incrementAndGet()
                                surfaceEvents.send(event)
                            }
                        }
                        proofStage.set("surface-visibility")
                        val beforeOrderOutRevision = window.surface.state.value.revision.value
                        assertEquals(
                            KadreResult.Success(Unit),
                            window.withDesktopHandle { handle ->
                                val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                ObjCRuntime.autoreleasePool {
                                    NSWindow(
                                        MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()),
                                    ).orderOut(MemorySegment.NULL)
                                }
                            },
                        )
                        val hiddenEvent = withTimeout(5.seconds) {
                            surfaceEvents.receiveSurfaceEvent<SurfaceEvent.VisibilityChanged> {
                                it.state.visibility == org.graphiks.kadre.surface.SurfaceVisibility.Hidden &&
                                    it.state.revision.value > beforeOrderOutRevision
                            }
                        }
                        assertTrue(
                            window.surface.state.value.revision.value >= hiddenEvent.state.revision.value,
                        )
                        nativeSurfaceVisibilityObserved.set(true)

                        proofStage.set("surface-focus")
                        assertEquals(
                            KadreResult.Success(Unit),
                            window.withDesktopHandle { handle ->
                                val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                ObjCRuntime.autoreleasePool {
                                    val application = NSApplication(NSApplication.sharedApplication())
                                    assertEquals(
                                        NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular,
                                        application.activationPolicy(),
                                    )
                                    application.activateIgnoringOtherApps(true)
                                    NSWindow(
                                        MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()),
                                    ).makeKeyAndOrderFront(MemorySegment.NULL)
                                }
                            },
                        )
                        val focusEvent = withTimeout(5.seconds) {
                            surfaceEvents.receiveSurfaceEvent<SurfaceEvent.FocusChanged> {
                                it.state.focus == SurfaceFocus.Focused &&
                                    it.state.revision.value > hiddenEvent.state.revision.value
                            }
                        }
                        assertTrue(
                            window.surface.state.value.revision.value >= focusEvent.state.revision.value,
                        )
                        nativeSurfaceFocusObserved.set(true)

                        val injectedPhysicalKey = PhysicalKey.Code(usagePage = 0x07, usageId = 0x04)
                        val inputEvents = Channel<InputEvent>(Channel.UNLIMITED)
                        val inputEventStateWasVisible = AtomicBoolean(true)
                        val inputCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                            window.surface.input.events.collect { event ->
                                if (window.surface.input.state.value.revision.value < event.stateRevision.value) {
                                    inputEventStateWasVisible.set(false)
                                }
                                inputEvents.send(event)
                            }
                        }
                        proofStage.set("input-event-before-state")
                        assertEquals(
                            KadreResult.Success(Unit),
                            window.withDesktopHandle { handle ->
                                val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                ObjCRuntime.autoreleasePool {
                                    NSView(
                                        MemorySegment.ofAddress(appKit.nsViewAddress.toLong()),
                                    ).keyDown(nativeKeyDownEvent())
                                }
                            },
                        )
                        val keyEvent = withTimeout(5.seconds) {
                            inputEvents.receiveInputEvent<InputEvent.Key> {
                                it.keyState == KeyState.Pressed && it.physicalKey == injectedPhysicalKey
                            }
                        }
                        assertEquals(KeyState.Pressed, keyEvent.keyState)
                        assertEquals(injectedPhysicalKey, keyEvent.physicalKey)
                        assertTrue(
                            window.surface.input.state.value.revision.value >= keyEvent.stateRevision.value,
                            "physical host input may advance the state after the key is delivered",
                        )
                        assertTrue(
                            injectedPhysicalKey in window.surface.input.state.value.keyboard.pressedKeys,
                            "the injected key must be represented in the source window state",
                        )
                        assertTrue(inputEventStateWasVisible.get())
                        nativeInputEventStateObserved.set(true)

                        proofStage.set("input-focus-reset")
                        assertEquals(
                            KadreResult.Success(Unit),
                            window.withDesktopHandle { handle ->
                                val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                ObjCRuntime.autoreleasePool {
                                    NSWindow(
                                        MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()),
                                    ).resignKeyWindow()
                                }
                            },
                        )
                        val reset = withTimeout(5.seconds) {
                            var observed: InputEvent.StateReset? = null
                            while (observed == null) {
                                when (val event = inputEvents.receive()) {
                                    is InputEvent.StateReset -> observed = event
                                    is InputEvent.Key -> if (event.physicalKey == injectedPhysicalKey) {
                                        assertFalse(
                                            event.keyState == KeyState.Released,
                                            "focus reset must not be preceded by a synthetic key release: $event",
                                        )
                                    }
                                    else -> Unit // Unrelated physical host input may arrive concurrently.
                                }
                            }
                            checkNotNull(observed)
                        }
                        assertEquals(InputStateResetReason.FocusLost, reset.reason)
                        assertTrue(
                            window.surface.input.state.value.revision.value >= reset.stateRevision.value,
                            "physical host input may advance the state after the reset is delivered",
                        )
                        assertFalse(injectedPhysicalKey in window.surface.input.state.value.keyboard.pressedKeys)
                        assertNull(
                            withTimeoutOrNull(200.milliseconds) {
                                inputEvents.receiveInputEvent<InputEvent.Key> {
                                    it.keyState == KeyState.Released && it.physicalKey == injectedPhysicalKey
                                }
                            },
                        )
                        nativeInputFocusResetObserved.set(true)

                        proofStage.set("input-cross-surface")
                        val isolatedWindow = assertIs<WindowRequestOutcome.OpenedHere>(
                            windows.requestWindow(WindowSpec(title = "Kadre O3 input isolation proof"))
                                .appKitSuccessValue()
                                .await(),
                        ).window
                        val isolatedInputEvents = Channel<InputEvent>(Channel.UNLIMITED)
                        val isolatedInputCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                            isolatedWindow.surface.input.events.collect(isolatedInputEvents::send)
                        }
                        try {
                            assertEquals(
                                KadreResult.Success(Unit),
                                window.withDesktopHandle { handle ->
                                    val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                    ObjCRuntime.autoreleasePool {
                                        NSView(
                                            MemorySegment.ofAddress(appKit.nsViewAddress.toLong()),
                                        ).keyDown(nativeKeyDownEvent())
                                    }
                                },
                            )
                            val sourceKeyEvent = withTimeout(5.seconds) {
                                inputEvents.receiveInputEvent<InputEvent.Key> {
                                    it.keyState == KeyState.Pressed && it.physicalKey == injectedPhysicalKey
                                }
                            }
                            assertEquals(injectedPhysicalKey, sourceKeyEvent.physicalKey)
                            assertTrue(
                                injectedPhysicalKey in window.surface.input.state.value.keyboard.pressedKeys,
                                "the injected key must remain attached to the source window",
                            )
                            assertFalse(
                                injectedPhysicalKey in isolatedWindow.surface.input.state.value.keyboard.pressedKeys,
                                "the injected key must not cross to the isolated window",
                            )
                            // Pointer motion belongs to the physical host desktop and may legitimately
                            // reach the newly opened window. The synthetic key dispatched to `window`
                            // must not cross to `isolatedWindow`.
                            assertNull(
                                withTimeoutOrNull(200.milliseconds) {
                                    isolatedInputEvents.receiveInputEvent<InputEvent.Key> {
                                        it.physicalKey == injectedPhysicalKey
                                    }
                                },
                            )
                            nativeInputIsolationObserved.set(true)
                        } finally {
                            isolatedInputCollector.cancel()
                            if (isolatedWindow.state.value.phase != WindowPhase.Closed) {
                                assertIs<WindowCloseOutcome.Accepted>(
                                    isolatedWindow.close().appKitSuccessValue(),
                                )
                                withTimeout(5.seconds) {
                                    isolatedWindow.state.first { it.phase == WindowPhase.Closed }
                                }
                            }
                        }

                        proofStage.set("surface-resize")
                        val resized = LogicalSize(360.0, 220.0)
                        val beforeResizeRevision = window.surface.state.value.revision.value
                        assertEquals(
                            KadreResult.Success(Unit),
                            window.withDesktopHandle { handle ->
                                val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                ObjCRuntime.autoreleasePool {
                                    NSWindow(
                                        MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()),
                                    ).setContentSize(NSSize(resized.width, resized.height))
                                }
                            },
                        )
                        val resizeEvent = withTimeout(5.seconds) {
                            surfaceEvents.receiveSurfaceEvent<SurfaceEvent.MetricsChanged> {
                                it.state.logicalSize == resized &&
                                    it.state.revision.value > beforeResizeRevision
                            }
                        }
                        assertEquals(resized, resizeEvent.state.logicalSize)
                        assertTrue(
                            window.surface.state.value.revision.value >= resizeEvent.state.revision.value,
                        )
                        nativeSurfaceResizeObserved.set(true)

                        proofStage.set("surface-redraw")
                        repeat(8) {
                            assertEquals(KadreResult.Success(Unit), window.surface.requestRedraw())
                        }
                        val redrawEvent = withTimeout(5.seconds) {
                            surfaceEvents.receiveSurfaceEvent<SurfaceEvent.RedrawRequested>()
                        }
                        assertTrue(
                            window.surface.state.value.revision.value >= redrawEvent.stateRevision.value,
                        )
                        assertNull(
                            withTimeoutOrNull(200.milliseconds) {
                                surfaceEvents.receiveSurfaceEvent<SurfaceEvent.RedrawRequested>()
                            },
                        )
                        nativeSurfaceRedrawObserved.set(true)

                        // Sentinel: the close stages below close the proof's working window
                        // and keep observing the two-phase close and the post-close surface
                        // teardown from inside the app coroutine; under the fixed
                        // last-container rule a second window stays open so the session
                        // survives the close-then-observe sequence. The sentinel is closed
                        // at the end of the proof, before the explicit stop — the session's
                        // component close must never revoke a still-open window on an
                        // AppKit run loop that is already stopping.
                        val sentinel = assertIs<WindowRequestOutcome.OpenedHere>(
                            windows.requestWindow(WindowSpec(title = "Kadre O3 close sentinel"))
                                .appKitSuccessValue()
                                .await(),
                        ).window
                        sentinelWindow = sentinel
                        proofStage.set("native-close-reject")
                        val performNativeUserClose: suspend () -> Unit = {
                            assertEquals(
                                KadreResult.Success(Unit),
                                window.withDesktopHandle { handle ->
                                    val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
                                    assertTrue(appKit.nsWindowAddress != 0uL)
                                    assertTrue(appKit.nsViewAddress != 0uL)
                                    publicHandleObserved.set(true)
                                    ObjCRuntime.autoreleasePool {
                                        NSWindow(
                                            MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()),
                                        ).performClose(MemorySegment.NULL)
                                    }
                                },
                            )
                        }

                        val closeEventTrace = ArrayDeque<WindowEvent>()
                        suspend fun awaitCloseRequested(stage: String): WindowEvent.CloseRequested =
                            withTimeout(5.seconds) {
                                while (true) {
                                    val event = events.receive()
                                    if (closeEventTrace.size == 8) closeEventTrace.removeFirst()
                                    closeEventTrace.addLast(event)
                                    when (event) {
                                        is WindowEvent.CloseRequested -> return@withTimeout event
                                        is WindowEvent.GeometryChanged -> Unit
                                        else -> error(
                                            "$stage expected CloseRequested after geometry observations; " +
                                                "received $event, trace=$closeEventTrace",
                                        )
                                    }
                                }
                                error("unreachable")
                            }

                        performNativeUserClose()
                        val rejected = awaitCloseRequested("native-close-reject")
                        assertEquals(
                            WindowCloseResponseOutcome.KeptOpen,
                            window.respondToCloseRequest(rejected.requestId, WindowCloseDecision.Reject)
                                .appKitSuccessValue(),
                        )
                        assertEquals(WindowPhase.Open, window.state.value.phase)
                        nativeRejectObserved.set(true)

                        proofStage.set("native-close-accept")
                        performNativeUserClose()
                        val accepted = awaitCloseRequested("native-close-accept")
                        val closing = assertIs<WindowCloseResponseOutcome.Closing>(
                            window.respondToCloseRequest(accepted.requestId, WindowCloseDecision.Accept)
                                .appKitSuccessValue(),
                        )
                        val terminal = withTimeout(5.seconds) {
                            assertIs<WindowEvent.Closing>(events.receive())
                        }
                        assertEquals(closing.operationId, terminal.operationId)
                        withTimeout(5.seconds) { window.state.first { it.phase == WindowPhase.Closed } }
                        val terminalSurface = withTimeout(5.seconds) {
                            window.surface.state.first {
                                it.attachment == SurfaceAttachmentState.Detached
                            }
                        }
                        assertEquals(terminalSurface, window.surface.state.value)
                        withTimeout(5.seconds) { surfaceCollector.join() }
                        val terminalEventCount = surfaceEventCount.get()
                        assertNull(
                            withTimeoutOrNull(200.milliseconds) {
                                window.surface.state.first {
                                    it.revision.value > terminalSurface.revision.value
                                }
                            },
                        )
                        assertEquals(terminalEventCount, surfaceEventCount.get())
                        assertTrue(surfaceEventStateWasVisible.get())
                        assertEquals(
                            KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Surface)),
                            window.surface.requestRedraw(),
                        )
                        withTimeout(5.seconds) {
                            windows.state.first { manager -> manager.windows.none { it === window } }
                        }
                        terminalCloseObserved.set(true)
                        nativeSurfaceTerminalObserved.set(true)
                        collector.cancel()
                        inputCollector.cancel()

                        // The sentinel outlived the terminal record; close it now, before
                        // the explicit stop (see the comment at its opening). Closing the
                        // last container may let the watcher complete the session first;
                        // the catch below treats that cancellation as the expected exit.
                        assertIs<WindowCloseOutcome.Accepted>(
                            sentinel.close().appKitSuccessValue(),
                        )
                        withTimeout(5.seconds) {
                            sentinel.state.first { it.phase == WindowPhase.Closed }
                        }
                        proofStage.set("session-stop")
                        stopRequestedOffMainThread.set(!native.isMainThread())
                        requestStop()
                        } catch (failure: Throwable) {
                            if (
                                failure is kotlin.coroutines.cancellation.CancellationException &&
                                terminalCloseObserved.get() &&
                                !kotlinx.coroutines.currentCoroutineContext().isActive
                            ) {
                                // The last-container rule completed the session while the
                                // sentinel was closing: the expected exit, not a proof failure.
                                throw failure
                            }
                            proofFailure.set(failure)
                            displaySnapshotFailure.get()?.let(failure::addSuppressed)
                            openedWindow?.let { window ->
                                if (window.state.value.phase != WindowPhase.Closed) {
                                    try {
                                        window.close()
                                        withTimeout(5.seconds) {
                                            window.state.first { it.phase == WindowPhase.Closed }
                                        }
                                    } catch (cleanupFailure: Throwable) {
                                        failure.addSuppressed(cleanupFailure)
                                    }
                                }
                            }
                            sentinelWindow?.let { sentinel ->
                                if (sentinel.state.value.phase != WindowPhase.Closed) {
                                    try {
                                        sentinel.close()
                                        withTimeout(5.seconds) {
                                            sentinel.state.first { it.phase == WindowPhase.Closed }
                                        }
                                    } catch (cleanupFailure: Throwable) {
                                        failure.addSuppressed(cleanupFailure)
                                    }
                                }
                            }
                            throw failure
                        }
                    }
                },
                KadrePolicies.Default,
            ),
        )

        proofFailure.get()?.let { failure ->
            throw AssertionError("O3 proof stage: ${proofStage.get()}", failure)
        }
        // The sentinel close and the explicit requestStop race the watcher's last-container
        // completion: the proof may stop the session itself, or the sentinel's close may
        // complete it first. Either terminal outcome is the honest exit.
        assertTrue(
            result == KadreResult.Success(SessionOutcome.Completed) ||
                result == KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.ApplicationRequested)),
            "unexpected O3 proof exit: $result",
        )
        assertTrue(
            stopRequestedOffMainThread.get() ||
                result == KadreResult.Success(SessionOutcome.Completed),
            "the loop must stop by an explicit off-main-thread request or by the last-container rule",
        )
        assertTrue(publicHandleObserved.get())
        assertTrue(nativeRejectObserved.get())
        assertTrue(terminalCloseObserved.get())
        assertTrue(nativeSurfaceResizeObserved.get())
        assertTrue(nativeSurfaceFocusObserved.get())
        assertTrue(nativeSurfaceVisibilityObserved.get())
        assertTrue(nativeSurfaceRedrawObserved.get())
        assertTrue(nativeSurfaceTerminalObserved.get())
        assertTrue(nativeInputEventStateObserved.get())
        assertTrue(nativeInputFocusResetObserved.get())
        assertTrue(nativeInputIsolationObserved.get())
        assertTrue(displayCapabilityObserved.get())
    }


    @Test
    fun publishedKffiScrollPostingAcceptsDiscreteAndPreciseCoreGraphicsEventsOnMacOs() {
        if (!isMacOs()) return

        ObjCRuntime.autoreleasePool {
            val application = NSApplication(NSApplication.sharedApplication())
            val discrete = AppKitScrollWheelEvent(
                    CGScrollEventUnit.kCGScrollEventUnitLine,
                    deltaX = 3.0,
                    deltaY = -5.0,
                    phase = CGScrollPhase.kCGScrollPhaseChanged,
                    momentumPhase = CGMomentumScrollPhase.kCGMomentumScrollPhaseNone,
                    isContinuous = false,
                )
            val precise = AppKitScrollWheelEvent(
                    CGScrollEventUnit.kCGScrollEventUnitPixel,
                    deltaX = 12.0,
                    deltaY = -8.0,
                    phase = CGScrollPhase.kCGScrollPhaseChanged,
                    momentumPhase = CGMomentumScrollPhase.kCGMomentumScrollPhaseContinue,
                    isContinuous = true,
                )
            application.postScrollWheelEvent(discrete)
            application.postScrollWheelEvent(precise)
            val first = NSEvent(application.nextEventMatchingMask_untilDate_inMode_dequeue(
                NSEventMask.NSEventMaskScrollWheel, NSDate_distantFuture(), NSDefaultRunLoopMode, true,
            ))
            val second = NSEvent(application.nextEventMatchingMask_untilDate_inMode_dequeue(
                NSEventMask.NSEventMaskScrollWheel, NSDate_distantFuture(), NSDefaultRunLoopMode, true,
            ))
            val third = application.nextEventMatchingMask_untilDate_inMode_dequeue(
                NSEventMask.NSEventMaskScrollWheel, NSDate_date(), NSDefaultRunLoopMode, true,
            )
            assertEquals(org.graphiks.kffi.objc.NSEventType.NSEventTypeScrollWheel, first.type())
            assertEquals(org.graphiks.kffi.objc.NSEventType.NSEventTypeScrollWheel, second.type())
            assertEquals(3.0, first.deltaX())
            assertEquals(-5.0, first.deltaY())
            assertFalse(first.hasPreciseScrollingDeltas())
            assertEquals(12.0, second.deltaX())
            assertEquals(-8.0, second.deltaY())
            assertTrue(second.hasPreciseScrollingDeltas())
            assertEquals(0L, first.windowNumber())
            assertEquals(0L, second.windowNumber())
            assertEquals(NSEventPhase.NSEventPhaseChanged, first.phase())
            assertEquals(NSEventPhase.NSEventPhaseChanged, second.phase())
            assertEquals(NSEventPhase.NSEventPhaseNone, first.momentumPhase())
            assertEquals(NSEventPhase.NSEventPhaseChanged, second.momentumPhase())
            assertTrue(third.address() == 0L)
        }
    }

    @Test
    fun realKffiPendingStopIsConsumedOnMacOs() {
        if (!isMacOs()) return
        val native = KffiAppKitNativeApplication()

        // Request before run() on purpose: this proves the pending-stop handoff separately from
        // the active-loop wakeup scenario above.
        val stop = native.requestStop()
        native.run()

        assertEquals(AppKitStopResult.Accepted, stop.await())
    }

    @Test
    fun realKffiLifecycleSourceStopsDeliveringAfterCloseOnMacOs() {
        if (!isMacOs()) return
        val application = ObjCRuntime.autoreleasePool {
            NSApplication(NSApplication.sharedApplication())
        }
        val center = ObjCRuntime.autoreleasePool {
            NSNotificationCenter(NSNotificationCenter.defaultCenter())
        }
        val observed = AtomicReference<AppKitLifecycleSignal?>(null)
        val observation = KffiAppKitLifecycleSource().start { observed.set(it) }

        try {
            center.postAppKitHideNotification(application)
            assertEquals(AppKitLifecycleSignal.DidHide, observed.get())

            observation.close()
            observed.set(null)
            center.postAppKitHideNotification(application)
            assertNull(observed.get())
        } finally {
            observation.close()
        }
    }

}

private class RecordingNativeApplication(
    private val mainThread: Boolean = true,
    private val runFailure: RuntimeException? = null,
) : AppKitNativeApplication {
    var mainThreadCheckCount: Int = 0
        private set
    var runCount: Int = 0
        private set
    var stopCount: Int = 0
        private set

    override fun isMainThread(): Boolean {
        mainThreadCheckCount += 1
        return mainThread
    }

    override fun isRunning(): Boolean = false

    override fun startLifecycleObservation(listener: (AppKitLifecycleSignal) -> Unit): AutoCloseable =
        AutoCloseable { }

    override fun run() {
        runCount += 1
        runFailure?.let { throw it }
    }

    override fun requestStop(): AppKitStopRequest {
        stopCount += 1
        return AppKitStopRequest { AppKitStopResult.Accepted }
    }

    override fun emergencyStop() = Unit
}

/**
 * The ownership-run fake native: `run` blocks on the owned loop exactly like the real
 * AppKit main loop, and `requestStop` releases it. Proofs drive the session from inside
 * the application while the loop holds the calling thread.
 */
private class StandaloneLoopNativeApplication : AppKitNativeApplication {
    private val stop = CountDownLatch(1)
    var runCount: Int = 0
        private set
    var stopCount: Int = 0
        private set
    val attentionRequests = mutableListOf<WindowAttention>()
    val cancelledAttentionTokens = mutableListOf<Long>()
    private var nextAttentionToken = 1L

    override fun isMainThread(): Boolean = true

    override fun isRunning(): Boolean = true

    override fun startLifecycleObservation(listener: (AppKitLifecycleSignal) -> Unit): AutoCloseable =
        AutoCloseable { }

    override fun requestUserAttention(attention: WindowAttention): Long =
        nextAttentionToken++.also { attentionRequests += attention }

    override fun cancelUserAttentionRequest(token: Long) {
        cancelledAttentionTokens += token
    }

    override fun run() {
        runCount += 1
        check(stop.await(20, TimeUnit.SECONDS)) { "test run loop was never stopped" }
    }

    override fun requestStop(): AppKitStopRequest {
        stopCount += 1
        stop.countDown()
        return AppKitStopRequest { AppKitStopResult.Accepted }
    }

    override fun emergencyStop() {
        stop.countDown()
    }
}

private class StopDrivenNativeApplication : AppKitNativeApplication {
    val trace = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val stop = CountDownLatch(1)
    var stopCount: Int = 0
        private set

    override fun isMainThread(): Boolean = true

    override fun isRunning(): Boolean = false

    override fun startLifecycleObservation(listener: (AppKitLifecycleSignal) -> Unit): AutoCloseable =
        AutoCloseable { }

    override fun run() {
        trace += "run"
        stop.await()
    }

    override fun requestStop(): AppKitStopRequest {
        trace += "stop"
        stopCount += 1
        stop.countDown()
        return AppKitStopRequest { AppKitStopResult.Accepted }
    }

    override fun emergencyStop() {
        stop.countDown()
    }
}

private class CancellationNativeApplication(
    private val applicationStarted: CountDownLatch,
    private val cancellation: kotlinx.coroutines.CancellationException,
) : AppKitNativeApplication {
    var stopCount: Int = 0
        private set

    override fun isMainThread(): Boolean = true

    override fun isRunning(): Boolean = false

    override fun startLifecycleObservation(listener: (AppKitLifecycleSignal) -> Unit): AutoCloseable =
        AutoCloseable { }

    override fun run() {
        check(applicationStarted.await(2, TimeUnit.SECONDS)) { "application did not start" }
        throw cancellation
    }

    override fun requestStop(): AppKitStopRequest {
        stopCount += 1
        return AppKitStopRequest { AppKitStopResult.Accepted }
    }

    override fun emergencyStop() = Unit
}

private class FailingStopNativeApplication : AppKitNativeApplication {
    private val stop = CountDownLatch(1)
    var stopCount: Int = 0
        private set
    var emergencyStopCount: Int = 0
        private set

    override fun isMainThread(): Boolean = true

    override fun isRunning(): Boolean = false

    override fun startLifecycleObservation(listener: (AppKitLifecycleSignal) -> Unit): AutoCloseable =
        AutoCloseable { }

    override fun run() {
        stop.await()
    }

    override fun requestStop(): AppKitStopRequest {
        stopCount += 1
        throw IllegalStateException("native stop")
    }

    override fun emergencyStop() {
        emergencyStopCount += 1
        stop.countDown()
    }
}

/** Native sender only: the destination remains the real Kadre-owned NSView. */
private class NativePublicDropSender(text: String) : AutoCloseable {
    private var pasteboardOwner: ObjCStrongRef<NSPasteboard>? = NSPasteboard.pasteboardWithUniqueName().let {
        check(it != MemorySegment.NULL) { "AppKit did not create a private pasteboard" }
        NSPasteboard(it).retainStrong()
    }
    private val instance = try {
        Arena.ofConfined().use { arena ->
            val pasteboard = checkNotNull(pasteboardOwner).value
            val type = ObjCRuntime.newNSString(arena, "public.utf8-plain-text")
            pasteboard.declareTypes_owner(NSArray_arrayWithObject(type), MemorySegment.NULL)
            check(pasteboard.setString_forType(ObjCRuntime.newNSString(arena, text), type))
        }
        ObjCManagedClass.registerOnce(
            superclassName = "NSObject",
            protocols = setOf("NSDraggingInfo"),
            methods = mapOf(
                "draggingLocation" to ObjCMethodSignatures.Point,
                "draggingPasteboard" to ObjCMethodSignatures.Object,
            ),
        ).createInstance {
            onPoint("draggingLocation", fallback = NSPoint(0.0, 0.0)) { NSPoint(12.5, 24.0) }
            onObject("draggingPasteboard", fallback = null) { pasteboardOwner?.value }
        }
    } catch (failure: Throwable) {
        invalidatePasteboard()
        throw failure
    }

    val pointer: MemorySegment get() = instance.receiver.ptr

    fun invalidatePasteboard() {
        val owner = pasteboardOwner ?: return
        pasteboardOwner = null
        try {
            owner.value.clearContents()
            Arena.ofConfined().use { arena ->
                assertEquals(
                    MemorySegment.NULL,
                    owner.value.stringForType(ObjCRuntime.newNSString(arena, "public.utf8-plain-text")),
                )
            }
        } finally {
            try {
                owner.value.releaseGlobally()
            } finally {
                owner.close()
            }
        }
    }

    override fun close() {
        try {
            instance.close()
        } finally {
            invalidatePasteboard()
        }
    }
}

private fun isMacOs(): Boolean = System.getProperty("os.name", "").let { name ->
    name.contains("Mac", ignoreCase = true) || name.contains("Darwin", ignoreCase = true)
}

private class ProviderDisplayPort : DisplayPort {
    var closeCount: Int = 0
        private set

    override val enumerationCapability: Capability<Unit> = Capability.Supported(Unit, FeatureAvailability.Available)

    override suspend fun requestSnapshot(): KadreResult<DisplayPortSnapshot> =
        KadreResult.Success(DisplayPortSnapshot(primaryKey = null, displays = emptyList()))

    override fun installSnapshotObserver(
        observer: (KadreResult<DisplayPortSnapshot>) -> Unit,
    ): AutoCloseable = AutoCloseable {}

    override fun close() {
        closeCount += 1
    }
}

private class ProviderExclusiveDisplayNative : AppKitDisplayNative {
    override val enumerationCapability: Capability<Unit> = Capability.Supported(Unit, FeatureAvailability.Available)

    override fun snapshot(): DisplayPortSnapshot = DisplayPortSnapshot(
        primaryKey = 17L,
        displays = listOf(
            DisplayPortDisplay(
                key = 17L,
                type = org.graphiks.kadre.display.DisplayType.Physical,
                name = "Exclusive capability display",
                bounds = PhysicalRect(PhysicalPoint(0, 0), PhysicalSize(1920, 1080)),
                workArea = PhysicalRect(PhysicalPoint(0, 0), PhysicalSize(1920, 1040)),
                scaleFactor = 2.0,
                currentModeKey = 701L,
                modes = listOf(DisplayPortMode(701L, PhysicalSize(1920, 1080), 60.0, 24)),
            ),
        ),
    )

    override fun observeReconfiguration(listener: () -> Unit): AutoCloseable = AutoCloseable {}

    override fun close() = Unit
}

private class ProviderMemoryPressureNative : AppKitMemoryPressureNative {
    private var listener: ((MemoryPressureLevel) -> Unit)? = null

    override fun open(listener: (MemoryPressureLevel) -> Unit): AutoCloseable {
        check(this.listener == null) { "memory-pressure source is already open" }
        this.listener = listener
        return AutoCloseable { this.listener = null }
    }

    fun emit(level: MemoryPressureLevel) {
        checkNotNull(listener)(level)
    }
}

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private fun runPublicAppKitGeometrySession(
    policy: KadrePolicy = KadrePolicies.Default,
    exercise: suspend KadreScope.() -> Unit,
) {
    if (!isMacOs()) return
    val native = KffiAppKitNativeApplication()
    val provider = AppKitBackendProvider.forTesting(native, AppKitProcessBroker()) { true }
    val exerciseFailure = AtomicReference<Throwable?>(null)
    val result = provider.run(
        DesktopRunRequest(
            KadreApplicationFactory {
                KadreApplication {
                    withTimeout(5.seconds) {
                        while (!native.isRunning()) yield()
                    }
                    try {
                        exercise()
                    } catch (failure: Throwable) {
                        exerciseFailure.set(failure)
                        throw failure
                    } finally {
                        windows.state.value.windows.forEach { window ->
                            if (window.state.value.phase != WindowPhase.Closed) {
                                window.close().appKitSuccessValue()
                                withTimeout(5.seconds) {
                                    window.state.first { it.phase == WindowPhase.Closed }
                                }
                            }
                        }
                        requestStop()
                    }
                }
            },
            policy = policy,
        ),
    )
    exerciseFailure.get()?.let { throw it }
    // Under the fixed last-container rule the proof's exit is a race the runtime must
    // resolve either way: the watcher completing the session when its last window
    // closes, or the application's own requestStop landing first.
    assertTrue(
        result == KadreResult.Success(SessionOutcome.Completed) ||
            result == KadreResult.Success(SessionOutcome.Stopped(SessionStopReason.ApplicationRequested)),
        "unexpected proof exit: $result",
    )
}

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun KadreScope.openPublicGeometryWindow(title: String): Window =
    openPublicGeometryWindow(WindowSpec(title = title))

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun KadreScope.openPublicGeometryWindow(spec: WindowSpec): Window =
    assertIs<WindowRequestOutcome.OpenedHere>(
        windows.requestWindow(spec).appKitSuccessValue().await(),
    ).window

private data class NativePublicWindowChrome(
    val decorations: WindowDecorations,
    val resizable: Boolean,
    val closeHidden: Boolean?,
    val miniaturizeHidden: Boolean?,
    val zoomHidden: Boolean?,
)

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun readNativeWindowChrome(window: Window): NativePublicWindowChrome =
    assertIs<KadreResult.Success<NativePublicWindowChrome>>(
        window.withDesktopHandle { handle ->
            val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
            ObjCRuntime.autoreleasePool {
                val native = NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                val style = native.styleMask()
                val decorations = if (style.contains(NSWindowStyleMask.NSWindowStyleMaskTitled)) {
                    WindowDecorations.System
                } else {
                    WindowDecorations.Borderless
                }
                if (decorations == WindowDecorations.Borderless) {
                    NativePublicWindowChrome(
                        decorations = decorations,
                        resizable = style.contains(NSWindowStyleMask.NSWindowStyleMaskResizable),
                        closeHidden = null,
                        miniaturizeHidden = null,
                        zoomHidden = null,
                    )
                } else {
                    NativePublicWindowChrome(
                        decorations = decorations,
                        resizable = style.contains(NSWindowStyleMask.NSWindowStyleMaskResizable),
                        closeHidden = NSButton(
                            native.standardWindowButton(NSWindowButton.NSWindowCloseButton),
                        ).isHidden(),
                        miniaturizeHidden = NSButton(
                            native.standardWindowButton(NSWindowButton.NSWindowMiniaturizeButton),
                        ).isHidden(),
                        zoomHidden = NSButton(
                            native.standardWindowButton(NSWindowButton.NSWindowZoomButton),
                        ).isHidden(),
                    )
                }
            }
        },
    ).value

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun readNativeWindowLevel(window: Window): Long =
    assertIs<KadreResult.Success<Long>>(
        window.withDesktopHandle { handle ->
            val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
            ObjCRuntime.autoreleasePool {
                NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong())).level()
            }
        },
    ).value

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private data class NativeWindowConstraints(
    val minimumWidth: Double,
    val minimumHeight: Double,
    val maximumWidth: Double,
    val maximumHeight: Double,
)

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun readNativeConstraints(window: Window): NativeWindowConstraints =
    assertIs<KadreResult.Success<NativeWindowConstraints>>(
        window.withDesktopHandle { handle ->
            val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
            ObjCRuntime.autoreleasePool {
                val native = NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                val minimum = native.contentMinSize()
                val maximum = native.contentMaxSize()
                NativeWindowConstraints(
                    minimumWidth = minimum.width,
                    minimumHeight = minimum.height,
                    maximumWidth = maximum.width,
                    maximumHeight = maximum.height,
                )
            }
        },
    ).value

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun setNativeContentSize(window: Window, size: LogicalSize) {
    assertEquals(
        KadreResult.Success(Unit),
        window.withDesktopHandle { handle ->
            val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
            ObjCRuntime.autoreleasePool {
                NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                    .setContentSize(NSSize(size.width, size.height))
            }
        },
    )
}

@OptIn(
    org.graphiks.kadre.diagnostics.DelicateKadreApi::class,
    org.graphiks.kadre.diagnostics.KadrePlatformApi::class,
)
private suspend fun readNativeContentSize(window: Window): LogicalSize =
    assertIs<KadreResult.Success<LogicalSize>>(
        window.withDesktopHandle { handle ->
            val appKit = assertIs<DesktopNativeWindowHandle.AppKit>(handle)
            ObjCRuntime.autoreleasePool {
                NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong()))
                    .contentRectForFrameRect(
                        NSWindow(MemorySegment.ofAddress(appKit.nsWindowAddress.toLong())).frame(),
                    )
                    .size
                    .let { size -> LogicalSize(size.width, size.height) }
            }
        },
    ).value

private fun KadreResult<KadreSession>.requireSession(): KadreSession =
    (this as? KadreResult.Success)?.value ?: error("Expected a Kadre session, got $this")


private fun NSNotificationCenter.postAppKitHideNotification(application: NSApplication) {
    postAppKitNotification("NSApplicationDidHideNotification", application)
}

private fun NSNotificationCenter.postAppKitNotification(name: String, application: NSApplication) {
    ObjCRuntime.autoreleasePool {
        postNotificationName_object(
            ObjCRuntime.newNSString(Arena.global(), name),
            application.ptr,
        )
    }
}

private fun nativeKeyDownEvent(): MemorySegment =
    NSEvent.keyEventWithType_location_modifierFlags_timestamp_windowNumber_context_characters_charactersIgnoringModifiers_isARepeat_keyCode(
        type = NSEventType.NSEventTypeKeyDown,
        location = NSPoint(12.5, 4.0),
        flags = NSEventModifierFlags.NSEventModifierFlagShift,
        time = 1.0,
        wNum = 0L,
        unusedPassNil = MemorySegment.NULL,
        keys = "A",
        ukeys = "a",
        flag = false,
        code = 0x00,
    )

private suspend inline fun <reified T : InputEvent> Channel<InputEvent>.receiveInputEvent(
    predicate: (T) -> Boolean = { true },
): T {
    while (true) {
        val event = receive()
        if (event is T && predicate(event)) return event
    }
}

private suspend inline fun <reified T : SurfaceEvent> Channel<SurfaceEvent>.receiveSurfaceEvent(
    predicate: (T) -> Boolean = { true },
): T {
    while (true) {
        val event = receive()
        if (event is T && predicate(event)) return event
    }
}
