@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSApplicationActivationOptions
import org.graphiks.kffi.objc.NSApplicationActivationPolicy
import org.graphiks.kffi.objc.NSEventMask
import org.graphiks.kffi.objc.NSRunningApplication
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitProcessActivation
import org.graphiks.kffi.posix.DarwinProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * The macOS backend: real `NSWindow`s, each hosting a `CAMetalLayer`.
 *
 * Keyboard, pointer, scroll, focus and close-request events are delivered through a managed content
 * view and an application event pump. Logical key values are translated through the current Unicode
 * keyboard layout with kffi's `UCKeyTranslate`; physical identity remains layout-independent. `logical`
 * is `null` when no translation was attempted (no Unicode layout, a modifier/Fn transition, or an
 * unmatched release), and `Key.Unidentified` when a layout was consulted but its result cannot be
 * represented. A release reuses the logical value stored for its press.
 *
 * Text arrives as `WindowEvent.Text` whose immediate native-string commits come only from the focused
 * view's `NSTextInputClient` `insertText:` callback, plus at most one deferred newline `Text` per
 * outermost interpretation chain when Return is interpreted as only `insertNewline:` with no commit
 * anywhere in that chain. Marked (IME) text is tracked per window but never emitted, raw `NSEvent`
 * responder strings are never exposed as text, and focus loss or close cancels the composition without
 * a stale commit. Inline marked-text display, per-character candidate geometry and real IME
 * composition validation remain out of scope. Command+Q is detected from the logical `q`/`Q` produced
 * by the active layout: shortcut detection translates with Command alone, so Shift, Option, Control
 * and Caps Lock do not disable it, while the delivered Key event keeps its real modifiers and logical
 * value. If no logical q/Q can be translated, the backend does not fall back to a physical keycode.
 *
 * Capabilities are reported from what is implemented, never from what the platform could do:
 * cursor icons and visibility are installed through each content view's cursor rects. Pointer
 * locking uses a listen-only CoreGraphics tap and reports unaccelerated motion as
 * [DeviceEvent.RawPointerMotion]. Cursor positioning and adopted host views remain absent, so their
 * requests report `Unsupported`. Exclusive fullscreen is reported only on macOS 26 and later.
 *
 * Gamepads are supported on macOS 13 and later only: [Capability.GAMEPAD] and a non-null
 * [ApplicationHost.gamepads] follow that gate, and pre-13 opens no native factory. A connected pad
 * emits [DeviceEvent.GamepadConnected] followed by a complete initial button/axis snapshot —
 * neutral values included — delivered as snapshot notifications, not physical transitions during
 * launch; a fully mapped standard pad reports 17 buttons and 6 axes. Standard controls are mapped
 * from the actual GameController element names (A/B/X/Y to SOUTH/EAST/WEST/NORTH, shoulders to
 * bumpers, stick clicks to LEFT/RIGHT_STICK, triggers to both digital button and analog axis,
 * Menu/Options/Home to START/SELECT/HOME, dpad to four digital buttons, thumbsticks to four axes
 * with Y positive up, clamped to the contract ranges); unknown, ambiguous or kind-mismatched inputs
 * are ignored without changing the recognized counts. Portable `GamepadId`s are allocated by the
 * backend, and a reconnect gets a fresh id and a fresh snapshot. Rumble is not implemented:
 * [GamepadSource.setRumble] returns [RequestError.Unsupported] while the source is active and
 * [RequestError.Invalid] after close, and makes no haptics calls.
 */
public class AppKitToolkit() : DesktopToolkit {
    private var pointerNative: AppKitPointerNative = CoreGraphicsPointerNative
    private var isMacOs26OrLater: () -> Boolean = ::appKitIsMacOs26OrLater
    private var isMacOs13OrLater: () -> Boolean = ::appKitIsMacOs13OrLater

    internal constructor(pointerNative: AppKitPointerNative) : this() {
        this.pointerNative = pointerNative
    }

    internal constructor(isMacOs26OrLater: () -> Boolean) : this() {
        this.isMacOs26OrLater = isMacOs26OrLater
    }

