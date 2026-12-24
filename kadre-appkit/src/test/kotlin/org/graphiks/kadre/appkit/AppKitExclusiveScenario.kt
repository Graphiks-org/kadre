@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.abs
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.VideoMode
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.objc.CFArrayGetCount
import org.graphiks.kffi.objc.CFArrayGetValueAtIndex
import org.graphiks.kffi.objc.CFEqual
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGDisplayCopyAllDisplayModes
import org.graphiks.kffi.objc.CGDisplayCopyDisplayMode
import org.graphiks.kffi.objc.CGDisplayModeGetIOFlags
import org.graphiks.kffi.objc.CGDisplayModeGetIODisplayModeID
import org.graphiks.kffi.objc.CGDisplayModeGetPixelHeight
import org.graphiks.kffi.objc.CGDisplayModeGetPixelWidth
import org.graphiks.kffi.objc.CGDisplayModeGetRefreshRate
import org.graphiks.kffi.objc.CGDisplayModeIsUsableForDesktopGUI
import org.graphiks.kffi.objc.CGDisplayModeRelease
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitDisplayServices

internal const val APPKIT_EXCLUSIVE_RUN_DEADLINE_SECONDS: Long = 20L
internal const val APPKIT_EXCLUSIVE_CLEANUP_DEADLINE_SECONDS: Long = 10L

private const val PHASE_DEADLINE_NANOS: Long = 5_000_000_000L
private const val SETTLE_FRAMES: Int = 4
private const val FRAME_SLEEP_MILLIS: Long = 16L
private const val FRAME_TOLERANCE: Double = 0.001
private const val UINT32_MASK: Long = 0xffff_ffffL
private val FRAME_PACE = 16.milliseconds

/** Runs the real primary-display scenario only after the explicit opt-in and OS gates. */
fun main() {
    if (System.getProperty("os.name")?.startsWith("Mac OS") != true ||
        System.getenv("KADRE_APPKIT_EXCLUSIVE_SCENARIO") != "1" ||
        !appKitIsMacOs26OrLater()
    ) {
        println("RESULT skipped: exclusive scenario requires macOS 26+ and KADRE_APPKIT_EXCLUSIVE_SCENARIO=1")
        return
    }

    val log = ExclusiveScenarioLog()
    val application = ExclusiveScenarioApplication(log)
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify(
            "scenario completes without throwing",
            false,
            "${error::class.qualifiedName}: ${error.message}",
        )
        error.printStackTrace()
    } finally {
        try {
            loop.close()
        } catch (error: Throwable) {
            log.verify("event loop closes", false, error.toString())
        }
        application.finishCleanup()
    }
    log.finish()
}

private class ExclusiveScenarioLog {
    private var failures: Int = 0

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures++
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("${if (ok) "PASS" else "FAIL"}  $label$suffix")
    }

    fun finish(): Nothing {
        println(if (failures == 0) "RESULT ok" else "RESULT fail ($failures assertion(s))")
        System.out.flush()
        exitProcess(if (failures == 0) 0 else 1)
    }
}

private enum class ExclusivePhase {
    WAIT_INITIAL,
    FIRST_ACTIVE,
    FIRST_EXIT,
    CREATE_SECOND,
    SECOND_ACTIVE,
    SECOND_CLOSED,
    CLEANING_UP,
    DONE,
}

private data class CheckResult(
    val ok: Boolean,
    val detail: String,
)

private data class AlternateMode(
    val publicMode: VideoMode,
    val identity: Long,
    val usableForDesktopGui: Boolean,
)

private class CopiedDisplayMode(
    val handle: MemorySegment,
    val identity: Long,
    val videoMode: VideoMode,
) : AutoCloseable {
    private var open: Boolean = true

    override fun close() {
        if (!open) return
        CGDisplayModeRelease(handle)
        open = false
    }
}

