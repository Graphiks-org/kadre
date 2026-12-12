@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.appkit

import org.graphiks.kadre.internal.runtime.RuntimeDesktopNativeWindowHandle
import org.graphiks.kadre.internal.runtime.SurfaceMetrics
import org.graphiks.kadre.input.KeyLocation
import org.graphiks.kadre.input.KeyState
import org.graphiks.kadre.input.GestureKind
import org.graphiks.kadre.input.KeyboardModifiers
import org.graphiks.kadre.input.LogicalKey
import org.graphiks.kadre.input.PhysicalKey
import org.graphiks.kadre.input.PointerKind
import org.graphiks.kadre.input.TouchPhase
import org.graphiks.kadre.surface.LogicalDelta
import org.graphiks.kadre.surface.LogicalPoint
import org.graphiks.kadre.surface.LogicalInsets
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.surface.SurfaceAppearance
import org.graphiks.kadre.surface.SurfaceContrast
import org.graphiks.kadre.surface.SurfaceFocus
import org.graphiks.kadre.surface.SurfaceOcclusion
import org.graphiks.kadre.surface.SurfaceTheme
import org.graphiks.kadre.surface.SurfaceVisibility
import org.graphiks.kadre.surface.toPhysical
import org.graphiks.kadre.window.WindowSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

class AppKitSurfacePeerTest {
    @Test
    fun observationRegistrationFollowsCompleteWindowPreparation() {
        val port = RecordingSurfacePort()

        val peer = AppKitWindowPeer.prepare(PEER_ID, WindowSpec(), port) { }

        assertEquals(
            listOf(
                "create:window",
                "create:view",
                "create:delegate",
                "attach:view",
                "attach:delegate",
                "present",
                "observe:surface",
            ),
            port.trace,
        )
        assertEquals(initialSnapshot(), peer.initialSurfaceSnapshot)
    }

    @Test
    fun callbacksFreezeValuesOnMainThreadAndCollapseDuplicateNativeUpdates() {
        val port = RecordingSurfacePort()
        val stimuli = mutableListOf<AppKitSurfaceStimulus>()
        AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = stimuli::add,
        )
        port.trace.clear()