    internal constructor(
        isMacOs26OrLater: () -> Boolean,
        isMacOs13OrLater: () -> Boolean,
    ) : this() {
        this.isMacOs26OrLater = isMacOs26OrLater
        this.isMacOs13OrLater = isMacOs13OrLater
    }

    override val platform: PlatformName get() = PlatformName.MACOS

    override fun supports(capability: Capability): Boolean =
        when (capability) {
            Capability.EXCLUSIVE_FULLSCREEN -> isMacOs26OrLater()
            Capability.GAMEPAD -> isMacOs13OrLater()
            else -> capability in SUPPORTED_CAPABILITIES
        }

    override fun createEventLoop(config: EventLoopConfig): EventLoop =
        AppKitEventLoop(pointerNative, gamepadFactory = AppKitKffiGamepadFactory(isMacOs13OrLater))

    private companion object {
        val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.WINDOW_CHROME,
            Capability.WINDOW_POSITION,
            Capability.DECORATIONS,
            Capability.DISPLAY_TOPOLOGY,
            Capability.KEYBOARD,
            Capability.POINTER,
            Capability.CURSOR_ICON,
            Capability.POINTER_LOCK,
        )
    }
}

/**
 * AppKit's event loop. At most one loop may be active in this process. Nested or concurrent
 * `runBlocking` calls are refused before AppKit launch. The outer `finally` releases ownership
 * after teardown, including exceptional unwind, so sequential loops may run afterward. Native
 * AppKit modal run loops are distinct and are not covered by this guard. The internal
 * `preStartHook` constructor seam runs on the loop thread after suspend-observer registration and
 * before `startAttempted`; production constructors pass a no-op, and it exists only to drive the
 * pre-start cleanup path deterministically in tests.
 *
 * [ControlFlow.Poll] drains pending events without blocking, [ControlFlow.WaitUntil] waits until its
 * deadline or the next event, and [ControlFlow.Wait] blocks until the next event. Pending exclusive
 * recovery bounds both waiting modes by the next retry deadline. [wakeUp] posts an
 * application-defined event and wakes the main CoreFoundation run loop, so it can interrupt either
 * waiting mode from a secondary thread. [close] requests termination but does not release the
 * active-loop guard; only the active `runBlocking` outer `finally` releases it. Every turn also
 * commits pending AppKit window transactions. Frame pacing stops at this boundary: the loop waits
 * and dispatches per the control flow and [WindowEvent.RedrawRequested] originates from
 * [Window.requestRedraw]; no display link, vsync or presentation callback exists here, and
 * `CAMetalLayer` presentation remains renderer-owned. The internal `gamepadFactory` constructor seam
 * injects the gamepad manager factory: production toolkits pass the macOS-13-gated kffi factory,
 * while the existing native scenario drivers pass [NoAppKitGamepadFactory] and keep their exact
 * previous behavior. The manager starts after AppKit launch and host creation and before `onStart`,
 * drains on the loop thread after pointer events, and closes its observations then session during
 * terminal cleanup before window teardown, so no gamepad callback can race the final window `Lost`
 * or `onExit`.
 */