private data class ScenarioFrame(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
) {
    fun isCloseTo(other: ScenarioFrame): Boolean =
        abs(x - other.x) <= FRAME_TOLERANCE &&
            abs(y - other.y) <= FRAME_TOLERANCE &&
            abs(width - other.width) <= FRAME_TOLERANCE &&
            abs(height - other.height) <= FRAME_TOLERANCE
}

private data class NativeWindowSnapshot(
    val styleMask: Long,
    val frame: ScenarioFrame,
    val level: Long,
) {
    fun restorationCheck(actual: NativeWindowSnapshot): CheckResult {
        val ok = styleMask == actual.styleMask &&
            level == actual.level &&
            frame.isCloseTo(actual.frame)
        return CheckResult(ok, "expected=$this actual=$actual")
    }

    companion object {
        fun capture(window: NSWindow): NativeWindowSnapshot {
            val nativeFrame = window.frame()
            val origin = nativeFrame.origin
            val size = nativeFrame.size
            return NativeWindowSnapshot(
                styleMask = window.styleMask().rawValue,
                frame = ScenarioFrame(origin.x, origin.y, size.width, size.height),
                level = window.level(),
            )
        }
    }
}

private data class SurfaceGeometry(
    val sizePx: PhysicalSize,
    val sizeLogical: LogicalSize,
    val scale: ScaleFactor,
) {
    companion object {
        fun capture(window: Window): SurfaceGeometry = SurfaceGeometry(
            sizePx = window.surface.sizePx,
            sizeLogical = window.surface.sizeLogical,
            scale = window.surface.scale,
        )
    }
}

