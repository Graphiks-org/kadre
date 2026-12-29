/*
AppKit consumer guide snippet.

Single source of truth for the `kotlin` code blocks of docs/docs/appkit-guide.md
and docs/docs/appkit-guide.fr.md: every block in those pages is a verbatim
excerpt of this file, and one block is the whole file. This file compiles
against the real public API with warnings as errors. It is documentation, not a
test: no Gradle task, scenario or driver runs it.

Consumer build setup (Kotlin DSL), quoted verbatim by the guide:

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

dependencies {
    implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
}

The snapshots repository is snapshots-only and is required because the kffi
1.0.0-SNAPSHOT runtime dependencies (org.graphiks.kffi:objc and
org.graphiks.kffi:posix) resolve there; a release line needs a released kffi
first. Start the JVM with -XstartOnFirstThread (AppKit gates window creation on
the process main thread) and --enable-native-access=ALL-UNNAMED (the kffi
bindings go through the FFM API).
*/
package org.graphiks.kadre.appkit.guide

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Toolkit
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.appkit.AppKitToolkit

/**
 * Entry point of the guide example. `runBlocking` must run on the process main
 * thread, which is why the JVM starts with `-XstartOnFirstThread`. At most one
 * AppKit event loop may be active per process: nested or concurrent
 * `runBlocking` calls are refused. `runBlocking` releases the active-loop guard
 * when it returns, so a sequential run with a NEW loop may follow; the `finally`
 * here only closes this loop, and a closed loop cannot run again.
 */
fun main() {
    val toolkit = AppKitToolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit, loop))
    } finally {
        loop.close()
    }
}

/**
 * The guide's complete example: a game window that activates on show and a
 * debug window shown without activation. Every event is routed by its
 * [WindowId], and every per-window piece of state — registry entry, renderer
 * layer, drawable size, fullscreen flag — is keyed by that id, so one window's
 * events never touch another window's state. Also demonstrates pointer lock,
 * frame pacing and the secondary-thread request pattern.
 */