public class AppKitEventLoop internal constructor(
    private val pointerNative: AppKitPointerNative,
    private val eventMask: NSEventMask,
    private val preStartHook: (AppKitSuspendController) -> Unit,
    private val gamepadFactory: AppKitGamepadFactory,
    private val logicalLayoutSource: AppKitLogicalLayoutSource,
) : EventLoop {
    internal constructor(
        pointerNative: AppKitPointerNative,
        eventMask: NSEventMask,
        preStartHook: (AppKitSuspendController) -> Unit,
        gamepadFactory: AppKitGamepadFactory,
    ) : this(
        pointerNative,
        eventMask,
        preStartHook,
        gamepadFactory,
        KffiAppKitLogicalLayoutSource,
    )

    internal constructor(pointerNative: AppKitPointerNative) : this(
        pointerNative,
        NSEventMask.NSEventMaskAny,
        {},
        NoAppKitGamepadFactory,
    )

    internal constructor(
        pointerNative: AppKitPointerNative,
        eventMask: NSEventMask,
    ) : this(pointerNative, eventMask, {}, NoAppKitGamepadFactory)

    internal constructor(
        pointerNative: AppKitPointerNative,
        gamepadFactory: AppKitGamepadFactory,
    ) : this(pointerNative, NSEventMask.NSEventMaskAny, {}, gamepadFactory)

    @Volatile
    private var closed: Boolean = false
    private val wakeUpRequested: AtomicBoolean = AtomicBoolean(false)

    @Volatile
    private var pump: AppKitEventPump? = null

    override fun runBlocking(application: Application) {
        check(!closed) { "this event loop has been closed" }
        check(DarwinProcess.isMainThread()) {
            "AppKit requires the process main thread; start the JVM with -XstartOnFirstThread"
        }
        AppKitActiveLoopGuard.acquire()
        try {
            AppKitApplication.ensureLaunched()
            val eventPump = AppKitEventPump()
            pump = eventPump
            val logicalKeys = AppKitLogicalKeyMapper(logicalLayoutSource)
            val host = AppKitHost(
                onWakeUp = ::wakeUp,
                pointerNative = pointerNative,
                logicalKey = logicalKeys::logicalKey,
            )
            var applicationDelegate: AppKitApplicationDelegate? = null
            var startAttempted = false
            var failure: Throwable? = null
            var suspendController: AppKitSuspendController? = null
            var suspendNotifications: AppKitSuspendNotifications? = null
            var gamepadManager: AppKitGamepadManager? = null

            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    val previous = failure
                    failure = if (previous == null) {
                        error
                    } else {
                        previous.addSuppressed(error)
                        previous
                    }
                }
            }

            try {
                // Post-launch and before onStart, so map-time edges are not missed. The hidden
                // cause is sampled once here; occlusion starts false and its reader is only
                // invoked when an occlusion notification arrives, never at registration.
                val nsApplication = NSApplication(NSApplication.sharedApplication())
                val controller = AppKitSuspendController(
                    initialHidden = nsApplication.isHidden(),
                    wakeUp = ::wakeUp,
                    readOcclusionRaw = { nsApplication.occlusionState().rawValue },
                )
                suspendController = controller
                suspendNotifications = AppKitSuspendNotifications(controller)
                // Test-only seam: invoked after observer registration and before delegate creation
                // and startAttempted, so the pre-start cleanup path can be driven deterministically.
                // Production constructors delegate with a no-op; the hook has no default argument,
                // which would synthesize a public ABI constructor.
                preStartHook(controller)
                applicationDelegate = AppKitApplicationDelegate(
                    nsApplication,
                    onTerminate = host::requestCloseFromApplication,
                )
                // Gamepads start after AppKit launch and host creation and before onStart, so the
                // initial snapshot is already visible there. The factory opens no native session
                // when the macOS 13+ gate fails; a native startup failure is fail-fast before
                // startAttempted, like the pre-start hook.
                val manager = gamepadFactory.create(onWakeUp = ::wakeUp)
                gamepadManager = manager
                host.gamepadSource = manager
                startAttempted = true
                application.onStart(host)
                while (!host.exitRequested && !closed) {
                    step(host, application, eventPump, controller, logicalKeys)
                }
            } catch (error: Throwable) {
                failure = error
            } finally {
                host.finish()
                // Close the suspend observers and controller first so window teardown cannot
                // enqueue occlusion edges; already-queued edges are preserved for the drain below.
                cleanup { suspendNotifications?.close() }
                cleanup { suspendController?.close() }
                // Gamepad observations then session close before window teardown, so no gamepad
                // callback can race the final window Lost or onExit; close drops pending events
                // without emitting synthetic disconnects.
                cleanup { gamepadManager?.close() }
                cleanup { host.closeAllWindows() }
                // Windows cannot request a logical key during or after their teardown.
                cleanup { logicalKeys.close() }
                // Final window and surface callbacks are delivered before onExit on every unwind
                // path, so onExit observes closed windows and current == null.
                cleanup { deliverPending(host, application) }
                // Deliver only actual pending suspend/resume edges before onExit — never a
                // synthetic RESUMED — and only when onStart was attempted.
                if (startAttempted) {
                    cleanup { suspendController?.let { drainSuspend(it, application, host) } }
                } else {
                    // Before start no edge may be delivered, but a failure recorded after observer
                    // registration must not be cleared without rethrow: propagate it failure-only
                    // through the same accumulator, preserving primary-then-suppressed ordering.
                    cleanup { suspendController?.rethrowFailure() }
                }
                // Defensive: nothing may stay queued once the loop is returning.
                cleanup { suspendController?.clear() }
                host.clearPending()
                if (startAttempted) cleanup { application.onExit(host) }
                cleanup { host.closeExclusiveRecoveries() }
                pump = null
                cleanup { applicationDelegate?.close() }
                cleanup { eventPump.close() }
                wakeUpRequested.set(false)
            }
            failure?.let { throw it }
        } finally {
            AppKitActiveLoopGuard.release()
        }
    }

    override fun wakeUp() {
        wakeUpRequested.set(true)
        pump?.wakeUp()
    }

    override fun close() {
        closed = true
        wakeUp()
    }

    private fun step(
        host: AppKitHost,
        application: Application,
        eventPump: AppKitEventPump,
        suspendController: AppKitSuspendController,
        logicalKeys: AppKitLogicalKeyMapper,
    ) {
        logicalKeys.beginTurn()
        host.retryExclusiveRecoveries()
        eventPump.pump(waitSeconds(host), eventMask)
        // A wake that races this reset still has its event queued, so the next pump cannot sleep
        // through it even when the flag was consumed here.
        wakeUpRequested.set(false)

        deliverPending(host, application)

        for (window in host.openWindows()) {
            for (event in window.pollEvents()) {
                application.onWindowEvent(window.id, event)
            }
            if (window.consumeRedrawRequest()) {
                application.onWindowEvent(window.id, WindowEvent.RedrawRequested)
            }
        }

        for (event in host.drainDeviceEvents()) {
            application.onDeviceEvent(event)
        }

        drainSuspend(suspendController, application, host)

        application.onAboutToWait(host)
    }

    /** Drains actual suspend/resume edges FIFO on the loop thread, after device events. */
    private fun drainSuspend(
        controller: AppKitSuspendController,
        application: Application,
        host: AppKitHost,
    ) {
        controller.drain { edge ->
            when (edge) {
                AppKitSuspendTransition.SUSPENDED -> application.onSuspended(host)
                AppKitSuspendTransition.RESUMED -> application.onResumed(host)
            }
        }
    }

    /**
     * Delivers every queued window event in FIFO order. Final cleanup also uses it so residual
     * Created events and final losses reach the application before onExit.
     */
    private fun deliverPending(host: AppKitHost, application: Application) {
        while (host.hasPending()) {
            val pending = host.removeFirstPending()
            application.onWindowEvent(pending.first, pending.second)
        }
    }

    private fun waitSeconds(host: AppKitHost): Double {
        val flow = host.controlFlow
        val remaining = if (flow is ControlFlow.WaitUntil) {
            flow.deadline - host.now()
        } else {
            Duration.ZERO
        }
        val recoveryRemaining = host.exclusiveRecoveryRemainingNanos?.nanoseconds
        return appKitPumpWaitSeconds(
            flow = flow,
            wakeUpRequested = wakeUpRequested.get(),
            remainingUntilDeadline = remaining,
            recoveryRemaining = recoveryRemaining,
        )
    }
}