        port.emitMetrics()
        port.surface.nativeLogicalSize = LogicalSize(640.0, 360.0)
        port.surface.nativeScaleFactor = 2.0
        port.emitMetrics()
        port.surface.nativeLogicalSize = LogicalSize(800.0, 450.0)
        port.surface.nativeScaleFactor = 1.0
        port.emitMetrics()
        port.emitFocus(SurfaceFocus.Unfocused)
        port.emitFocus(SurfaceFocus.Unfocused)
        port.emitVisibility(SurfaceVisibility.Hidden, SurfaceOcclusion.Unknown)
        port.emitVisibility(SurfaceVisibility.Hidden, SurfaceOcclusion.Unknown)
        port.emitAppearance(SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.Normal))
        port.emitAppearance(SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.Normal))
        port.emitAppearance(SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.High))
        port.emitAppearance(SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.High))

        assertEquals(
            listOf(
                AppKitSurfaceStimulus.MetricsChanged(PEER_ID, metrics(LogicalSize(640.0, 360.0), 2.0)),
                AppKitSurfaceStimulus.MetricsChanged(PEER_ID, metrics(LogicalSize(800.0, 450.0), 1.0)),
                AppKitSurfaceStimulus.FocusChanged(PEER_ID, SurfaceFocus.Unfocused),
                AppKitSurfaceStimulus.VisibilityChanged(
                    PEER_ID,
                    SurfaceVisibility.Hidden,
                    SurfaceOcclusion.Unknown,
                ),
                AppKitSurfaceStimulus.AppearanceChanged(
                    PEER_ID,
                    SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.Normal),
                ),
                AppKitSurfaceStimulus.AppearanceChanged(
                    PEER_ID,
                    SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.High),
                ),
            ),
            stimuli,
        )
        assertTrue(port.surface.everyCaptureWasOnMainThread)
    }

    @Test
    fun callbackConsumerRunsWithoutThePeerAdmissionLock() {
        val port = RecordingSurfacePort()
        val closeCompleted = CountDownLatch(1)
        val closeCompletedBeforeConsumerReturned = AtomicBoolean(false)
        lateinit var peer: AppKitWindowPeer
        peer = AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = {
                Thread.ofPlatform().start {
                    try {
                        peer.close()
                    } finally {
                        closeCompleted.countDown()
                    }
                }
                closeCompletedBeforeConsumerReturned.set(closeCompleted.await(1, TimeUnit.SECONDS))
            },
        )

        port.emitFocus(SurfaceFocus.Unfocused)

        assertTrue(closeCompleted.await(2, TimeUnit.SECONDS))
        assertTrue(closeCompletedBeforeConsumerReturned.get())
    }

    @Test
    fun redrawCompletionIsImmutableAndGenerationSafe() {
        val port = RecordingSurfacePort()
        val stimuli = mutableListOf<AppKitSurfaceStimulus>()
        val peer = AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = stimuli::add,
        )
        port.trace.clear()

        peer.requestRedraw(17L)

        assertEquals(listOf("redraw:17"), port.trace)
        assertEquals(
            listOf<AppKitSurfaceStimulus>(AppKitSurfaceStimulus.RedrawConsumed(PEER_ID, 17L)),
            stimuli,
        )
    }

    @Test
    fun observerRevocationPrecedesEveryNativeReleaseAndRejectsLateCallbacks() {
        val port = RecordingSurfacePort()
        val stimuli = mutableListOf<AppKitSurfaceStimulus>()
        val peer = AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = stimuli::add,
        )
        port.trace.clear()
        stimuli.clear()

        peer.close()
        port.forceLateFocus(SurfaceFocus.Unfocused)
        port.forceLateAppearance(SurfaceAppearance(SurfaceTheme.Dark, SurfaceContrast.Normal))
        port.forceLateRedraw(91L)

        assertEquals(
            listOf(
                "revoke:surface",
                "release:surface",
                "revoke:delegate",
                "detach:delegate",
                "release:delegate",
                "detach:view",
                "release:view",
                "close:window",
                "release:window",
            ),
            port.trace,
        )
        assertEquals(emptyList(), stimuli)
    }

    @Test
    fun inputCallbacksFreezeUnknownKeysAndPointerValuesBeforeTheyLeaveTheNativePeer() {
        val port = RecordingSurfacePort(installInput = true)
        val stimuli = mutableListOf<AppKitSurfaceStimulus>()
        AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = stimuli::add,
        )

        port.emitKey(
            AppKitInput.KeyChanged(
                physicalKey = PhysicalKey.Unidentified("mac:65535"),
                logicalKey = LogicalKey.Unidentified(null),
                location = KeyLocation.Standard,
                keyState = KeyState.Pressed,
                repeat = false,
                modifiers = KeyboardModifiers(emptySet()),
            ),
        )
        port.emitPointerMoved(
            AppKitInput.PointerMoved(
                position = LogicalPoint(12.5, 24.0),
                delta = LogicalDelta(-1.5, 3.0),
                pressure = null,
            ),
        )

        assertEquals(
            listOf(
                AppKitSurfaceStimulus.InputObservationChanged(PEER_ID, true, true),
                AppKitSurfaceStimulus.KeyChanged(
                    PEER_ID,
                    AppKitInput.KeyChanged(
                        PhysicalKey.Unidentified("mac:65535"),
                        LogicalKey.Unidentified(null),
                        KeyLocation.Standard,
                        KeyState.Pressed,
                        false,
                        KeyboardModifiers(emptySet()),
                    ),
                ),
                AppKitSurfaceStimulus.PointerInput(
                    PEER_ID,
                    AppKitInput.PointerMoved(
                        LogicalPoint(12.5, 24.0),
                        LogicalDelta(-1.5, 3.0),
                        null,
                    ),
                ),
            ),
            stimuli,
        )
    }

    @Test
    fun inputCallbacksAreRevokedBeforeTheViewIsReleased() {
        val port = RecordingSurfacePort(installInput = true)
        val stimuli = mutableListOf<AppKitSurfaceStimulus>()
        val peer = AppKitWindowPeer.prepare(
            PEER_ID,
            WindowSpec(),
            port,
            acceptSurfaceStimulus = stimuli::add,
        )
        port.trace.clear()
        stimuli.clear()

        peer.close()
        port.forceLateInputObservation()

        assertEquals("revoke:input", port.trace.first())
        assertTrue(port.trace.indexOf("revoke:input") < port.trace.indexOf("release:view"))
        assertEquals<List<AppKitSurfaceStimulus>>(
            listOf(AppKitSurfaceStimulus.InputObservationRevoked(PEER_ID)),
            stimuli,
        )
    }

    private companion object {
        val PEER_ID = AppKitWindowPeerId(211L)
    }
}

