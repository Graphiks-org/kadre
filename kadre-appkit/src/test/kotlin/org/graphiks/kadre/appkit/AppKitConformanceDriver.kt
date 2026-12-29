@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.abs
import kotlin.system.exitProcess
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.CFArrayGetCount
import org.graphiks.kffi.objc.CFArrayGetValueAtIndex
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.CGWindowListCreate
import org.graphiks.kffi.objc.CGWindowListOption
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitWindowGeometryReadResult
import org.graphiks.kffi.objc.appkit.AppKitWindowGeometryServices
import org.graphiks.kffi.objc.appkit.WindowOuterBoundsSnapshot
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * Drives the AppKit backend through the contract the way a consumer would.
 *
 * Runs forked with `-XstartOnFirstThread` by `AppKitConformanceProcessTest` under
 * `:kadre-appkit:test` — the single conformance-driver entry point — never inside a Gradle Test
 * worker: AppKit gates window creation on `pthread_main_np()`, which only the process first
 * thread satisfies.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main() {
    println("thread=${Thread.currentThread().name}")

    val toolkit = AppKitToolkit()
    verify("toolkit reports MACOS", toolkit.platform == PlatformName.MACOS, toolkit.platform.name)
    verify("toolkit claims WINDOW_CHROME", toolkit.supports(Capability.WINDOW_CHROME))
    verify("toolkit claims KEYBOARD", toolkit.supports(Capability.KEYBOARD))
    verify("toolkit claims POINTER", toolkit.supports(Capability.POINTER))
    verify("toolkit claims CURSOR_ICON", toolkit.supports(Capability.CURSOR_ICON))
    verify("toolkit refuses CURSOR_POSITION", !toolkit.supports(Capability.CURSOR_POSITION))
    verify("toolkit claims POINTER_LOCK", toolkit.supports(Capability.POINTER_LOCK))
    val macOs26OrLater = appKitIsMacOs26OrLater()
    val exclusiveCapability = toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)
    verify(
        "toolkit exclusive fullscreen capability matches the macOS 26 gate",
        exclusiveCapability == macOs26OrLater,
        "capability=$exclusiveCapability macOs26OrLater=$macOs26OrLater",
    )

    val driver = Driver(macOs26OrLater)
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(driver)
    } catch (error: Throwable) {
        println("FAIL  runBlocking threw ${error::class.simpleName}: ${error.message}")
        error.printStackTrace()
        exitProcess(1)
    } finally {
        loop.close()
    }

    val window = driver.window
    verify("createWindow succeeded", window != null)

    val created = driver.created
    verify("a SurfaceEvent.Created arrived", created != null)
    val createdSurface = created?.surface
    verify(
        "the created surface is a MetalLayer",
        createdSurface is NativeSurface.MetalLayer,
        createdSurface?.let { it::class.simpleName } ?: "null",
    )
    verify(
        "the MetalLayer carries a live pointer",
        createdSurface is NativeSurface.MetalLayer && createdSurface.layer.raw != 0L,
        (createdSurface as? NativeSurface.MetalLayer)?.layer?.raw?.toString() ?: "0",
    )
    verify(
        "the creation report matches the requested logical size",
        created != null && created.sizePx == LogicalSize(800.0, 500.0).toPhysical(created.scale),
        "${created?.sizePx} at scale ${created?.scale?.value}",
    )
    verify("scale is strictly positive", (created?.scale?.value ?: 0.0) > 0.0, "${created?.scale?.value}")
    verify(
        "the layer contents scale matches the surface scale",
        driver.layerScaleMatchesSurface,
        "layer=${driver.layerScale} surface=${driver.surfaceScale}",
    )
    verify(
        "the layer handle is stable across the resize",
        driver.layerStableAcrossResize,
        "recorded while the native window was alive",
    )
    verify(
        "the initial drawable size matches the surface",
        driver.initialDrawableSizeMatchesSurface,
        "measured before the sentinel write",
    )

    val resized = driver.resized
    verify("a SurfaceEvent.Resized arrived", resized != null)
    verify(
        "the resize report matches the requested content size",
        resized != null && resized.sizePx == LogicalSize(1024.0, 640.0).toPhysical(resized.scale),
        "${resized?.sizePx} at scale ${resized?.scale?.value}",
    )
    verify(
        "the surface host agrees with the last resize event",
        window?.surface?.sizePx == resized?.sizePx,
        "${window?.surface?.sizePx}",
    )
    verify(
        "the resize replaces a stale drawable size",
        driver.drawableSizeMatchesSurface,
        "drawable=${driver.drawableWidth}x${driver.drawableHeight} surface=${window?.surface?.sizePx}",
    )
    verify("onExit ran", driver.exitRan)

    val primary = driver.displays?.primary
    val monitors = driver.displays?.monitors().orEmpty()
    val again = driver.displays?.monitors().orEmpty()
    verify("the topology reports at least one monitor", monitors.isNotEmpty(), "${monitors.size}")
    verify(
        "the display handles are stable across queries",
        monitors.isNotEmpty() && monitors.zip(again).all { (before, after) -> before === after },
        "${monitors.size} monitor(s)",
    )
    verify(
        "the primary monitor is the first of the list",
        primary != null && monitors.size == again.size && primary === again.firstOrNull(),
        primary?.name ?: "null",
    )

    // runBlocking has already closed the window. Two more close calls must remain harmless.
    window?.close()
    window?.close()
    AppKitRuntime.turnRunLoop()

    // The contract: "Closing is idempotent. Using a closed window reports RequestError.Invalid."
    val closedChrome = window?.chrome
    val closedCursor = window?.cursor
    val closedPointerLock = window?.pointerLock
    val refusals = listOf(
        closedChrome?.setPosition(LogicalPosition(10.0, 10.0)),
        closedChrome?.setMinSize(LogicalSize(100.0, 100.0)),
        closedChrome?.setMaxSize(null),
        closedChrome?.setFullscreen(null),
        closedCursor?.setIcon(CursorIcon.DEFAULT),
        closedCursor?.setVisible(true),
        closedCursor?.setPosition(PhysicalPosition(10, 10)),
        closedPointerLock?.setLocked(true),
    )
    verify(
        "every request on a closed window reports Invalid",
        refusals.all { it is RequestResult.Failure && it.error is RequestError.Invalid },
        refusals.joinToString { result ->
            (result as? RequestResult.Failure)?.error?.message ?: result?.toString() ?: "null"
        },
    )

    val titleBefore = closedChrome?.title
    closedChrome?.title = "written after close"
    verify(
        "a closed window ignores chrome writes",
        closedChrome?.title == titleBefore,
        "${closedChrome?.title}",
    )
    verify(
        "the surface handle is gone once the window is closed",
        window?.surface?.current == null,
        "${window?.surface?.current}",
    )

    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