private class GuideApplication(
    private val toolkit: Toolkit,
    private val loop: EventLoop,
) : Application {

    // Per-window state, keyed by WindowId: each open window keeps its own
    // registry entry, renderer layer, drawable size and fullscreen flag, so a
    // Created, Resized, Lost, key or close event only ever touches the entry
    // of the window it belongs to.
    private val windows = mutableMapOf<WindowId, Window>()
    private val metalLayers = mutableMapOf<WindowId, NativeSurface.MetalLayer>()
    private val drawableSizes = mutableMapOf<WindowId, PhysicalSize>()
    private val fullscreenWindows = mutableSetOf<WindowId>()

    // Role marker: which id is the game window (the pointer-lock owner and the
    // window whose close exits the application).
    private var gameId: WindowId? = null

    // Application-wide state: one suspend flag and one pacing origin/index
    // shared by every window of the application.
    private var suspended = false
    private var frameOrigin: Duration = Duration.ZERO
    private var frameIndex = 0
    private val frameBudget = 16.milliseconds

    // Process-wide state: the pointer lock has one owner per process (the game
    // window here), and the raw motion stream carries no WindowId, so its
    // deltas are integrated into one camera offset shared by every render.
    private var pointerLocked = false
    private var cameraX = 0.0
    private var cameraY = 0.0

    // Secondary-thread request pattern: the worker only flips this flag and
    // wakes the loop; the request itself is issued on the loop thread.
    @Volatile private var workerWantsRedraw = false

    override fun onStart(host: ApplicationHost) {
        frameOrigin = host.now()

        // The game window activates on show; the debug window is shown without
        // being made key. Both are resizable and visible, which Borderless
        // fullscreen requires.
        val gameResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdGame = gameResult.getOrNull()
        if (createdGame == null) {
            host.exit()
            return
        }
        gameId = createdGame.id
        windows[createdGame.id] = createdGame

        val debugResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdDebug = debugResult.getOrNull()
        if (createdDebug == null) {
            host.exit()
            return
        }
        windows[createdDebug.id] = createdDebug

        // Display geometry: Monitor.bounds is the full display bounds in the same global,
        // primary-relative, top-left logical point space that WindowChrome.setPosition
        // consumes, so a debug window can be placed inside a secondary display. bounds is
        // null when the backend cannot honestly provide that space; never substitute a
        // fabricated (0, 0) origin.
        val topology = host.displays()
        if (topology != null) {
            val secondaryBounds = topology.monitors()
                .firstOrNull { it !== topology.primary }
                ?.bounds
            if (secondaryBounds != null) {
                val target = LogicalPosition(
                    secondaryBounds.origin.x + 24.0,
                    secondaryBounds.origin.y + 32.0,
                )
                createdDebug.chrome?.setPosition(target)
            }
        }

        // Pointer lock is an optional capability: null when the platform has
        // none. It is process-wide state with one owner — the game window
        // here. Input Monitoring denial arrives as a typed
        // RequestError.Platform failure, not an exception.
        val lockResult = createdGame.pointerLock?.setLocked(true)
        pointerLocked = lockResult is RequestResult.Success
        if (lockResult is RequestResult.Failure && lockResult.error is RequestError.Platform) {
            println("pointer lock denied: ${lockResult.error.message}")
        }

        // Secondary-thread request pattern: off-thread requestRedraw and
        // requestClose calls throw, so a worker thread (an asset loader, a
        // network callback) flips a flag and calls EventLoop.wakeUp(), which is
        // safe from any thread. onAboutToWait issues the request on the loop
        // thread, for every open window.
        val worker = Thread {
            workerWantsRedraw = true
            loop.wakeUp()
        }
        worker.isDaemon = true
        worker.start()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        // Every event arrives under its own WindowId: route per window, never
        // per application, and keep each window's state under its own id.
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(window, event.event)
            WindowEvent.RedrawRequested -> render(window)
            WindowEvent.CloseRequested -> closeWindow(window)
            is WindowEvent.Focused -> onFocusChanged(window, event.focused)
            is WindowEvent.Key -> onKeyEvent(window, event)
            else -> Unit
        }
    }

    private fun onSurfaceEvent(window: WindowId, event: SurfaceEvent) {
        // Per-window renderer state: each event updates only the entry of the
        // window it arrives under.
        when (event) {
            is SurfaceEvent.Created -> {
                // Renderer responsibility: build the swapchain of THIS window
                // from its native handle and its drawable size.
                val surface = event.surface
                if (surface is NativeSurface.MetalLayer) {
                    metalLayers[window] = surface
                }
                drawableSizes[window] = event.sizePx
            }
            is SurfaceEvent.Resized -> {
                // Renderer responsibility: resize the swapchain of THIS window
                // to its new drawable size. AppKit keeps the same CAMetalLayer
                // across resizes, so the handle is not replaced.
                drawableSizes[window] = event.sizePx
            }
            SurfaceEvent.Lost -> {
                // Renderer responsibility: release the swapchain of THIS window
                // only. From this callback on, that window's surface.current
                // reads null and the loss is terminal for it; the other window
                // keeps its own state and keeps rendering.
                metalLayers.remove(window)
                drawableSizes.remove(window)
                fullscreenWindows.remove(window)
            }
        }
    }

    private fun onFocusChanged(window: WindowId, focused: Boolean) {
        // Focus is per window and native-driven: there is no programmatic focus
        // API, and activateOnShow only controls whether showing makes the window
        // key. The pointer lock is process-wide with one owner (the game window
        // here): focus loss of the owner releases it, and focus return does not
        // relock automatically.
        if (!focused && window == gameId) {
            pointerLocked = false
        }
    }

    private fun onKeyEvent(window: WindowId, event: WindowEvent.Key) {
        // Physical identity is layout-independent; the logical key is translated
        // from the active Unicode layout (null when no layout is available,
        // Key.Unidentified when its result is unrepresentable, Key.Dead for an
        // armed dead key), so games map physical positions for layout-independent
        // controls. Shortcuts are routed by the WindowId of the event: each key
        // acts on the window that received it, not on a fixed window.
        if (event.state != ButtonState.PRESSED || event.repeat) return
        when (event.physical) {
            PhysicalKey.Named(Scancode.F) -> toggleFullscreen(window)
            PhysicalKey.Named(Scancode.ESCAPE) -> {
                // Programmatic close: requestClose() asks the platform to
                // deliver CloseRequested, and the window is not closed until
                // close(). Issued here on the loop thread, for the window that
                // received the key.
                requestCloseWindow(window)
            }
            else -> Unit
        }
    }

    private fun requestCloseWindow(window: WindowId) {
        windows[window]?.requestClose()
    }

    private fun closeWindow(window: WindowId) {
        // CloseRequested asks; the window is not closed until close(), which is
        // idempotent and must run on the loop thread. The window leaves the
        // registry here; its per-window renderer state is dropped when its
        // SurfaceEvent.Lost arrives.
        windows.remove(window)?.close()
    }

    private fun toggleFullscreen(window: WindowId) {
        val chrome = windows[window]?.chrome ?: return
        // Exclusive fullscreen is honoured on macOS 26+ only, when the toolkit
        // reports the capability; Borderless is available wherever a window is.
        if (toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)) {
            println("exclusive fullscreen is available on this system")
        }
        // Per-window fullscreen state: exit with setFullscreen(null) before
        // switching modes; a direct Borderless <-> Exclusive switch is refused
        // with RequestError.Invalid.
        val request = if (window in fullscreenWindows) null else FullscreenMode.Borderless
        val result = chrome.setFullscreen(request)
        if (result is RequestResult.Success) {
            if (request == null) {
                fullscreenWindows.remove(window)
            } else {
                fullscreenWindows.add(window)
            }
        }
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        when (event) {
            is DeviceEvent.RawPointerMotion -> {
                // Raw deltas arrive here, not under a WindowId: the lock has one
                // process-wide owner, so the deltas are integrated into one
                // process-wide camera offset, not into per-window state. Each
                // value sums the native events since the previous drain.
                if (pointerLocked) {
                    cameraX += event.dx
                    cameraY += event.dy
                }
            }
            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        // The secondary-thread request, issued here on the loop thread for
        // every open window.
        if (workerWantsRedraw) {
            workerWantsRedraw = false
            requestRedrawAll()
        }

        // Exit once the game window is closed: host.window(id) returns null for
        // a closed window.
        val id = gameId
        if (id != null && host.window(id) == null) {
            host.exit()
            return
        }

        if (!suspended) {
            // Drive the next frame of every open window: RedrawRequested
            // originates only from Window.requestRedraw() and is coalesced per
            // window per turn. Each window then renders from its own
            // per-window state when its RedrawRequested arrives.
            requestRedrawAll()
        }

        // Frame pacing (application-wide): WaitUntil is an absolute deadline in
        // the ApplicationHost.now() scale, not a relative duration. Derive every
        // target from one origin so late frames do not accumulate drift.
        frameIndex += 1
        host.controlFlow = ControlFlow.WaitUntil(frameOrigin + frameBudget * frameIndex)
    }

    // Ask a redraw for every open window; each request is coalesced per window
    // and per turn.
    private fun requestRedrawAll() {
        for (window in windows.values) {
            window.requestRedraw()
        }
    }

    private fun render(window: WindowId) {
        // No rendering while suspended: not from the onAboutToWait that follows
        // onSuspended, nor from later turns, until onResumed arrives.
        if (suspended) return
        // Per-window renderer state: this window renders with its own layer and
        // its own drawable size, read under its own WindowId.
        val layer = metalLayers[window] ?: return
        val size = drawableSizes[window] ?: return
        drawFrame(window, layer, size)
    }

    private fun drawFrame(window: WindowId, layer: NativeSurface.MetalLayer, size: PhysicalSize) {
        // The consumer's renderer lives here. This snippet only prints the
        // per-window inputs; it does not acquire a drawable, draw or present.
        // A real renderer must acquire the drawable from `layer`, draw at `size`,
        // apply the process-wide camera offset (`cameraX`, `cameraY`) built from
        // raw motion, then present. kadre owns waiting and event delivery only;
        // vsync, presentation, drawable acquisition and device-loss handling stay
        // renderer-owned and remain consumer validation work.
        println(
            "frame window=${window.raw} layer=${layer.layer.raw}" +
                " size=${size.width}x${size.height} camera=$cameraX,$cameraY",
        )
    }

    override fun onSuspended(host: ApplicationHost) {
        // Pause rendering: no rendering from the onAboutToWait that follows
        // this call, nor from later turns, until onResumed. The flag is
        // application-wide, so it gates every window's render, and the consumer
        // pauses its own rendering work. The native layer and drawable size
        // stay valid across suspend/resume on AppKit, so the per-window maps
        // are kept; swapchain resources are released on SurfaceEvent.Lost and
        // on final teardown (onExit), not on suspend.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        // Rendering may resume: nothing was released on suspend — the
        // per-window layer and size stayed valid — so only the application-wide
        // flag is cleared and every window renders again from its own state.
        suspended = false
    }

    override fun onExit(host: ApplicationHost) {
        // Last callback: the final window and surface callbacks were delivered
        // before this runs, and no callback is dispatched once runBlocking
        // returns. Every per-window map is cleared here.
        windows.clear()
        metalLayers.clear()
        drawableSizes.clear()
        fullscreenWindows.clear()
    }
}