private class ExclusiveScenarioApplication(
    private val log: ExclusiveScenarioLog,
) : Application {
    private var phase: ExclusivePhase = ExclusivePhase.DONE
    private var phaseDeadlineNanos: Long = Long.MAX_VALUE
    private var overallDeadlineNanos: Long = Long.MAX_VALUE
    private var cleanupDeadlineNanos: Long = Long.MAX_VALUE
    private var frames: Int = 0

    private var displayId: Int? = null
    private var initialMode: CopiedDisplayMode? = null
    private var alternate: AlternateMode? = null
    private var request: FullscreenMode.Exclusive? = null

    private var firstWindow: Window? = null
    private var firstNative: NSWindow? = null
    private var firstLayerAddress: Long? = null
    private var firstSnapshot: NativeWindowSnapshot? = null
    private var entryGeometry: SurfaceGeometry? = null
    private var activeGeometry: SurfaceGeometry? = null
    private var initialCreatedReceived: Boolean = false
    private var initialCreatedLayerAddress: Long? = null
    private val transitionEvents = mutableListOf<WindowEvent>()

    private var secondWindow: Window? = null
    private var secondNative: NSWindow? = null
    private var lastCloseRestorationDetail: String = "no readback attempted"
    private val ownedWindows = mutableListOf<Window>()

    override fun onStart(host: ApplicationHost) {
        overallDeadlineNanos = System.nanoTime() +
            APPKIT_EXCLUSIVE_RUN_DEADLINE_SECONDS * NANOS_PER_SECOND
        pace(host)
        try {
            setUpFirstWindow(host)
        } catch (error: Throwable) {
            log.verify("scenario setup completes", false, error.toString())
            finishWithFailure(host)
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (window != firstWindow?.id) return
        val surfaceEvent = (event as? WindowEvent.Surface)?.event
        if (phase == ExclusivePhase.WAIT_INITIAL && surfaceEvent is SurfaceEvent.Created) {
            initialCreatedReceived = true
            initialCreatedLayerAddress = (surfaceEvent.surface as? NativeSurface.MetalLayer)?.layer?.raw
        }
        if (phase == ExclusivePhase.FIRST_ACTIVE || phase == ExclusivePhase.FIRST_EXIT) {
            transitionEvents += event
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        pace(host)
        if (phase == ExclusivePhase.DONE) return
        if (phase != ExclusivePhase.CLEANING_UP && System.nanoTime() >= phaseDeadlineNanos) {
            onPhaseDeadline(host)
            return
        }
        try {
            when (phase) {
                ExclusivePhase.WAIT_INITIAL -> enterFirstWindow(host)
                ExclusivePhase.FIRST_ACTIVE -> settleFirstEntry(host)
                ExclusivePhase.FIRST_EXIT -> settleFirstExit(host)
                ExclusivePhase.CREATE_SECOND -> createSecondWindow(host)
                ExclusivePhase.SECOND_ACTIVE -> settleSecondEntry(host)
                ExclusivePhase.SECOND_CLOSED -> awaitSecondClose(host)
                ExclusivePhase.CLEANING_UP -> awaitCleanup(host)
                ExclusivePhase.DONE -> Unit
            }
        } catch (error: Throwable) {
            log.verify("scenario callback completes without throwing", false, error.toString())
            finishWithFailure(host)
        }
    }

    /** Runs after the event loop's own final cleanup, still on AppKit's process first thread. */
    fun finishCleanup() {
        val cleanupDeadline = if (cleanupDeadlineNanos == Long.MAX_VALUE) {
            System.nanoTime() + APPKIT_EXCLUSIVE_CLEANUP_DEADLINE_SECONDS * NANOS_PER_SECOND
        } else {
            cleanupDeadlineNanos
        }
        try {
            closeOwnedWindows()
        } catch (error: Throwable) {
            log.verify("final window cleanup completes", false, error.toString())
        }
        try {
            verifyFinalRestoration(cleanupDeadline)
        } catch (error: Throwable) {
            log.verify("final initial mode identity and CFEqual restoration", false, error.toString())
        }
        releaseInitialMode()
    }

    private fun setUpFirstWindow(host: ApplicationHost) {
        val primary = host.displays()?.primary ?: error("AppKit reported no primary monitor")
        val id = readPrimaryDisplayId()
        check((primary as? AppKitMonitor)?.displayId == id) {
            "the host primary monitor and independent primary display ID disagree"
        }
        displayId = id

        val initial = copyDisplayMode(id)
        initialMode = initial
        log.verify(
            "initial primary mode retained",
            true,
            "display=$id identity=${initial.identity} mode=${initial.videoMode}",
        )

        val selected = selectAlternateMode(id, initial)
        if (selected == null) {
            log.verify(
                "alternate native mode required",
                false,
                "no unambiguous different native identity satisfies CGDisplayModeIsUsableForDesktopGUI",
            )
            finishWithFailure(host)
            return
        }
        alternate = selected
        request = FullscreenMode.Exclusive(primary, selected.publicMode)
        log.verify(
            "alternate native mode required",
            true,
            "identity=${selected.identity} mode=${selected.publicMode} " +
                "CGDisplayModeIsUsableForDesktopGUI=${selected.usableForDesktopGui}",
        )

        val existingWindows = nativeWindowNumbers()
        val created = host.createWindow(scenarioAttributes("kadre exclusive setter", null))
        val window = created.getOrNull()
        if (window == null) {
            log.verify("visible fixed-size window created", false, created.toString())
            finishWithFailure(host)
            return
        }
        ownedWindows += window
        firstWindow = window
        firstNative = findNewNativeWindow(existingWindows)
        firstLayerAddress = layerAddress(window)
        beginPhase(ExclusivePhase.WAIT_INITIAL)
    }

    private fun enterFirstWindow(host: ApplicationHost) {
        if (!initialCreatedReceived) return
        val window = requireNotNull(firstWindow)
        val native = requireNotNull(firstNative)
        val layer = requireNotNull(firstLayerAddress)
        val visibleFixed = native.isVisible() &&
            !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable) &&
            window.chrome?.resizable == false
        val initialLayerMatches = initialCreatedLayerAddress == layer
        log.verify(
            "visible fixed-size window created",
            visibleFixed && initialLayerMatches,
            "visible=${native.isVisible()} fixed=${window.chrome?.resizable == false} " +
                "initialLayer=$initialCreatedLayerAddress currentLayer=$layer",
        )
        if (!visibleFixed || !initialLayerMatches) {
            finishWithFailure(host)
            return
        }

        firstSnapshot = NativeWindowSnapshot.capture(native)
        entryGeometry = SurfaceGeometry.capture(window)
        transitionEvents.clear()
        val result = requireNotNull(window.chrome).setFullscreen(requireNotNull(request))
        if (result !is RequestResult.Success) {
            log.verify("certified exclusive entry", false, result.toString())
            finishWithFailure(host)
            return
        }
        val mode = currentModeCheck(requireNotNull(alternate).identity, expectedCFEqualInitial = false)
        log.verify("certified exclusive entry", mode.ok, "result=$result ${mode.detail}")
        if (!mode.ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.FIRST_ACTIVE)
    }

    private fun settleFirstEntry(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(firstWindow)
        val currentLayer = layerAddress(window)
        val layer = currentLayer == firstLayerAddress
        log.verify(
            "layer address unchanged during exclusive entry",
            layer,
            "expected=${firstLayerAddress} actual=$currentLayer",
        )
        val geometry = geometryEventsCheck(window, requireNotNull(entryGeometry), transitionEvents)
        log.verify("geometry events match exclusive entry readback", geometry.ok, geometry.detail)
        val mode = currentModeCheck(requireNotNull(alternate).identity, expectedCFEqualInitial = false)
        log.verify("exclusive entry remains certified", mode.ok, mode.detail)
        if (!layer || !geometry.ok || !mode.ok) {
            finishWithFailure(host)
            return
        }

        activeGeometry = SurfaceGeometry.capture(window)
        transitionEvents.clear()
        val result = requireNotNull(window.chrome).setFullscreen(null)
        if (result !is RequestResult.Success) {
            log.verify("setFullscreen(null) restoration", false, result.toString())
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.FIRST_EXIT)
    }

    private fun settleFirstExit(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(firstWindow)
        val initial = requireNotNull(initialMode)
        val mode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
        log.verify("setFullscreen(null) restores display mode", mode.ok, mode.detail)

        val snapshot = NativeWindowSnapshot.capture(requireNotNull(firstNative))
        val windowRestoration = requireNotNull(firstSnapshot).restorationCheck(snapshot)
        log.verify(
            "setFullscreen(null) restores style frame and level",
            windowRestoration.ok,
            windowRestoration.detail,
        )
        val currentLayer = layerAddress(window)
        val layer = currentLayer == firstLayerAddress
        log.verify(
            "layer address unchanged after restoration",
            layer,
            "expected=${firstLayerAddress} actual=$currentLayer",
        )
        val geometry = geometryEventsCheck(window, requireNotNull(activeGeometry), transitionEvents)
        log.verify("geometry events match restoration readback", geometry.ok, geometry.detail)

        window.close()
        ownedWindows.remove(window)
        if (!mode.ok || !windowRestoration.ok || !layer || !geometry.ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.CREATE_SECOND)
    }

    private fun createSecondWindow(host: ApplicationHost) {
        val existingWindows = nativeWindowNumbers()
        val currentPrimary = host.displays()?.primary ?: error("AppKit reported no primary monitor")
        val expectedDisplayId = requireNotNull(displayId)
        check((currentPrimary as? AppKitMonitor)?.displayId == expectedDisplayId) {
            "refreshed primary monitor does not match display $expectedDisplayId"
        }
        val freshRequest = FullscreenMode.Exclusive(
            monitor = currentPrimary,
            mode = requireNotNull(alternate).publicMode,
        )
        request = freshRequest
        val created = host.createWindow(
            scenarioAttributes("kadre exclusive creation", freshRequest),
        )
        val window = created.getOrNull()
        if (window == null) {
            log.verify("creation-time exclusive entry certified", false, created.toString())
            finishWithFailure(host)
            return
        }
        ownedWindows += window
        secondWindow = window
        val native = findNewNativeWindow(existingWindows)
        secondNative = native
        val visibleFixed = native.isVisible() &&
            !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable)
        val mode = currentModeCheck(requireNotNull(alternate).identity, expectedCFEqualInitial = false)
        val ok = created is RequestResult.Success && visibleFixed && mode.ok
        log.verify(
            "creation-time exclusive entry certified",
            ok,
            "result=$created visibleFixed=$visibleFixed ${mode.detail}",
        )
        if (!ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.SECOND_ACTIVE)
    }

    private fun settleSecondEntry(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val mode = currentModeCheck(requireNotNull(alternate).identity, expectedCFEqualInitial = false)
        val visible = requireNotNull(secondNative).isVisible()
        log.verify(
            "creation-time exclusive presentation remains certified",
            visible && mode.ok,
            "visible=$visible ${mode.detail}",
        )
        if (!visible || !mode.ok) {
            finishWithFailure(host)
            return
        }
        val window = requireNotNull(secondWindow)
        window.close()
        ownedWindows.remove(window)
        beginPhase(ExclusivePhase.SECOND_CLOSED)
    }

    private fun awaitSecondClose(host: ApplicationHost) {
        val initial = requireNotNull(initialMode)
        val mode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
        lastCloseRestorationDetail = mode.detail
        if (!mode.ok) return
        log.verify("close-driven display restoration", true, mode.detail)
        phase = ExclusivePhase.DONE
        log.verify("scenario completes within internal run deadline", true)
        host.exit()
    }

    private fun awaitCleanup(host: ApplicationHost) {
        val initial = initialMode
        if (initial == null) {
            phase = ExclusivePhase.DONE
            host.exit()
            return
        }
        val mode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
        if (mode.ok) {
            log.verify("internal cleanup restores initial display mode", true, mode.detail)
            phase = ExclusivePhase.DONE
            host.exit()
            return
        }
        if (System.nanoTime() >= cleanupDeadlineNanos) {
            log.verify("internal cleanup deadline", false, mode.detail)
            phase = ExclusivePhase.DONE
            host.exit()
        }
    }

    private fun onPhaseDeadline(host: ApplicationHost) {
        if (phase == ExclusivePhase.SECOND_CLOSED) {
            log.verify("close-driven display restoration", false, lastCloseRestorationDetail)
        } else {
            log.verify("internal scenario deadline", false, "phase=$phase")
        }
        finishWithFailure(host)
    }

    private fun finishWithFailure(host: ApplicationHost) {
        if (phase == ExclusivePhase.CLEANING_UP) return
        if (initialMode == null) {
            phase = ExclusivePhase.DONE
            host.exit()
            return
        }
        phase = ExclusivePhase.CLEANING_UP
        frames = 0
        cleanupDeadlineNanos = System.nanoTime() +
            APPKIT_EXCLUSIVE_CLEANUP_DEADLINE_SECONDS * NANOS_PER_SECOND
        closeOwnedWindows(report = false)
    }

    private fun beginPhase(next: ExclusivePhase) {
        phase = next
        frames = 0
        phaseDeadlineNanos = minOf(
            System.nanoTime() + PHASE_DEADLINE_NANOS,
            overallDeadlineNanos,
        )
    }

    private fun pace(host: ApplicationHost) {
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
    }

    private fun currentModeCheck(
        expectedIdentity: Long,
        expectedCFEqualInitial: Boolean,
    ): CheckResult {
        val id = displayId ?: return CheckResult(false, "no primary display ID was captured")
        val initial = initialMode ?: return CheckResult(false, "no initial mode was retained")
        return try {
            copyDisplayMode(id).use { current ->
                val equalInitial = CFEqual(current.handle, initial.handle).toInt() != 0
                val ok = current.identity == expectedIdentity && equalInitial == expectedCFEqualInitial
                CheckResult(
                    ok,
                    "expectedIdentity=$expectedIdentity actualIdentity=${current.identity} " +
                        "expectedCFEqualInitial=$expectedCFEqualInitial actualCFEqualInitial=$equalInitial",
                )
            }
        } catch (error: Throwable) {
            CheckResult(false, error.toString())
        }
    }

    private fun geometryEventsCheck(
        window: Window,
        before: SurfaceGeometry,
        events: List<WindowEvent>,
    ): CheckResult {
        val after = SurfaceGeometry.capture(window)
        val scaleEvents = events.filterIsInstance<WindowEvent.ScaleFactorChanged>()
        val logicalEvents = events.filterIsInstance<WindowEvent.Resized>()
        val surfaceEvents = events.mapNotNull { (it as? WindowEvent.Surface)?.event }
        val surfaceResizes = surfaceEvents.filterIsInstance<SurfaceEvent.Resized>()
        val lifecycleOk = surfaceEvents.none {
            it is SurfaceEvent.Created || it == SurfaceEvent.Lost
        }
        val expectedOk =
            (before.scale == after.scale || scaleEvents.isNotEmpty()) &&
                (before.sizeLogical == after.sizeLogical || logicalEvents.isNotEmpty()) &&
                (before.sizePx == after.sizePx || surfaceResizes.isNotEmpty())
        val scalePayloadOk = scaleEvents.lastOrNull()?.let {
            it.scale == after.scale && it.sizePx == after.sizePx
        } ?: true
        val logicalPayloadOk = logicalEvents.lastOrNull()?.let {
            it.sizeLogical == after.sizeLogical && it.scale == after.scale
        } ?: true
        val surfacePayloadOk = surfaceResizes.lastOrNull()?.let {
            it.sizePx == after.sizePx && it.scale == after.scale
        } ?: true
        val payloadsOk = scalePayloadOk && logicalPayloadOk && surfacePayloadOk
        return CheckResult(
            lifecycleOk && expectedOk && payloadsOk,
            "lifecycleOk=$lifecycleOk expectedOk=$expectedOk payloadsOk=$payloadsOk " +
                "before=$before after=$after events=$events",
        )
    }

    private fun closeOwnedWindows(report: Boolean = true) {
        var failures = 0
        for (window in ownedWindows) {
            try {
                window.close()
            } catch (error: Throwable) {
                failures++
                log.verify("owned window closes during final cleanup", false, error.toString())
            }
        }
        ownedWindows.clear()
        if (report) {
            log.verify("finally closes owned windows", failures == 0, "failures=$failures")
        }
    }

    private fun verifyFinalRestoration(cleanupDeadlineNanos: Long) {
        val initial = initialMode
        if (initial == null) {
            log.verify(
                "final initial mode identity and CFEqual restoration",
                false,
                "no initial mode was copied",
            )
            return
        }
        while (true) {
            val mode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
            if (mode.ok) {
                log.verify("final initial mode identity and CFEqual restoration", true, mode.detail)
                return
            }
            if (System.nanoTime() >= cleanupDeadlineNanos) {
                log.verify("final initial mode identity and CFEqual restoration", false, mode.detail)
                return
            }
            AppKitRuntime.turnRunLoop()
            Thread.sleep(FRAME_SLEEP_MILLIS)
        }
    }

    private fun releaseInitialMode() {
        val initial = initialMode ?: return
        try {
            initial.close()
            initialMode = null
            log.verify("all copied display-mode references released", true)
        } catch (error: Throwable) {
            log.verify("all copied display-mode references released", false, error.toString())
        }
    }
}