private class RecordingSurfacePort(
    private val installInput: Boolean = false,
    private val touchInstalled: Boolean = false,
    private val gestureKinds: Set<GestureKind> = emptySet(),
) : AppKitNativeWindowPort {
    val trace = mutableListOf<String>()
    lateinit var surface: RecordingSurfaceOwner
    private var input: RecordingInputOwner? = null
    private lateinit var delegate: RecordingSurfaceDelegateOwner
    private val mainThread = ThreadLocal.withInitial { false }

    override fun isMainThread(): Boolean = mainThread.get()

    override fun <T> onMainThread(block: () -> T): T {
        val previous = mainThread.get()
        mainThread.set(true)
        return try {
            block()
        } finally {
            mainThread.set(previous)
        }
    }

    override fun createWindow(spec: WindowSpec): AppKitNativeWindowOwner =
        RecordingSurfaceWindowOwner(trace).also { trace += "create:window" }

    override fun createContentView(spec: WindowSpec): AppKitNativeViewOwner =
        RecordingSurfaceViewOwner(trace).also { trace += "create:view" }

    override fun createDelegate(
        peerId: AppKitWindowPeerId,
        callbacks: AppKitWindowDelegateCallbacks,
    ): AppKitNativeDelegateOwner = RecordingSurfaceDelegateOwner(trace).also {
        trace += "create:delegate"
        delegate = it
    }

    override fun attachContentView(window: AppKitNativeWindowOwner, view: AppKitNativeViewOwner) {
        trace += "attach:view"
    }

    override fun attachDelegate(window: AppKitNativeWindowOwner, delegate: AppKitNativeDelegateOwner) {
        trace += "attach:delegate"
    }

    override fun present(window: AppKitNativeWindowOwner) {
        trace += "present"
    }

    override fun observeSurface(
        window: AppKitNativeWindowOwner,
        view: AppKitNativeViewOwner,
        callbacks: AppKitSurfaceCallbacks,
    ): AppKitNativeSurfaceObserverOwner = RecordingSurfaceOwner(trace, callbacks, ::isMainThread).also {
        trace += "observe:surface"
        surface = it
    }

    override fun observeInput(
        window: AppKitNativeWindowOwner,
        view: AppKitNativeViewOwner,
        callbacks: AppKitInputCallbacks,
    ): AppKitNativeInputObserverOwner? = if (installInput) {
        RecordingInputOwner(trace, callbacks, touchInstalled, gestureKinds).also { input = it }
    } else {
        null
    }

    override fun detachDelegate(window: AppKitNativeWindowOwner) {
        trace += "detach:delegate"
    }

    override fun detachContentView(window: AppKitNativeWindowOwner) {
        trace += "detach:view"
    }

    override fun closeWindow(window: AppKitNativeWindowOwner) {
        trace += "close:window"
    }

    override fun desktopHandle(
        window: AppKitNativeWindowOwner,
        view: AppKitNativeViewOwner,
    ): RuntimeDesktopNativeWindowHandle.AppKit = RuntimeDesktopNativeWindowHandle.AppKit(1uL, 2uL)

    fun emitMetrics() = onMainThread(surface::emitMetrics)

    fun emitFocus(value: SurfaceFocus) = onMainThread { surface.emitFocus(value) }

    fun emitVisibility(visibility: SurfaceVisibility, occlusion: SurfaceOcclusion) = onMainThread {
        surface.emitVisibility(visibility, occlusion)
    }

    fun emitAppearance(value: SurfaceAppearance) = onMainThread { surface.emitAppearance(value) }

    fun completeRedraw(generation: Long) = onMainThread { surface.completeRedraw(generation) }

    fun forceLateFocus(value: SurfaceFocus) = onMainThread { surface.forceFocusCallback(value) }

    fun forceLateAppearance(value: SurfaceAppearance) = onMainThread { surface.forceAppearanceCallback(value) }

    fun forceLateRedraw(generation: Long) = onMainThread { surface.forceRedrawCallback(generation) }

    fun emitKey(value: AppKitInput.KeyChanged) = onMainThread { checkNotNull(input).emit(value) }

    fun emitPointerMoved(value: AppKitInput.PointerMoved) = onMainThread { checkNotNull(input).emit(value) }

    fun emitTouch(value: AppKitInput.TouchChanged) = onMainThread { checkNotNull(input).emit(value) }

    fun emitGesture(value: AppKitInput.Gesture) = onMainThread { checkNotNull(input).emit(value) }

    fun forceLateInputObservation() = checkNotNull(input).forceObservation()
}