/**
 * Computes the next native pump wait. Pending exclusive recovery bounds `Wait` and `WaitUntil`
 * by the remaining time to its next retry so a due release cannot sleep through that retry.
 */
internal fun appKitPumpWaitSeconds(
    flow: ControlFlow,
    wakeUpRequested: Boolean,
    remainingUntilDeadline: Duration,
    recoveryRemaining: Duration?,
): Double {
    val recoveryBoundSeconds = recoveryRemaining?.toDouble(DurationUnit.SECONDS)
        ?: Double.POSITIVE_INFINITY
    return when (flow) {
        ControlFlow.Poll -> 0.0
        ControlFlow.Wait -> when {
            wakeUpRequested -> 0.0
            recoveryRemaining != null -> recoveryBoundSeconds
            else -> -1.0
        }
        is ControlFlow.WaitUntil -> {
            if (remainingUntilDeadline <= Duration.ZERO) {
                0.0
            } else {
                minOf(remainingUntilDeadline.toDouble(DurationUnit.SECONDS), recoveryBoundSeconds)
            }
        }
    }
}

/**
 * Launches the shared application once per process, as AppKit requires before any window exists.
 * `launched` is a one-way application-launch flag, not an active-event-loop guard.
 */
internal object AppKitApplication {
    private var launched: Boolean = false

