@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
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
 * Run through `appKitConformance`, never through a Gradle Test worker: AppKit gates window
 * creation on `pthread_main_np()`, which only the process first thread satisfies.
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
    verify("toolkit refuses EXCLUSIVE_FULLSCREEN", !toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN))

    val driver = Driver()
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

    val layerScale = (createdSurface as? NativeSurface.MetalLayer)?.layer?.raw
        ?.takeIf { it != 0L }
        ?.let { CAMetalLayer(MemorySegment.ofAddress(it)).contentsScale() }
    verify(
        "the layer contents scale matches the window scale",
        layerScale != null && layerScale == created.scale.value,
        "layer=$layerScale window=${created?.scale?.value}",
    )

    val currentLayer = window?.surface?.current
    verify(
        "the layer handle is stable across the resize",
        currentLayer is NativeSurface.MetalLayer && createdSurface is NativeSurface.MetalLayer &&
            currentLayer.layer.raw == createdSurface.layer.raw,
        "${currentLayer?.let { it::class.simpleName }}",
    )

    val resized = driver.resized
    verify("a SurfaceEvent.Resized arrived", resized != null)
    verify(
        "the resize report matches the requested content size",
        resized != null && resized.sizePx == LogicalSize(1024.0, 640.0).toPhysical(resized.scale),
        "${resized?.sizePx} at scale ${resized?.scale?.value}",
    )
    verify("the surface host agrees with the last resize event", window?.surface?.sizePx == resized?.sizePx, "${window?.surface?.sizePx}")

    // AppKit is asked directly, because the Kotlin side can be self-consistent while the window is
    // not: the mask is what edge dragging and the green button read.
    val nativeWindow = NSWindow(
        NSArray(NSApplication(NSApplication.sharedApplication()).windows()).objectAtIndex(0L),
    )
    val chrome = window?.chrome
    chrome?.decorations = false
    chrome?.resizable = true
    verify(
        "a borderless window keeps the resize bit",
        nativeWindow.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable) &&
            !nativeWindow.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskTitled),
        nativeWindow.styleMask().toString(),
    )
    chrome?.decorations = true
    verify(
        "turning decorations back on keeps resizing enabled",
        chrome?.resizable == true &&
            nativeWindow.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskResizable),
        nativeWindow.styleMask().toString(),
    )

    verify("onExit ran", driver.exitRan)

    // A run loop turn has to wait: this backend installs no run loop sources, so
    // `-[NSRunLoop runMode:beforeDate:]` returns immediately and a turn that trusted it would spin
    // a core at 100%. The driver measures the wall time instead of assuming it.
    val pumpStarted = System.nanoTime()
    AppKitRuntime.pumpRunLoop(0.2)
    val pumpedSeconds = (System.nanoTime() - pumpStarted) / NANOS_PER_SECOND
    verify(
        "a 200 ms run loop turn actually waits",
        pumpedSeconds >= 0.15,
        "%.3f s".format(pumpedSeconds),
    )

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

    // No real fullscreen transition can complete in this process: the application never becomes
    // active, even after `activateIgnoringOtherApps(true)` or `activate()`, and setting the
    // FullScreen bit of the style mask by hand aborts the process. The driver therefore seeds the
    // observed state through the same entry point the loop uses, then checks that the next poll
    // reconciles the intent with the mask AppKit really reports. Deleting the call in pollEvents
    // fails the second assertion.
    val appKitWindow = window as? AppKitWindow
    val appKitChrome = window?.chrome as? AppKitChrome
    appKitChrome?.observeFullscreen(reportedFullscreen = true)
    verify(
        "the chrome tracks a fullscreen transition as requested",
        appKitChrome?.fullscreenRequested == true,
        "requested=${appKitChrome?.fullscreenRequested}",
    )

    appKitWindow?.pollEvents()
    verify(
        "the next poll reconciles the intent with the mask AppKit reports",
        appKitChrome?.fullscreenRequested == false,
        "requested=${appKitChrome?.fullscreenRequested} mask=${nativeWindow.styleMask().rawValue}",
    )

    // Exercises the ownership decision in close(): the +1 taken by alloc is balanced there, and
    // `releasedWhenClosed` is off so AppKit does not spend it first. A wrong balance aborts the
    // process right here instead of failing an assertion.
    val windowsBeforeClose = NSArray(NSApplication(NSApplication.sharedApplication()).windows()).count()
    window?.close()
    window?.close()
    AppKitRuntime.pumpRunLoop(0.2)
    val windowsAfterClose = NSArray(NSApplication(NSApplication.sharedApplication()).windows()).count()
    // A wrong retain/release balance aborts the process here rather than failing an assertion, so
    // reaching this line is the check. The window staying in AppKit's list is expected and proves
    // nothing either way: NSApp holds its own reference, which is AppKit's business, not ours.
    verify(
        "closing twice does not double-release the window",
        windowsBeforeClose == 1L,
        "listed before=$windowsBeforeClose, after close=$windowsAfterClose",
    )

    // The contract: "Closing is idempotent. Using a closed window reports RequestError.Invalid."
    // close() gives the window's retain back, so a request that reached AppKit would be a
    // use-after-free rather than a wrong answer: every one of them has to be refused first.
    val closedChrome = window?.chrome
    val refusals = listOf(
        closedChrome?.setPosition(LogicalPosition(10.0, 10.0)),
        closedChrome?.setMinSize(LogicalSize(100.0, 100.0)),
        closedChrome?.setMaxSize(null),
        closedChrome?.setFullscreen(null),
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

    // `toggleFullScreen:` animates and refuses a window that cannot be resized, so the backend
    // answers from the intent it tracks rather than from a style mask that lags by an animation.
    val exclusive = driver.host?.createWindow(WindowAttributes(fullscreen = FullscreenMode.Exclusive()))
    verify(
        "creating a window with exclusive fullscreen reports Unsupported",
        exclusive is RequestResult.Failure && exclusive.error is RequestError.Unsupported,
        exclusive?.toString() ?: "null",
    )

    val fixedSize = driver.host
        ?.createWindow(
            WindowAttributes(
                title = "kadre fixed-size conformance",
                size = LogicalSize(400.0, 300.0),
                resizable = false,
                decorations = false,
            ),
        )
        ?.getOrNull()
    verify("a fixed-size window is created", fixedSize != null)
    val refusedFullscreen = fixedSize?.chrome?.setFullscreen(FullscreenMode.Borderless)
    verify(
        "a fixed-size window refuses borderless fullscreen",
        refusedFullscreen is RequestResult.Failure && refusedFullscreen.error is RequestError.Invalid,
        refusedFullscreen?.toString() ?: "null",
    )
    val leavingFullscreen = fixedSize?.chrome?.setFullscreen(null)
    verify(
        "leaving fullscreen when not fullscreen is a no-op success",
        leavingFullscreen is RequestResult.Success,
        leavingFullscreen?.toString() ?: "null",
    )
    fixedSize?.close()

    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private const val NANOS_PER_SECOND: Double = 1_000_000_000.0

private class Driver : Application {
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

    var host: ApplicationHost? = null
        private set

    private var frames: Int = 0

    override fun onStart(host: ApplicationHost) {
        this.host = host
        displays = host.displays()
        host.controlFlow = ControlFlow.Poll
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre appkit conformance",
                size = LogicalSize(800.0, 500.0),
                visible = true,
            ),
        )
        window = created.getOrNull()
        verify("createWindow returns Success", window != null)
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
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
        frames++
        if (frames == 3) {
            val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
            verify("AppKit lists the created window", windows.count() > 0, windows.count().toString())
            NSWindow(windows.objectAtIndex(0L)).setContentSize(NSSize(1024.0, 640.0))
        }
        if (resized != null || frames > 200) {
            host.exit()
        }
    }

    override fun onExit(host: ApplicationHost) {
        exitRan = true
    }
}
