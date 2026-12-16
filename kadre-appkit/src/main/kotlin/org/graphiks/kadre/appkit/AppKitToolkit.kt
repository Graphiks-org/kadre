@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSApplicationActivationPolicy
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.posix.DarwinProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The macOS backend: real `NSWindow`s, each hosting a `CAMetalLayer`.
 *
 * Capabilities are reported from what is implemented, never from what the platform could do:
 * pointer locking, cursor control and adopted host views are absent from this version, so their
 * properties are `null` and [supports] answers `false`.
 *
 * No input event is delivered yet either. Driving `-[NSRunLoop runMode:beforeDate:]` does not install
 * the `NSEvent` pump that lives inside `-[NSApplication run]`, so no key, pointer, scroll or focus
 * event can reach the caller, and the `CloseRequested` this backend reports is the echo of
 * [Window.requestClose], not the window's red button. A consumer must keep its own input path until
 * that pump exists.
 */
public class AppKitToolkit : DesktopToolkit {
    override val platform: PlatformName get() = PlatformName.MACOS

    override fun supports(capability: Capability): Boolean = capability in SUPPORTED_CAPABILITIES

    override fun createEventLoop(config: EventLoopConfig): EventLoop = AppKitEventLoop()

    private companion object {
        val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.WINDOW_CHROME,
            Capability.WINDOW_POSITION,
            Capability.DECORATIONS,
            Capability.DISPLAY_TOPOLOGY,
        )
    }
}

/**
 * AppKit's event loop.
 *
 * AppKit has no `poll` primitive: the only way to let a window map, resize or repaint is to turn
 * the run loop. [ControlFlow.Poll] therefore turns it with a zero timeout, [ControlFlow.WaitUntil]
 * turns it until the deadline, and [ControlFlow.Wait] uses a bounded turn because this version has
 * no run-loop source to interrupt, so [wakeUp] is observed within that bound rather than instantly.
 */
public class AppKitEventLoop internal constructor() : EventLoop {
    private var closed: Boolean = false
    private val wakeUpRequested: AtomicBoolean = AtomicBoolean(false)

    override fun runBlocking(application: Application) {
        check(!closed) { "this event loop has been closed" }
        check(DarwinProcess.isMainThread()) {
            "AppKit requires the process main thread; start the JVM with -XstartOnFirstThread"
        }

        AppKitApplication.ensureLaunched()

        val host = AppKitHost(onWakeUp = { wakeUpRequested.set(true) })
        application.onStart(host)
        while (!host.exitRequested) {
            step(host, application)
        }
        application.onExit(host)
    }

    override fun wakeUp() {
        wakeUpRequested.set(true)
    }

    override fun close() {
        closed = true
    }

    private fun step(host: AppKitHost, application: Application) {
        AppKitRuntime.pumpRunLoop(waitSeconds(host))

        while (host.hasPending()) {
            val pending = host.removeFirstPending()
            application.onWindowEvent(pending.first, pending.second)
        }

        for (window in host.openWindows()) {
            for (event in window.pollEvents()) {
                application.onWindowEvent(window.id, event)
            }
            if (window.consumeRedrawRequest()) {
                application.onWindowEvent(window.id, WindowEvent.RedrawRequested)
            }
            if (window.consumeCloseRequest()) {
                application.onWindowEvent(window.id, WindowEvent.CloseRequested)
            }
        }

        application.onAboutToWait(host)
    }

    private fun waitSeconds(host: AppKitHost): Double = when (val flow = host.controlFlow) {
        ControlFlow.Poll -> 0.0
        ControlFlow.Wait -> if (wakeUpRequested.getAndSet(false)) 0.0 else WAIT_BOUND_SECONDS
        // Bounded even when the deadline is far away: `wakeUp` is drained between turns, so an
        // unbounded turn would make it unobservable until the deadline, which is what the class
        // documentation promises it is not.
        is ControlFlow.WaitUntil -> {
            val remaining: Duration = flow.deadline - host.now()
            if (remaining <= Duration.ZERO) {
                0.0
            } else {
                minOf(remaining.toDouble(DurationUnit.SECONDS), WAIT_BOUND_SECONDS)
            }
        }
    }

    private companion object {
        /**
         * Upper bound on a [ControlFlow.Wait] turn. Turning the run loop with a far-future date would
         * block until an AppKit event arrives, and nothing would ever arrive for a windowed game that
         * only renders. A quarter second keeps an idle application at four wakeups per second.
         */
        const val WAIT_BOUND_SECONDS: Double = 0.25
    }
}

/** Launches the shared application once per process, as AppKit requires before any window exists. */
internal object AppKitApplication {
    private var launched: Boolean = false

    fun ensureLaunched() {
        if (launched) return
        autoreleasePool {
            val application = NSApplication(NSApplication.sharedApplication())
            application.setActivationPolicy(
                NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular,
            )
            application.finishLaunching()
        }
        launched = true
    }
}

private class AppKitHost(
    private val onWakeUp: () -> Unit,
) : ApplicationHost {
    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val windows: MutableList<AppKitWindow> = mutableListOf()
    private val topology: AppKitDisplays = AppKitDisplays()
    private val pending: ArrayDeque<Pair<WindowId, WindowEvent>> = ArrayDeque()
    private val originNanos: Long = System.nanoTime()
    private var nextWindowId: Long = 1L
    private var exitRequestedFlag: Boolean = false

    val exitRequested: Boolean get() = exitRequestedFlag

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> {
        val id = WindowId(nextWindowId++)
        val created = AppKitWindow.create(id, attributes)
        if (created is RequestResult.Failure) return created
        val window = (created as RequestResult.Success).value
        windows.add(window)
        pending.addLast(id to window.createdEvent())
        return created
    }

    override fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes,
    ): RequestResult<Window> = RequestResult.Failure(
        RequestError.Unsupported("adopting a host NSView is not implemented by this backend yet"),
    )

    override fun windows(): List<Window> = openWindows()

    override fun window(id: WindowId): Window? = openWindows().firstOrNull { it.id == id }

    override fun displays(): DisplayTopology = topology

    override fun gamepads(): GamepadSource? = null

    override fun wakeUp() {
        onWakeUp()
    }

    override fun exit() {
        exitRequestedFlag = true
    }

    fun openWindows(): List<AppKitWindow> = windows.filterNot { it.isClosed }

    fun hasPending(): Boolean = pending.isNotEmpty()

    fun removeFirstPending(): Pair<WindowId, WindowEvent> = pending.removeFirst()
}