    fun ensureLaunched() {
        if (launched) return
        autoreleasePool {
            // An unbundled JVM must become a foreground process before AppKit initializes. Activating
            // after sharedApplication is too late: the window can be visible without ever becoming key.
            val transformation = AppKitProcessActivation.transformCurrentProcessToForeground()
            check(transformation.isSuccess) {
                "TransformProcessType failed with OSStatus ${transformation.status}"
            }
            val running = NSRunningApplication(NSRunningApplication.currentApplication())
            check(running.ptr.address() != 0L) {
                "NSRunningApplication.currentApplication returned nil before NSApplication launch"
            }
            check(
                running.activateWithOptions(
                    NSApplicationActivationOptions.NSApplicationActivateAllWindows,
                ),
            ) { "NSRunningApplication.activateWithOptions failed before NSApplication launch" }

            val application = NSApplication(NSApplication.sharedApplication())
            application.setActivationPolicy(
                NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular,
            )
            application.finishLaunching()
        }
        launched = true
    }
}

internal class AppKitHost(
    private val onWakeUp: () -> Unit,
    pointerNative: AppKitPointerNative,
    private val logicalKey: AppKitLogicalKey = { _, _ -> null },
) : ApplicationHost {
    override var controlFlow: ControlFlow = ControlFlow.Wait

    /**
     * Installed by the event loop after AppKit launch and before `onStart`; null when the macOS 13+
     * gate opened no native gamepad factory. Internal so host wiring stays unit-testable; it is not
     * part of the public ABI.
     */
    internal var gamepadSource: AppKitGamepadManager? = null

    private val windows: MutableList<AppKitWindow> = mutableListOf()
    private val readScreens: () -> List<ScreenReading> = AppKitScreens::read
    private val modeSource: AppKitDisplayModeSource = AppKitCoreGraphicsDisplayModeSource
    private val topology: AppKitDisplays = AppKitDisplays(
        modeSource = modeSource,
        read = readScreens,
    )
    private val exclusiveServices: AppKitExclusiveServices = AppKitExclusiveServices(
        targets = AppKitExclusiveDisplayResolver(
            displays = topology,
            modeSource = modeSource,
            readScreens = readScreens,
        ),
        windowLeases = AppKitKffiExclusiveLeaseFactory,
        displayLeases = AppKitKffiExclusiveLeaseFactory,
        recoveries = AppKitExclusiveRecoveryRegistry { System.nanoTime() },
    )
    private val pointerLocks = AppKitPointerLockManager(
        native = pointerNative,
        onQueue = onWakeUp,
    )
    private val pending: ArrayDeque<Pair<WindowId, WindowEvent>> = ArrayDeque()
    private val originNanos: Long = System.nanoTime()
    private var nextWindowId: Long = 1L
    private var exitRequestedFlag: Boolean = false

    val exitRequested: Boolean get() = exitRequestedFlag

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> {
        if (exitRequestedFlag) return exiting()
        if (!DarwinProcess.isMainThread()) return wrongThread()
        val id = WindowId(nextWindowId++)
        val created = AppKitWindow.create(
            id,
            attributes,
            pointerLocks,
            exclusiveServices,
            onCommandQ = ::requestCloseFromApplication,
            onWakeUp = onWakeUp,
            logicalKey = logicalKey,
        )
        if (created is RequestResult.Failure) return created
        val window = (created as RequestResult.Success).value
        windows.add(window)
        pending.addLast(id to window.createdEvent())
        // Arm the loss only now that Created is queued: a creation that failed earlier keeps
        // the no-op callback, so it emits no orphan Lost and no cleanup wake. The armed closure
        // enqueues Lost under the same id and wakes the loop so Wait cannot sleep through it.
        window.onSurfaceLost = {
            pending.addLast(id to WindowEvent.Surface(SurfaceEvent.Lost))
            onWakeUp()
        }
        onWakeUp()
        return created
    }

    override fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes,
    ): RequestResult<Window> {
        if (exitRequestedFlag) return exiting()
        if (!DarwinProcess.isMainThread()) return wrongThread()
        return RequestResult.Failure(
            RequestError.Unsupported("adopting a host NSView is not implemented by this backend yet"),
        )
    }

    override fun windows(): List<Window> = openWindows()

    override fun window(id: WindowId): Window? = openWindows().firstOrNull { it.id == id }

    override fun displays(): DisplayTopology = topology

    override fun gamepads(): GamepadSource? = gamepadSource

    override fun wakeUp() {
        onWakeUp()
    }

    override fun exit() {
        exitRequestedFlag = true
    }

    fun finish() {
        exitRequestedFlag = true
    }

    /** Remaining time to the next exclusive retry, used to bound the pump. Main-thread only. */
    val exclusiveRecoveryRemainingNanos: Long?
        get() {
            check(DarwinProcess.isMainThread()) { "exclusive recovery requires the AppKit main thread" }
            return exclusiveServices.recoveries.remainingUntilNextAttemptNanos()
        }

    /** Retries due leases on the AppKit main thread; the registry alone paces retry attempts. */
    fun retryExclusiveRecoveries() {
        check(DarwinProcess.isMainThread()) { "exclusive recovery requires the AppKit main thread" }
        // Retryable outcomes stay owned by the registry. Explicit requests and terminal close
        // surface unresolved failures rather than turning a transient retry into a loop failure.
        exclusiveServices.recoveries.retry()
    }

    /**
     * Performs terminal event-loop cleanup on the AppKit main thread. Each controller transfers an
     * orphaned display lease to the registry once, in `AppKitWindow.close`; this pass never adds a
     * lease again. Expected kffi `release()` failures arrive in the report rather than as exceptions.
     */
    fun closeExclusiveRecoveries() {
        check(DarwinProcess.isMainThread()) { "exclusive recovery requires the AppKit main thread" }
        val report = exclusiveServices.recoveries.close()
        if (report.failures.isEmpty() && report.pendingCount == 0) return
        val detail = (listOf("pendingCount=${report.pendingCount}") + report.failures)
            .joinToString("; ")
        throw IllegalStateException("exclusive display recovery close failed: $detail")
    }

    fun openWindows(): List<AppKitWindow> {
        windows.removeAll { it.isClosed }
        return windows.toList()
    }

    fun closeAllWindows() {
        val remaining = windows.toList()
        windows.clear()
        var failure: Throwable? = null
        for (window in remaining) {
            if (window.isClosed) continue
            try {
                window.close()
            } catch (error: Throwable) {
                val previous = failure
                failure = if (previous == null) {
                    error
                } else {
                    previous.addSuppressed(error)
                    previous
                }
            }
        }
        try {
            pointerLocks.close()
        } catch (error: Throwable) {
            val previous = failure
            failure = if (previous == null) {
                error
            } else {
                previous.addSuppressed(error)
                previous
            }
        }
        failure?.let { throw it }
    }

    fun drainDeviceEvents(): List<DeviceEvent> = drainAppKitDeviceEvents(pointerLocks, gamepadSource)

    fun requestCloseFromApplication() {
        openWindows().forEach { window -> window.requestClose() }
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    fun removeFirstPending(): Pair<WindowId, WindowEvent> = pending.removeFirst()

    /** Defensive drop of anything still queued after final delivery; nothing may dispatch later. */
    fun clearPending() {
        pending.clear()
    }

    private fun exiting(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))

    private fun wrongThread(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid(WINDOW_REQUEST_WRONG_THREAD))
}

/**
 * The device-event drain composition: pointer events first, then gamepad events, preserving each
 * source's own FIFO order. Extracted so the ordering is unit-testable without a native tap.
 */
internal fun drainAppKitDeviceEvents(
    pointerLocks: AppKitPointerLockManager,
    gamepadSource: AppKitGamepadManager?,
): List<DeviceEvent> = pointerLocks.drain() + gamepadSource?.drain().orEmpty()