/** The one conformance window title, shared by creation and native lookup; identity is never index-based. */
private const val CONFORMANCE_WINDOW_TITLE = "kadre appkit conformance"

/** Bounded geometry readback poll: roughly 2 s timeout (a duration from poll start) at a short bounded interval. */
private const val GEOMETRY_POLL_TIMEOUT_NANOS: Long = 2_000_000_000L
private const val GEOMETRY_POLL_INTERVAL_NANOS: Long = 10_000_000L

private class Driver(
    private val macOs26OrLater: Boolean,
) : Application {
    var window: Window? = null
        private set

    var created: SurfaceEvent.Created? = null
        private set

    var resized: SurfaceEvent.Resized? = null
        private set

    var exitRan: Boolean = false
        private set

    var displays: DisplayTopology? = null
        private set

    var layerScale: Double? = null
        private set

    var surfaceScale: Double? = null
        private set

    var layerScaleMatchesSurface: Boolean = false
        private set

    var layerStableAcrossResize: Boolean = false
        private set

    var initialDrawableSizeMatchesSurface: Boolean = false
        private set

    var drawableSizeMatchesSurface: Boolean = false
        private set

    var drawableWidth: Double? = null
        private set

    var drawableHeight: Double? = null
        private set

    private var metalLayer: CAMetalLayer? = null
    private var frames: Int = 0
    private var nativeWindow: NSWindow? = null
    private var boundsBeforeResize: WindowOuterBoundsSnapshot? = null
    private var finishRequested: Boolean = false

    override fun onStart(host: ApplicationHost) {
        displays = host.displays()
        host.controlFlow = ControlFlow.Poll

        val exclusive = host.createWindow(WindowAttributes(fullscreen = FullscreenMode.Exclusive()))
        if (macOs26OrLater) {
            verify(
                "invisible exclusive creation reports Invalid before capture",
                exclusive is RequestResult.Failure && exclusive.error is RequestError.Invalid,
                exclusive.toString(),
            )
        } else {
            verify(
                "pre-26 exclusive creation reports Unsupported",
                exclusive is RequestResult.Failure && exclusive.error is RequestError.Unsupported,
                exclusive.toString(),
            )
        }

        val fixedSize = host.createWindow(
            WindowAttributes(
                title = "kadre fixed-size conformance",
                size = LogicalSize(400.0, 300.0),
                resizable = false,
                decorations = false,
            ),
        ).getOrNull()
        verify("a fixed-size window is created", fixedSize != null)
        val refusedFullscreen = fixedSize?.chrome?.setFullscreen(FullscreenMode.Borderless)
        verify(
            "a fixed-size window refuses borderless fullscreen",
            refusedFullscreen is RequestResult.Failure && refusedFullscreen.error is RequestError.Invalid,
            refusedFullscreen.toString(),
        )
        val leavingFullscreen = fixedSize?.chrome?.setFullscreen(null)
        verify(
            "leaving fullscreen when not fullscreen is a no-op success",
            leavingFullscreen is RequestResult.Success,
            leavingFullscreen.toString(),
        )
        val exclusiveSetter = fixedSize?.chrome?.setFullscreen(FullscreenMode.Exclusive())
        if (macOs26OrLater) {
            verify(
                "invisible exclusive setter reports Invalid before capture",
                exclusiveSetter is RequestResult.Failure && exclusiveSetter.error is RequestError.Invalid,
                exclusiveSetter.toString(),
            )
        } else {
            verify(
                "pre-26 exclusive setter reports Unsupported",
                exclusiveSetter is RequestResult.Failure && exclusiveSetter.error is RequestError.Unsupported,
                exclusiveSetter.toString(),
            )
        }
        fixedSize?.close()

        val created = host.createWindow(
            WindowAttributes(
                title = CONFORMANCE_WINDOW_TITLE,
                size = LogicalSize(800.0, 500.0),
                visible = true,
            ),
        )
        window = created.getOrNull()
        verify("createWindow returns Success", window != null)
        if (window == null) host.exit()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (window != this.window?.id) return
        when (val surfaceEvent = (event as? WindowEvent.Surface)?.event) {
            is SurfaceEvent.Created -> created = surfaceEvent
            is SurfaceEvent.Resized -> resized = surfaceEvent
            else -> Unit
        }
    }

    /**
     * AppKit resizes a window when the user drags it or when the application asks; the contract has
     * no setter for it, so the driver asks AppKit directly, exactly as a user drag would.
     */
    override fun onAboutToWait(host: ApplicationHost) {
        if (finishRequested) return
        frames++
        if (frames == 3) {
            // The NSArray stays alive in this local for the whole lookup; titles are read in an
            // autoreleasePool. Identity is the unique title, never the array index: closed windows
            // can linger in NSApplication.windows() and ordering is not identity.
            val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
            val candidates = (0L until windows.count()).map { index -> NSWindow(windows.objectAtIndex(index)) }
            val selection = selectExactlyOneByTitle(
                candidates,
                titleOf = { window -> autoreleasePool { window.titleAsString() } },
                targetTitle = CONFORMANCE_WINDOW_TITLE,
            )
            verify(
                "AppKit lists exactly one window titled '$CONFORMANCE_WINDOW_TITLE'",
                selection.match != null,
                "windows=${windows.count()} titleMatches=${selection.matchCount}",
            )
            val native = selection.match
            if (native == null) {
                // Fail cleanly: never resize, move or read another window when identity is ambiguous.
                host.exit()
                return
            }
            nativeWindow = native
            val number = native.windowNumber()
            verify(
                "the Window Server lists the window on screen under Poll",
                isOnScreen(number),
                "windowNumber=$number",
            )
            boundsBeforeResize = (AppKitWindowGeometryServices.readOuterBounds(native)
                as? AppKitWindowGeometryReadResult.Read)?.bounds
            verify("the Window Server exposes the outer bounds", boundsBeforeResize != null)

            val layer = (created?.surface as? NativeSurface.MetalLayer)?.layer?.raw
                ?.takeIf { it != 0L }
                ?.let { CAMetalLayer(MemorySegment.ofAddress(it)) }
            metalLayer = layer
            verify("the MetalLayer is available for drawable checks", layer != null)
            if (layer != null) {
                val initial = layer.drawableSize()
                val expected = window?.surface?.sizePx
                initialDrawableSizeMatchesSurface = expected != null &&
                    initial.width == expected.width.toDouble() && initial.height == expected.height.toDouble()
                layer.setDrawableSize(CGSize(13.0, 13.0))
            }
            native.setContentSize(NSSize(1024.0, 640.0))
        }
        if (resized != null) {
            finishRequested = true
            finishContract(host)
        } else if (frames > 200) {
            verify("the Window Server commits the resize under Poll", false, "no resize after 200 frames")
            host.exit()
        }
    }

    private fun finishContract(host: ApplicationHost) {
        verifyWindowServerResize()

        val currentWindow = window
        val createdSurface = created?.surface
        val currentSurface = currentWindow?.surface?.current
        layerStableAcrossResize =
            currentSurface is NativeSurface.MetalLayer && createdSurface is NativeSurface.MetalLayer &&
            currentSurface.layer.raw == createdSurface.layer.raw

        surfaceScale = currentWindow?.surface?.scale?.value
        layerScale = (createdSurface as? NativeSurface.MetalLayer)?.layer?.raw
            ?.takeIf { it != 0L }
            ?.let { CAMetalLayer(MemorySegment.ofAddress(it)).contentsScale() }
        layerScaleMatchesSurface = layerScale != null && layerScale == surfaceScale

        val drawable = metalLayer?.drawableSize()
        drawableWidth = drawable?.width
        drawableHeight = drawable?.height
        val expectedDrawable = currentWindow?.surface?.sizePx
        drawableSizeMatchesSurface = drawable != null && expectedDrawable != null &&
            drawable.width == expectedDrawable.width.toDouble() &&
            drawable.height == expectedDrawable.height.toDouble()

        val native = nativeWindow
        val chrome = currentWindow?.chrome
        if (native == null || chrome == null) {
            verify("the native window is available for chrome checks", false)
        } else {
            // AppKit is asked directly, because the Kotlin side can be self-consistent while the
            // window is not: the mask is what edge dragging and the green button read.
            chrome.decorations = false
            chrome.resizable = true
            verify(
                "a borderless window keeps the resize bit",
                native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable) &&
                    !native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskTitled),
                native.styleMask().toString(),
            )
            chrome.decorations = true
            verify(
                "turning decorations back on keeps resizing enabled",
                chrome.resizable && native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable),
                native.styleMask().toString(),
            )

            val invalidPosition = chrome.setPosition(LogicalPosition(Double.NaN, 0.0))
            verify(
                "a non-finite position reports Invalid",
                invalidPosition is RequestResult.Failure && invalidPosition.error is RequestError.Invalid,
                invalidPosition.toString(),
            )
            val target = LogicalPosition(100.0, 50.0)
            val moved = chrome.setPosition(target)
            // Publication is asynchronous: poll the same native window with the run loop turned
            // before each read, bounded by a roughly 2 s timeout measured from poll start. A read
            // completing at or after the budget times out (the deadline wins ties); timeout is
            // never success, and the final assertion shares the strict predicate with the poll.
            val poll = pollGeometryUntil(
                target = target,
                timeoutNanos = GEOMETRY_POLL_TIMEOUT_NANOS,
                intervalNanos = GEOMETRY_POLL_INTERVAL_NANOS,
                nowNanos = { System.nanoTime() },
                turnRunLoop = { AppKitRuntime.turnRunLoop() },
                read = { AppKitWindowGeometryServices.readOuterBounds(native) },
                sleepNanos = { nanos -> Thread.sleep(nanos / 1_000_000L, (nanos % 1_000_000L).toInt()) },
            )
            verify(
                "setPosition moves the live outer frame in global primary points",
                moved is RequestResult.Success && !poll.timedOut &&
                    geometryReadMatchesTarget(poll.lastRead, target),
                "result=$moved finalReadback=${poll.lastRead} attempts=${poll.attempts} " +
                    "timedOut=${poll.timedOut} elapsedMillis=${poll.elapsedNanos / 1_000_000.0}",
            )
        }
        host.exit()
    }

    private fun verifyWindowServerResize() {
        val native = nativeWindow
        val before = boundsBeforeResize
        if (native == null) {
            verify("the Window Server commits the resize under Poll", false, "no native window")
            return
        }
        val after = AppKitWindowGeometryServices.readOuterBounds(native)
        val scale = native.backingScaleFactor()
        val committed = before != null && after is AppKitWindowGeometryReadResult.Read &&
            abs(after.bounds.width - before.width - 224.0) < 0.5 &&
            abs(after.bounds.height - before.height - 140.0) < 0.5
        verify(
            "the Window Server commits the resize under Poll",
            committed,
            "before=$before after=$after scale=$scale",
        )
    }

    override fun onExit(host: ApplicationHost) {
        exitRan = true
    }
}

// CGWindowListCreate returns raw CGWindowID values, unlike CGWindowListCopyWindowInfo's dictionaries.
// Do not wrap these elements in NSNumber: they are integers, not object pointers.
private fun isOnScreen(windowNumber: Long): Boolean {
    val windows = CGWindowListCreate(CGWindowListOption.kCGWindowListOptionOnScreenOnly, 0)
    if (windows == MemorySegment.NULL) return false
    try {
        for (index in 0 until CFArrayGetCount(windows)) {
            val number = CFArrayGetValueAtIndex(windows, index)
            if (number.address() == windowNumber) return true
        }
        return false
    } finally {
        CFRelease(windows)
    }
}