private class RecordingInputOwner(
    private val trace: MutableList<String>,
    private val callbacks: AppKitInputCallbacks,
    override val touchInstalled: Boolean = false,
    override val gestureKinds: Set<GestureKind> = emptySet(),
) : AppKitNativeInputObserverOwner {
    private var accepting = true
    override val keyboardInstalled: Boolean = true
    override val pointerInstalled: Boolean = true

    fun emit(value: AppKitInput) {
        if (accepting) callbacks.input(value)
    }

    fun forceObservation() = callbacks.input(AppKitInput.PointerEntered(LogicalPoint(0.0, 0.0)))

    override fun revokeCallbacks() {
        trace += "revoke:input"
        accepting = false
    }

    override fun close() {
        trace += "release:input"
    }
}

private class RecordingSurfaceOwner(
    private val trace: MutableList<String>,
    private val callbacks: AppKitSurfaceCallbacks,
    private val isMainThread: () -> Boolean,
) : AppKitNativeSurfaceObserverOwner {
    override val initialSnapshot: AppKitSurfaceSnapshot = initialSnapshot()
    var nativeLogicalSize: LogicalSize = initialSnapshot.metrics.logicalSize
    var nativeScaleFactor: Double = initialSnapshot.metrics.scaleFactor
    var everyCaptureWasOnMainThread: Boolean = true
        private set
    private var accepting = true

    fun emitMetrics() {
        everyCaptureWasOnMainThread = everyCaptureWasOnMainThread && isMainThread()
        if (accepting) callbacks.metricsChanged(metrics(nativeLogicalSize, nativeScaleFactor))
    }

    fun emitFocus(value: SurfaceFocus) {
        everyCaptureWasOnMainThread = everyCaptureWasOnMainThread && isMainThread()
        if (accepting) callbacks.focusChanged(value)
    }

    fun emitVisibility(visibility: SurfaceVisibility, occlusion: SurfaceOcclusion) {
        everyCaptureWasOnMainThread = everyCaptureWasOnMainThread && isMainThread()
        if (accepting) callbacks.visibilityChanged(visibility, occlusion)
    }

    fun emitAppearance(value: SurfaceAppearance) {
        everyCaptureWasOnMainThread = everyCaptureWasOnMainThread && isMainThread()
        if (accepting) callbacks.appearanceChanged(value)
    }

    override fun requestRedraw(generation: Long) {
        trace += "redraw:$generation"
        completeRedraw(generation)
    }

    fun completeRedraw(generation: Long) {
        if (accepting) callbacks.redrawConsumed(generation)
    }

    fun forceFocusCallback(value: SurfaceFocus) {
        callbacks.focusChanged(value)
    }

    fun forceAppearanceCallback(value: SurfaceAppearance) {
        callbacks.appearanceChanged(value)
    }

    fun forceRedrawCallback(generation: Long) {
        callbacks.redrawConsumed(generation)
    }

    override fun revokeCallbacks() {
        trace += "revoke:surface"
        accepting = false
    }

    override fun close() {
        trace += "release:surface"
    }
}

private class RecordingSurfaceWindowOwner(private val trace: MutableList<String>) : AppKitNativeWindowOwner {
    override fun close() {
        trace += "release:window"
    }
}

private class RecordingSurfaceViewOwner(private val trace: MutableList<String>) : AppKitNativeViewOwner {
    override fun close() {
        trace += "release:view"
    }
}

private class RecordingSurfaceDelegateOwner(private val trace: MutableList<String>) : AppKitNativeDelegateOwner {
    override fun revokeCallbacks() {
        trace += "revoke:delegate"
    }

    override fun retainAfterFailedDetachment() = Unit

    override fun close() {
        trace += "release:delegate"
    }
}

private fun metrics(logicalSize: LogicalSize, scaleFactor: Double): SurfaceMetrics = SurfaceMetrics(
    logicalSize = logicalSize,
    physicalSize = logicalSize.toPhysical(scaleFactor),
    scaleFactor = scaleFactor,
    safeAreaInsets = LogicalInsets(0.0, 0.0, 0.0, 0.0),
)

private fun initialSnapshot(): AppKitSurfaceSnapshot = AppKitSurfaceSnapshot(
    metrics = metrics(LogicalSize(320.0, 180.0), 1.0),
    focus = SurfaceFocus.Focused,
    visibility = SurfaceVisibility.Visible,
    occlusion = SurfaceOcclusion.Visible,
    appearance = SurfaceAppearance(SurfaceTheme.Light, SurfaceContrast.Normal),
)
