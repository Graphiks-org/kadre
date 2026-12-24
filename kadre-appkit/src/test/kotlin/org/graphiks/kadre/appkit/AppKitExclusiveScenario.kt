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
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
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
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowDidEnterFullScreenNotification
import org.graphiks.kffi.objc.NSWindowDidExitFullScreenNotification
import org.graphiks.kffi.objc.NSWindowDidResizeNotification
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.kCGFloatingWindowLevel
import org.graphiks.kffi.objc.kCGNormalWindowLevel
import org.graphiks.kffi.objc.appkit.AppKitDisplayServices
import org.graphiks.kffi.objc.managed.observe

internal const val APPKIT_EXCLUSIVE_RUN_DEADLINE_SECONDS: Long = 60L
internal const val APPKIT_EXCLUSIVE_CLEANUP_DEADLINE_SECONDS: Long = 10L

private const val PHASE_DEADLINE_NANOS: Long = 15_000_000_000L
private const val REENTRY_NOTIFICATION_BOUND: Int = 32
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
    CREATE_CHROME,
    ENTER_CHROME_ACTIVE,
    CHROME_ACTIVE,
    CHROME_ACTIVE_EXIT,
    BORDERLESS_ACTIVE,
    BORDERLESS_EXIT,
    CHROME_RECOVERY_ENTRY,
    CHROME_RECOVERY_REENTRY,
    CHROME_RECOVERY,
    CHROME_RECOVERY_EXIT,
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

private data class ScenarioSize(
    val width: Double,
    val height: Double,
) {
    fun isCloseTo(other: ScenarioSize): Boolean =
        abs(width - other.width) <= FRAME_TOLERANCE &&
            abs(height - other.height) <= FRAME_TOLERANCE


    companion object {
        fun capture(size: NSSize): ScenarioSize = ScenarioSize(size.width, size.height)
    }
}

private data class ChromeNativeSnapshot(
    val styleMask: Long,
    val collectionBehavior: Long,
    val frame: ScenarioFrame,
    val level: Long,
    val visible: Boolean,
    val minSize: ScenarioSize,
    val maxSize: ScenarioSize,
) {
    fun mutationCheck(actual: ChromeNativeSnapshot): CheckResult {
        val ok = styleMask == actual.styleMask &&
            collectionBehavior == actual.collectionBehavior &&
            frame.isCloseTo(actual.frame) &&
            level == actual.level &&
            visible == actual.visible &&
            minSize.isCloseTo(actual.minSize) &&
            maxSize.isCloseTo(actual.maxSize)
        return CheckResult(ok, "expected=$this actual=$actual")
    }

    companion object {
        fun capture(window: NSWindow): ChromeNativeSnapshot {
            val nativeFrame = window.frame()
            val origin = nativeFrame.origin
            val size = nativeFrame.size
            return ChromeNativeSnapshot(
                styleMask = window.styleMask().rawValue,
                collectionBehavior = window.collectionBehavior().rawValue,
                frame = ScenarioFrame(origin.x, origin.y, size.width, size.height),
                level = window.level(),
                visible = window.isVisible(),
                minSize = ScenarioSize.capture(window.contentMinSize()),
                maxSize = ScenarioSize.capture(window.contentMaxSize()),
            )
        }
    }
}

private data class ChromeIntent(
    val resizable: Boolean,
    val decorations: Boolean,
    val level: WindowLevel,
    val visible: Boolean,
)

private val ACTIVE_CHROME_INTENT = ChromeIntent(
    resizable = true,
    decorations = false,
    level = WindowLevel.ALWAYS_ON_BOTTOM,
    visible = true,
)

private val BORDERLESS_CHROME_INTENT = ChromeIntent(
    resizable = true,
    decorations = true,
    level = WindowLevel.NORMAL,
    visible = true,
)

private val RECOVERY_CHROME_INTENT = ChromeIntent(
    resizable = false,
    decorations = true,
    level = WindowLevel.ALWAYS_ON_TOP,
    visible = false,
)