private fun scenarioAttributes(
    title: String,
    fullscreen: FullscreenMode?,
): WindowAttributes = WindowAttributes(
    title = title,
    size = LogicalSize(640.0, 480.0),
    visible = true,
    resizable = false,
    decorations = true,
    level = WindowLevel.ALWAYS_ON_TOP,
    fullscreen = fullscreen,
)

private fun selectAlternateMode(
    displayId: Int,
    initial: CopiedDisplayMode,
): AlternateMode? {
    val usableIdentities = usableDisplayModeIdentities(displayId)
    return AppKitDisplayServices.allModes(displayId)
        .groupBy { it.toAppKitDisplayMode().toVideoMode() }
        .mapNotNull { (publicMode, nativeModes) ->
            // Count every identity before usability filtering so ambiguous public modes stay rejected.
            val identities = nativeModes.map { it.modeIdentity }.distinct()
            if (publicMode == initial.videoMode || identities.size != 1) {
                null
            } else {
                val identity = identities.single()
                AlternateMode(
                    publicMode = publicMode,
                    identity = identity,
                    usableForDesktopGui = identity in usableIdentities,
                ).takeIf { identity != initial.identity }
            }
        }
        .firstOrNull { it.usableForDesktopGui }
}

private fun usableDisplayModeIdentities(displayId: Int): Set<Long> {
    val modes = CGDisplayCopyAllDisplayModes(displayId, MemorySegment.NULL)
    check(modes.address() != 0L) { "CGDisplayCopyAllDisplayModes returned null for display ${displayId}" }
    try {
        val count = CFArrayGetCount(modes)
        check(count >= 0L && count <= Int.MAX_VALUE.toLong()) {
            "CGDisplayCopyAllDisplayModes returned invalid count ${count} for display ${displayId}"
        }
        val identities = mutableSetOf<Long>()
        for (index in 0L until count) {
            val mode = CFArrayGetValueAtIndex(modes, index)
            check(mode.address() != 0L) {
                "CGDisplayCopyAllDisplayModes returned null mode ${index} for display ${displayId}"
            }
            if (CGDisplayModeIsUsableForDesktopGUI(mode)) {
                identities += CGDisplayModeGetIODisplayModeID(mode).toLong() and UINT32_MASK
            }
        }
        return identities
    } finally {
        // Elements are borrowed from the array; the copied array is the only reference owned here.
        CFRelease(modes)
    }
}

