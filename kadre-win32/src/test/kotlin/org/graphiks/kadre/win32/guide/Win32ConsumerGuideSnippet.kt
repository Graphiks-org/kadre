/*
Win32 consumer guide snippet.

Single source of truth for the application `kotlin` code blocks of
docs/docs/win32-guide.md and docs/docs/win32-guide.fr.md: those blocks are
verbatim excerpts of this file. This file compiles against the real public API
with warnings as errors. It is documentation, not a test: no Gradle task,
scenario or driver runs it.

Consumer build setup (Kotlin DSL), quoted verbatim by the guide:

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

dependencies {
    implementation("org.graphiks:kadre-win32:1.0.0-SNAPSHOT")
}

The snapshots repository is snapshots-only and is required while the kffi
1.0.0-SNAPSHOT runtime dependencies resolve there; a release line needs a
released kffi first. Start the JVM with
--enable-native-access=ALL-UNNAMED because the kffi bindings use the FFM API.
Win32 does not require AppKit's -XstartOnFirstThread flag. Create and run the
event loop on the same thread; EventLoopConfig.anyThread=true is rejected.
*/
package org.graphiks.kadre.win32.guide

import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Toolkit
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.getOrThrow
import org.graphiks.kadre.win32.Win32Toolkit

/** Entry point of the guide example, running on the thread that created the loop. */
public fun main(): Unit {
    val toolkit = Win32Toolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit))
    } finally {
        loop.close()
    }
}

/**
 * Complete multi-window example. Every per-window value is keyed by WindowId,
 * so input, redraw, geometry and surface loss for one HWND cannot mutate another
 * window's state. The render function is a placeholder: drawable acquisition,
 * D3D12/Vulkan rendering and presentation remain consumer-owned.
 */
private class GuideApplication(
    private val toolkit: Toolkit,
) : Application {
    private val windows = mutableMapOf<WindowId, Window>()
    private val surfaces = mutableMapOf<WindowId, NativeSurface>()
    private val drawableSizes = mutableMapOf<WindowId, PhysicalSize>()
    private var gameId: WindowId? = null
    private var closeRequested = false
    private var suspended = false

    override fun onStart(host: ApplicationHost) {
        println("pointer lock available: ${toolkit.supports(Capability.POINTER_LOCK)}")

        val game = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
            ),
        ).getOrThrow()
        gameId = game.id
        windows[game.id] = game

        val debug = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
            ),
        ).getOrThrow()
        windows[debug.id] = debug
        debug.chrome?.setPosition(LogicalPosition(40.0, 40.0))?.getOrThrow()

        host.controlFlow = ControlFlow.Wait
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        val ownedWindow = windows[window] ?: return
        when (event) {
            is WindowEvent.Surface -> when (val surfaceEvent = event.event) {
                is SurfaceEvent.Created -> {
                    surfaces[window] = surfaceEvent.surface
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                is SurfaceEvent.Resized -> {
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                SurfaceEvent.Lost -> {
                    surfaces.remove(window)
                    drawableSizes.remove(window)
                    windows.remove(window)
                    if (window == gameId) closeRequested = true
                }
            }

            WindowEvent.RedrawRequested -> render(window)

            WindowEvent.CloseRequested -> {
                if (window == gameId) closeRequested = true
                ownedWindow.close()
            }

            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (closeRequested) {
            host.exit()
            return
        }
        if (!suspended) {
            windows.values.toList().forEach(Window::requestRedraw)
        }
    }

    override fun onSuspended(host: ApplicationHost) {
        // Rendering while suspended is consumer policy on Win32, not backend suppression.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        suspended = false
    }

    override fun onExit(host: ApplicationHost) {
        windows.values.toList().forEach(Window::close)
        windows.clear()
        surfaces.clear()
        drawableSizes.clear()
    }

    private fun render(window: WindowId) {
        if (suspended) return
        val surface = surfaces[window] as? NativeSurface.Win32 ?: return
        val size = drawableSizes[window] ?: return
        println("render hwnd=${surface.hwnd.raw} drawable=${size.width}x${size.height}")
    }
}