/** Native state captured from one accepted DidResize during the Recovery reentry presentation. */
private data class ReentryPresentationCapture(
    val identity: Long,
    val styleMask: Long,
    val collectionBehavior: Long,
    val level: Long,
    val visible: Boolean,
    val frame: ScenarioFrame,
)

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
    private val borderlessObservations = mutableListOf<AutoCloseable>()
    private var borderlessEnterNotifications: Int = 0
    private var borderlessExitNotifications: Int = 0

    private var secondWindow: Window? = null
    private var secondNative: NSWindow? = null
    private var chromeWindow: Window? = null
    private var chromeNative: NSWindow? = null
    private var chromeLayerAddress: Long? = null
    private var chromeOpeningSnapshot: NativeWindowSnapshot? = null
    private var chromeOpeningMinSize: ScenarioSize? = null
    private var chromeOpeningMaxSize: ScenarioSize? = null
    private var recoveryResizeObservation: AutoCloseable? = null
    private var recoveryMutationPending: Boolean = false
    private var recoveryStyleMutationObserved: Boolean = false
    private var recoveryInjectionFailure: String? = null
    private var recoveryReentryDone: Boolean = false
    private var reentryCapture: ReentryPresentationCapture? = null
    private var reentryNotificationCount: Int = 0
    private var reentryObservationFailure: String? = null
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

    override fun onExit(host: ApplicationHost) {
        closeBorderlessObservations()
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
                ExclusivePhase.CREATE_CHROME -> createChromeWindow(host)
                ExclusivePhase.ENTER_CHROME_ACTIVE -> enterChromeActive(host)
                ExclusivePhase.CHROME_ACTIVE -> settleChromeActive(host)
                ExclusivePhase.CHROME_ACTIVE_EXIT -> settleChromeActiveExit(host)
                ExclusivePhase.BORDERLESS_ACTIVE -> settleBorderlessActive(host)
                ExclusivePhase.BORDERLESS_EXIT -> settleBorderlessExit(host)
                ExclusivePhase.CHROME_RECOVERY_ENTRY -> settleChromeRecoveryEntry(host)
                ExclusivePhase.CHROME_RECOVERY_REENTRY -> settleChromeRecoveryReentry(host)
                ExclusivePhase.CHROME_RECOVERY -> settleChromeRecovery(host)
                ExclusivePhase.CHROME_RECOVERY_EXIT -> settleChromeRecoveryExit(host)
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
            closeBorderlessObservations()
        } catch (error: Throwable) {
            log.verify("borderless notification observers close", false, error.toString())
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
        beginPhase(ExclusivePhase.CREATE_CHROME)
    }

    private fun closeBorderlessObservations() {
        borderlessObservations.forEach { observation -> observation.close() }
        borderlessObservations.clear()
    }

    private fun createChromeWindow(host: ApplicationHost) {
        val existingWindows = nativeWindowNumbers()
        val created = host.createWindow(scenarioAttributes("kadre exclusive chrome", null))
        val window = created.getOrNull()
        if (window == null) {
            log.verify("chrome window created", false, created.toString())
            finishWithFailure(host)
            return
        }
        ownedWindows += window
        chromeWindow = window
        val native = findNewNativeWindow(existingWindows)
        chromeNative = native
        chromeLayerAddress = layerAddress(window)
        val visibleFixed = native.isVisible() &&
            !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable)
        val ok = created is RequestResult.Success && visibleFixed
        log.verify("chrome window created", ok, "result=$created visibleFixed=$visibleFixed")
        if (!ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.ENTER_CHROME_ACTIVE)
    }

    private fun enterChromeActive(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val native = requireNotNull(chromeNative)
        chromeOpeningSnapshot = NativeWindowSnapshot.capture(native)
        chromeOpeningMinSize = ScenarioSize.capture(native.contentMinSize())
        chromeOpeningMaxSize = ScenarioSize.capture(native.contentMaxSize())
        val freshRequest = freshExclusiveRequest(host)
        request = freshRequest
        val result = requireNotNull(window.chrome).setFullscreen(freshRequest)
        val mode = currentModeCheck(requireNotNull(alternate).identity, expectedCFEqualInitial = false)
        val currentLayer = layerAddress(window)
        val layer = currentLayer == chromeLayerAddress
        val ok = result is RequestResult.Success && mode.ok && layer
        log.verify(
            "chrome active exclusive entry certified",
            ok,
            "result=$result layer=${layer} ${mode.detail}",
        )
        if (!ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.CHROME_ACTIVE)
    }

    private fun settleChromeActive(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)

        val beforeDirect = ChromeNativeSnapshot.capture(native)
        val directResult = chrome.setFullscreen(FullscreenMode.Borderless)
        val directReadback = beforeDirect.mutationCheck(ChromeNativeSnapshot.capture(native))
        val directMode = currentModeCheck(
            requireNotNull(alternate).identity,
            expectedCFEqualInitial = false,
        )
        val directInvalid = directResult is RequestResult.Failure &&
            directResult.error is RequestError.Invalid
        val directLayer = layerAddress(window) == chromeLayerAddress
        val directOk = directInvalid && directReadback.ok && directMode.ok && directLayer
        log.verify(
            "direct Exclusive to Borderless returns Invalid and preserves exclusive mode",
            directOk,
            "result=$directResult layer=$directLayer ${directReadback.detail} ${directMode.detail}",
        )
        if (!directOk) {
            chrome.setFullscreen(null)
            finishWithFailure(host)
            return
        }

        verifyImmediateTitle("Active title changes immediately", "kadre exclusive chrome active")
        verifyDeferredChromeMutation("Active resizable records intent without native mutation") {
            chrome.resizable = true
            chrome.resizable
        }
        verifyDeferredChromeMutation("Active decorations records intent without native mutation") {
            chrome.decorations = false
            !chrome.decorations
        }
        verifyDeferredChromeMutation("Active level records intent without native mutation") {
            chrome.level = WindowLevel.ALWAYS_ON_BOTTOM
            chrome.level == WindowLevel.ALWAYS_ON_BOTTOM
        }
        verifyDeferredChromeMutation("Active visible records intent without native mutation") {
            chrome.visible = false
            !chrome.visible
        }
        verifyDeferredChromeMutation("Active visible latest intent records without native mutation") {
            chrome.visible = true
            chrome.visible
        }
        verifyInvalidChromeRequest("Active setPosition returns Invalid without native mutation") {
            chrome.setPosition(LogicalPosition(17.0, 19.0))
        }
        verifyInvalidChromeRequest("Active setMinSize returns Invalid without native mutation") {
            chrome.setMinSize(LogicalSize(11.0, 13.0))
        }
        verifyInvalidChromeRequest("Active setMaxSize returns Invalid without native mutation") {
            chrome.setMaxSize(LogicalSize(37_000.0, 39_000.0))
        }
        val activeMode = currentModeCheck(
            requireNotNull(alternate).identity,
            expectedCFEqualInitial = false,
        )
        log.verify("exclusive mode remains certified after Active chrome requests", activeMode.ok, activeMode.detail)

        val result = chrome.setFullscreen(null)
        val accepted = result is RequestResult.Success
        log.verify("Active setFullscreen(null) succeeds after chrome intent", accepted, result.toString())
        if (!accepted) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.CHROME_ACTIVE_EXIT)
    }

    private fun settleChromeActiveExit(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)
        val initial = requireNotNull(initialMode)
        val mode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
        log.verify("Active chrome exit restores initial display mode", mode.ok, mode.detail)

        val snapshot = ChromeNativeSnapshot.capture(native)
        val opening = requireNotNull(chromeOpeningSnapshot)
        val frameRestored = opening.frame.isCloseTo(snapshot.frame)
        log.verify(
            "Active chrome exit restores opening frame",
            frameRestored,
            "expected=${opening.frame} actual=${snapshot.frame}",
        )
        val intent = chromeIntentCheck(native, ACTIVE_CHROME_INTENT)
        log.verify(
            "Active chrome exit flushes latest style collection level and visibility",
            intent.ok,
            intent.detail,
        )
        val currentLayer = layerAddress(window)
        val layer = currentLayer == chromeLayerAddress
        log.verify(
            "layer address unchanged during Active chrome exit",
            layer,
            "expected=${chromeLayerAddress} actual=$currentLayer",
        )
        if (!mode.ok || !frameRestored || !layer) {
            finishWithFailure(host)
            return
        }

        // Match the working borderless fixture: decorated entry with the opening size limits.
        val openingMinSize = requireNotNull(chromeOpeningMinSize)
        val openingMaxSize = requireNotNull(chromeOpeningMaxSize)
        val minSizeResult = chrome.setMinSize(
            LogicalSize(openingMinSize.width, openingMinSize.height),
        )
        val maxSizeResult = chrome.setMaxSize(
            LogicalSize(openingMaxSize.width, openingMaxSize.height),
        )
        val actualMinSize = ScenarioSize.capture(native.contentMinSize())
        val actualMaxSize = ScenarioSize.capture(native.contentMaxSize())
        val sizesRestored = minSizeResult is RequestResult.Success &&
            maxSizeResult is RequestResult.Success &&
            openingMinSize.isCloseTo(actualMinSize) && openingMaxSize.isCloseTo(actualMaxSize)
        log.verify(
            "valid main-thread size writes restore opening limits after exclusive exit",
            sizesRestored,
            "minResult=$minSizeResult maxResult=$maxSizeResult " +
                "expectedMin=$openingMinSize actualMin=$actualMinSize " +
                "expectedMax=$openingMaxSize actualMax=$actualMaxSize",
        )
        if (!sizesRestored) {
            finishWithFailure(host)
            return
        }
        chrome.visible = true
        chrome.resizable = false
        chrome.resizable = true
        chrome.decorations = true
        chrome.level = WindowLevel.NORMAL
        val normalized = chromeIntentCheck(native, BORDERLESS_CHROME_INTENT)
        log.verify(
            "valid main-thread chrome writes remain immediate after exclusive exit",
            normalized.ok,
            normalized.detail,
        )
        if (!normalized.ok) {
            finishWithFailure(host)
            return
        }
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        borderlessObservations += center.observe(name = NSWindowDidEnterFullScreenNotification) {
            borderlessEnterNotifications++
        }
        borderlessObservations += center.observe(name = NSWindowDidExitFullScreenNotification) {
            borderlessExitNotifications++
        }
        val borderlessResult = chrome.setFullscreen(FullscreenMode.Borderless)
        val borderlessAccepted = borderlessResult is RequestResult.Success
        log.verify(
            "valid borderless entry after exclusive succeeds",
            borderlessAccepted,
            borderlessResult.toString(),
        )
        if (!borderlessAccepted) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.BORDERLESS_ACTIVE)
    }

    private fun settleBorderlessActive(host: ApplicationHost) {
        frames++
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)
        val maskEntered = native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val enterNotified = borderlessEnterNotifications > 0
        if (!maskEntered || !enterNotified || frames < SETTLE_FRAMES) return

        val freshRequest = freshExclusiveRequest(host)
        request = freshRequest
        val beforeDirect = ChromeNativeSnapshot.capture(native)
        val directResult = chrome.setFullscreen(freshRequest)
        val directReadback = beforeDirect.mutationCheck(ChromeNativeSnapshot.capture(native))
        val directMode = currentModeCheck(
            requireNotNull(initialMode).identity,
            expectedCFEqualInitial = true,
        )
        val directInvalid = directResult is RequestResult.Failure &&
            directResult.error is RequestError.Invalid
        val stillBorderless = native.styleMask().contains(
            NSWindowStyleMask.NSWindowStyleMaskFullScreen,
        )
        val directOk = directInvalid && directReadback.ok && directMode.ok && stillBorderless
        log.verify(
            "direct Borderless to Exclusive returns Invalid and preserves borderless mode",
            directOk,
            "result=$directResult stillBorderless=$stillBorderless " +
                "${directReadback.detail} ${directMode.detail}",
        )
        val exitResult = chrome.setFullscreen(null)
        val exitAccepted = exitResult is RequestResult.Success
        log.verify(
            "borderless setFullscreen(null) after refused exclusive succeeds",
            exitAccepted,
            exitResult.toString(),
        )
        if (!directOk || !exitAccepted) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.BORDERLESS_EXIT)
    }

    private fun settleBorderlessExit(host: ApplicationHost) {
        frames++
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)
        val maskCleared = !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        val exitNotified = borderlessExitNotifications > 0
        if (!maskCleared || !exitNotified || frames < SETTLE_FRAMES) return
        val mode = currentModeCheck(
            requireNotNull(initialMode).identity,
            expectedCFEqualInitial = true,
        )
        log.verify("borderless exit restores initial display mode", mode.ok, mode.detail)
        val intent = chromeIntentCheck(native, BORDERLESS_CHROME_INTENT)
        log.verify("borderless exit preserves valid chrome behavior", intent.ok, intent.detail)
        if (!mode.ok || !intent.ok) {
            finishWithFailure(host)
            return
        }
        chrome.decorations = false
        chrome.level = WindowLevel.ALWAYS_ON_BOTTOM
        val normalized = chromeIntentCheck(native, ACTIVE_CHROME_INTENT)
        log.verify(
            "valid chrome writes after borderless exit remain immediate",
            normalized.ok,
            normalized.detail,
        )
        if (!normalized.ok) {
            finishWithFailure(host)
            return
        }

        chromeOpeningSnapshot = NativeWindowSnapshot.capture(native)
        val freshRequest = freshExclusiveRequest(host)
        request = freshRequest
        val result = requireNotNull(window.chrome).setFullscreen(freshRequest)
        val entryMode = currentModeCheck(
            requireNotNull(alternate).identity,
            expectedCFEqualInitial = false,
        )
        val currentLayer = layerAddress(window)
        val layer = currentLayer == chromeLayerAddress
        val ok = result is RequestResult.Success && entryMode.ok && layer
        log.verify(
            "chrome recovery exclusive entry certified",
            ok,
            "result=$result layer=$layer ${entryMode.detail}",
        )
        if (!ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.CHROME_RECOVERY_ENTRY)
    }

    private fun settleChromeRecoveryEntry(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)
        val mode = currentModeCheck(
            requireNotNull(alternate).identity,
            expectedCFEqualInitial = false,
        )
        val layer = layerAddress(window) == chromeLayerAddress
        log.verify("chrome recovery presentation remains certified", mode.ok && layer, mode.detail)
        if (!mode.ok || !layer) {
            finishWithFailure(host)
            return
        }

        // DidResize follows restoreStyle during restoreFrame. The opening intent is undecorated,
        // so toggling only resizable changes verification style without title-bar geometry.
        val opening = requireNotNull(chromeOpeningSnapshot)
        val temporaryStyleMask = opening.styleMask xor
            NSWindowStyleMask.NSWindowStyleMaskResizable.rawValue
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        recoveryMutationPending = true
        recoveryStyleMutationObserved = false
        recoveryInjectionFailure = null
        recoveryResizeObservation = center.observe(
            name = NSWindowDidResizeNotification,
            objectFilter = native.ptr,
        ) {
            if (recoveryMutationPending) {
                recoveryMutationPending = false
                try {
                    native.setStyleMask(NSWindowStyleMask(temporaryStyleMask))
                    recoveryStyleMutationObserved = true
                } catch (error: Throwable) {
                    recoveryInjectionFailure = error.toString()
                }
            }
        }
        val result = try {
            chrome.setFullscreen(null)
        } finally {
            clearRecoveryResizeInjection()
        }
        val expectedFailure = result is RequestResult.Failure &&
            result.error is RequestError.Platform
        val restoredMode = currentModeCheck(
            requireNotNull(initialMode).identity,
            expectedCFEqualInitial = true,
        )
        val ok = expectedFailure && restoredMode.ok && recoveryStyleMutationObserved &&
            recoveryInjectionFailure == null
        log.verify(
            "partial style restoration enters Recovery with display restored",
            ok,
            "result=$result mutationObserved=$recoveryStyleMutationObserved " +
                "injectionFailure=$recoveryInjectionFailure ${restoredMode.detail}",
        )
        if (!ok) {
            finishWithFailure(host)
            return
        }
        beginPhase(
            if (recoveryReentryDone) ExclusivePhase.CHROME_RECOVERY
            else ExclusivePhase.CHROME_RECOVERY_REENTRY,
        )
    }

    private fun settleChromeRecoveryReentry(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)
        val native = requireNotNull(chromeNative)
        val initial = requireNotNull(initialMode)
        val alternateMode = requireNotNull(alternate)

        val restoredMode = currentModeCheck(initial.identity, expectedCFEqualInitial = true)
        log.verify(
            "Recovery reentry starts with initial display mode restored",
            restoredMode.ok,
            restoredMode.detail,
        )
        if (!restoredMode.ok) {
            finishWithFailure(host)
            return
        }

        verifyDeferredChromeMutation("Recovery reentry resizable records intent without native mutation") {
            chrome.resizable = false
            !chrome.resizable
        }
        verifyDeferredChromeMutation("Recovery reentry decorations records intent without native mutation") {
            chrome.decorations = true
            chrome.decorations
        }
        verifyDeferredChromeMutation("Recovery reentry level records intent without native mutation") {
            chrome.level = WindowLevel.ALWAYS_ON_TOP
            chrome.level == WindowLevel.ALWAYS_ON_TOP
        }
        verifyDeferredChromeMutation("Recovery reentry visible records intent without native mutation") {
            chrome.visible = true
            chrome.visible
        }

        // kffi present() order is presentBorderless, presentFrame, then presentShieldingLevel, and
        // presentFrame posts DidResize synchronously. Neither level nor collection behavior is
        // written before presentShieldingLevel, so a window-filtered DidResize that reads the
        // alternate display identity with the borderless presentation style captures the flushed
        // pre-presentation state. Initial-identity notifications from the restore flush are rejected.
        reentryCapture = null
        reentryNotificationCount = 0
        reentryObservationFailure = null
        recoveryMutationPending = true
        val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
        recoveryResizeObservation = center.observe(
            name = NSWindowDidResizeNotification,
            objectFilter = native.ptr,
        ) {
            if (!recoveryMutationPending) return@observe
            reentryNotificationCount++
            if (reentryNotificationCount > REENTRY_NOTIFICATION_BOUND) {
                recoveryMutationPending = false
                reentryObservationFailure = "notification bound $REENTRY_NOTIFICATION_BOUND exceeded"
                return@observe
            }
            try {
                val identity = copyDisplayMode(requireNotNull(displayId)).use { current ->
                    current.identity
                }
                val style = native.styleMask().rawValue
                if (identity == alternateMode.identity &&
                    style == NSWindowStyleMask.NSWindowStyleMaskBorderless.rawValue
                ) {
                    recoveryMutationPending = false
                    val frame = native.frame()
                    reentryCapture = ReentryPresentationCapture(
                        identity = identity,
                        styleMask = style,
                        collectionBehavior = native.collectionBehavior().rawValue,
                        level = native.level(),
                        visible = native.isVisible(),
                        frame = ScenarioFrame(
                            frame.origin.x,
                            frame.origin.y,
                            frame.size.width,
                            frame.size.height,
                        ),
                    )
                }
            } catch (error: Throwable) {
                recoveryMutationPending = false
                reentryObservationFailure = error.toString()
            }
        }

        val freshRequest = freshExclusiveRequest(host)
        request = freshRequest
        val result = try {
            chrome.setFullscreen(freshRequest)
        } finally {
            clearRecoveryResizeInjection()
        }
        val accepted = result is RequestResult.Success
        log.verify("Recovery reentry exclusive request succeeds", accepted, result.toString())
        if (!accepted) {
            finishWithFailure(host)
            return
        }
        val entryMode = currentModeCheck(alternateMode.identity, expectedCFEqualInitial = false)
        log.verify(
            "Recovery reentry certifies alternate display mode",
            entryMode.ok,
            entryMode.detail,
        )
        val currentLayer = layerAddress(window)
        val layer = currentLayer == chromeLayerAddress
        log.verify(
            "Recovery reentry keeps the CAMetalLayer address",
            layer,
            "expected=$chromeLayerAddress actual=$currentLayer",
        )
        val capture = reentryCapture
        val fullScreenPrimary =
            NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
        val floatingLevel = kCGFloatingWindowLevel().toLong()
        val captureOk = capture != null &&
            reentryObservationFailure == null &&
            capture.identity == alternateMode.identity &&
            capture.styleMask == NSWindowStyleMask.NSWindowStyleMaskBorderless.rawValue &&
            capture.level == floatingLevel &&
            (capture.collectionBehavior and fullScreenPrimary) == 0L &&
            capture.visible
        log.verify(
            "Recovery reentry observes flushed level collection and visibility before shielding level",
            captureOk,
            "capture=$capture observationFailure=$reentryObservationFailure " +
                "notifications=$reentryNotificationCount expectedIdentity=${alternateMode.identity} " +
                "expectedLevel=$floatingLevel ${entryMode.detail}",
        )
        if (!entryMode.ok || !layer || !captureOk) {
            finishWithFailure(host)
            return
        }

        // The reentry consumed the first Recovery. Reuse the Recovery-entry injection on this
        // session's exit: the flushed opening is the decorated/fixed style 7 at the floating level
        // on the unchanged opening frame, so toggling only the resizable bit avoids title-bar frame
        // changes. The existing Recovery retry and exit phases then run unchanged.
        val previousOpening = requireNotNull(chromeOpeningSnapshot)
        chromeOpeningSnapshot = NativeWindowSnapshot(
            styleMask = NSWindowStyleMask.NSWindowStyleMaskTitled.rawValue or
                NSWindowStyleMask.NSWindowStyleMaskClosable.rawValue or
                NSWindowStyleMask.NSWindowStyleMaskMiniaturizable.rawValue,
            frame = previousOpening.frame,
            level = floatingLevel,
        )
        recoveryReentryDone = true
        beginPhase(ExclusivePhase.CHROME_RECOVERY_ENTRY)
    }

    private fun settleChromeRecovery(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val chrome = requireNotNull(window.chrome)

        verifyImmediateTitle("Recovery title changes immediately", "kadre exclusive chrome recovery")
        verifyDeferredChromeMutation("Recovery resizable records intent without native mutation") {
            chrome.resizable = false
            !chrome.resizable
        }
        verifyDeferredChromeMutation("Recovery decorations records intent without native mutation") {
            chrome.decorations = true
            chrome.decorations
        }
        verifyDeferredChromeMutation("Recovery level records intent without native mutation") {
            chrome.level = WindowLevel.ALWAYS_ON_TOP
            chrome.level == WindowLevel.ALWAYS_ON_TOP
        }
        verifyDeferredChromeMutation("Recovery visible records intent without native mutation") {
            chrome.visible = false
            !chrome.visible
        }
        verifyInvalidChromeRequest("Recovery setPosition returns Invalid without native mutation") {
            chrome.setPosition(LogicalPosition(23.0, 29.0))
        }
        verifyInvalidChromeRequest("Recovery setMinSize returns Invalid without native mutation") {
            chrome.setMinSize(LogicalSize(17.0, 19.0))
        }
        verifyInvalidChromeRequest("Recovery setMaxSize returns Invalid without native mutation") {
            chrome.setMaxSize(LogicalSize(41_000.0, 43_000.0))
        }
        val mode = currentModeCheck(
            requireNotNull(initialMode).identity,
            expectedCFEqualInitial = true,
        )
        log.verify("Recovery chrome requests leave initial display mode restored", mode.ok, mode.detail)
        if (!mode.ok) {
            finishWithFailure(host)
            return
        }

        try {
            clearRecoveryResizeInjection()
        } catch (error: Throwable) {
            log.verify("recovery resize injection clears before retry", false, error.toString())
            finishWithFailure(host)
            return
        }
        val result = chrome.setFullscreen(null)
        val accepted = result is RequestResult.Success
        log.verify(
            "certified Recovery retry succeeds after injection removal",
            accepted,
            result.toString(),
        )
        if (!accepted) {
            finishWithFailure(host)
            return
        }
        beginPhase(ExclusivePhase.CHROME_RECOVERY_EXIT)
    }

    private fun settleChromeRecoveryExit(host: ApplicationHost) {
        frames++
        if (frames < SETTLE_FRAMES) return
        val window = requireNotNull(chromeWindow)
        val native = requireNotNull(chromeNative)
        val mode = currentModeCheck(
            requireNotNull(initialMode).identity,
            expectedCFEqualInitial = true,
        )
        log.verify("Recovery retry restores initial display mode", mode.ok, mode.detail)
        val snapshot = ChromeNativeSnapshot.capture(native)
        val opening = requireNotNull(chromeOpeningSnapshot)
        val frameRestored = opening.frame.isCloseTo(snapshot.frame)
        log.verify(
            "Recovery retry restores opening frame",
            frameRestored,
            "expected=${opening.frame} actual=${snapshot.frame}",
        )
        val intent = chromeIntentCheck(native, RECOVERY_CHROME_INTENT)
        log.verify(
            "Recovery retry flushes latest style collection level and visibility",
            intent.ok,
            intent.detail,
        )
        val currentLayer = layerAddress(window)
        val layer = currentLayer == chromeLayerAddress
        log.verify(
            "layer address unchanged during Recovery chrome exit",
            layer,
            "expected=${chromeLayerAddress} actual=$currentLayer",
        )
        if (!mode.ok || !frameRestored || !layer) {
            finishWithFailure(host)
            return
        }

        window.close()
        ownedWindows.remove(window)
        log.verify("scenario completes within internal run deadline", true)
        phase = ExclusivePhase.DONE
        host.exit()
    }

    private fun freshExclusiveRequest(host: ApplicationHost): FullscreenMode.Exclusive {
        val currentPrimary = host.displays()?.primary ?: error("AppKit reported no primary monitor")
        val expectedDisplayId = requireNotNull(displayId)
        check((currentPrimary as? AppKitMonitor)?.displayId == expectedDisplayId) {
            "refreshed primary monitor does not match display $expectedDisplayId"
        }
        return FullscreenMode.Exclusive(
            monitor = currentPrimary,
            mode = requireNotNull(alternate).publicMode,
        )
    }

    private fun verifyImmediateTitle(label: String, value: String) {
        val chrome = requireNotNull(requireNotNull(chromeWindow).chrome)
        val native = requireNotNull(chromeNative)
        val before = ChromeNativeSnapshot.capture(native)
        chrome.title = value
        val actualTitle = native.titleAsString()
        val readback = before.mutationCheck(ChromeNativeSnapshot.capture(native))
        val ok = chrome.title == value && actualTitle == value && readback.ok
        log.verify(
            label,
            ok,
            "getter=${chrome.title} native=$actualTitle ${readback.detail}",
        )
    }

    private fun verifyDeferredChromeMutation(label: String, mutation: () -> Boolean) {
        val native = requireNotNull(chromeNative)
        val before = ChromeNativeSnapshot.capture(native)
        val intentOk = mutation()
        val readback = before.mutationCheck(ChromeNativeSnapshot.capture(native))
        log.verify(label, intentOk && readback.ok, "intentOk=$intentOk ${readback.detail}")
    }

    private fun verifyInvalidChromeRequest(
        label: String,
        request: () -> RequestResult<Unit>,
    ) {
        val native = requireNotNull(chromeNative)
        val before = ChromeNativeSnapshot.capture(native)
        val result = request()
        val invalid = result is RequestResult.Failure && result.error is RequestError.Invalid
        val readback = before.mutationCheck(ChromeNativeSnapshot.capture(native))
        log.verify(
            label,
            invalid && readback.ok,
            "result=$result ${readback.detail}",
        )
    }

    private fun clearRecoveryResizeInjection() {
        val observation = recoveryResizeObservation
        recoveryResizeObservation = null
        recoveryMutationPending = false
        observation?.close()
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
        try {
            clearRecoveryResizeInjection()
        } catch (error: Throwable) {
            failures++
            log.verify("recovery resize injection clears during cleanup", false, error.toString())
        }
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

private fun nativeLevelForIntent(level: WindowLevel): Long = when (level) {
    WindowLevel.NORMAL -> kCGNormalWindowLevel().toLong()
    WindowLevel.ALWAYS_ON_TOP -> kCGFloatingWindowLevel().toLong()
    WindowLevel.ALWAYS_ON_BOTTOM -> kCGNormalWindowLevel().toLong() - 1L
}

private fun chromeIntentCheck(window: NSWindow, expected: ChromeIntent): CheckResult {
    val style = window.styleMask()
    val titled = style.contains(NSWindowStyleMask.NSWindowStyleMaskTitled)
    val closable = style.contains(NSWindowStyleMask.NSWindowStyleMaskClosable)
    val miniaturizable = style.contains(NSWindowStyleMask.NSWindowStyleMaskMiniaturizable)
    val decorationsOk = if (expected.decorations) {
        titled && closable && miniaturizable
    } else {
        !titled && !closable && !miniaturizable
    }
    val resizableOk = style.contains(
        NSWindowStyleMask.NSWindowStyleMaskResizable,
    ) == expected.resizable
    val fullScreenCleared = !style.contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
    val fullScreenPrimary =
        NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
    val collection = window.collectionBehavior().rawValue
    val collectionOk = ((collection and fullScreenPrimary) != 0L) == expected.resizable
    val expectedLevel = nativeLevelForIntent(expected.level)
    val actualLevel = window.level()
    val actualVisible = window.isVisible()
    val ok = decorationsOk && resizableOk && fullScreenCleared && collectionOk &&
        actualLevel == expectedLevel && actualVisible == expected.visible
    return CheckResult(
        ok,
        "expected=$expected expectedLevel=$expectedLevel actualStyle=${style.rawValue} " +
            "actualCollection=$collection actualLevel=$actualLevel actualVisible=$actualVisible " +
            "decorationsOk=$decorationsOk resizableOk=$resizableOk " +
            "fullScreenCleared=$fullScreenCleared collectionOk=$collectionOk",
    )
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