private fun copyDisplayMode(displayId: Int): CopiedDisplayMode {
    val handle = CGDisplayCopyDisplayMode(displayId)
    check(handle.address() != 0L) { "CGDisplayCopyDisplayMode returned null for display $displayId" }
    try {
        val identity = CGDisplayModeGetIODisplayModeID(handle).toLong() and UINT32_MASK
        val refreshRate = CGDisplayModeGetRefreshRate(handle)
        val mode = appKitDisplayMode(
            identity = identity,
            pixelWidth = CGDisplayModeGetPixelWidth(handle),
            pixelHeight = CGDisplayModeGetPixelHeight(handle),
            refreshRateHz = refreshRate.takeIf { it.isFinite() && it > 0.0 },
            ioFlags = CGDisplayModeGetIOFlags(handle).toLong() and UINT32_MASK,
        )
        return CopiedDisplayMode(handle, identity, mode.toVideoMode())
    } catch (error: Throwable) {
        try {
            CGDisplayModeRelease(handle)
        } catch (cleanup: Throwable) {
            error.addSuppressed(cleanup)
        }
        throw error
    }
}

private fun readPrimaryDisplayId(): Int = autoreleasePool {
    val screens = NSArray(NSScreen.screens())
    check(screens.count() > 0L) { "AppKit reported no primary screen" }
    NSScreen(screens.objectAtIndex(0L)).CGDirectDisplayID()
}

private fun nativeWindowNumbers(): Set<Long> = nativeWindows().mapTo(mutableSetOf<Long>()) {
    it.windowNumber()
}

private fun findNewNativeWindow(existing: Set<Long>): NSWindow {
    val additions = nativeWindows().filter { it.windowNumber() !in existing }
    check(additions.size == 1) { "expected one new NSWindow, found ${additions.size}" }
    return additions.single()
}

private fun nativeWindows(): List<NSWindow> = autoreleasePool {
    val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
    (0L until windows.count()).map { index ->
        // The application and AppKitWindow retain the native windows after this pool drains.
        NSWindow(windows.objectAtIndex(index))
    }
}

private fun layerAddress(window: Window): Long {
    val layer = (window.surface.current as? NativeSurface.MetalLayer)?.layer?.raw
    check(layer != null && layer != 0L) { "the scenario window has no live CAMetalLayer" }
    return layer
}

private const val NANOS_PER_SECOND: Long = 1_000_000_000L
