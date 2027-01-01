package org.graphiks.kadre.win32

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceChange
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceEvent

/**
 * Application host for the Win32 message loop.
 *
 * Native producers only enqueue commands. [dispatchPending] is called by the owner thread after
 * the native pump returns, so application callbacks never run inside a WNDPROC upcall. Window,
 * device and wake commands share this queue. A final surface loss remains deliverable after the
 * window is closed; every other event for that window is discarded.
 */
internal class Win32Host(
    internal val displayTracker: Win32DisplayTracker = Win32DisplayTracker(),
    private val exclusiveRecoveries: Win32ExclusiveRecoveryRegistry =
        Win32ExclusiveRecoveryRegistry { System.nanoTime() },
    private val exclusiveServicesFactory: Win32ExclusiveServicesFactory =
        Win32ExclusiveServicesFactory(::win32KffiExclusiveServices),
    private val suspendWindowSampler: (Long) -> Win32SuspendWindowSample =
        ::readWin32SuspendWindowSample,
    private val onWakeUp: () -> Unit,
) : ApplicationHost {
    private val suspendController = Win32SuspendController(onWakeUp)

    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val ownerThread: Thread = Thread.currentThread()
    private val originNanos: Long = System.nanoTime()
    private val pending: ArrayDeque<Win32HostCommand> = ArrayDeque()
    private val windowRegistry: MutableList<Win32Window> = mutableListOf()
    private val pointerLocks = Win32PointerLockManager()
    private var gamepadManager: Win32GamepadManager? = null
    internal var textRuntime: Win32TextRuntime? = null
    private var nextWindowId: Long = 1L
    private var finished: Boolean = false

    @Volatile
    var exitRequested: Boolean = false
        private set

    @Volatile
    private var acceptingRequests: Boolean = true

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> {
        check(Thread.currentThread() === ownerThread) {
            "Win32 windows must be created on the event loop thread"
        }
        if (exitRequested || finished || !acceptingRequests) {
            return RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
        }
        val exclusiveServices = exclusiveServicesFactory.create(
            displayTracker,
            exclusiveRecoveries,
        )
        val created = Win32Window.create(
            id = WindowId(nextWindowId++),
            attributes = attributes,
            deliver = ::enqueueWindow,
            wakeUp = onWakeUp,
            pointerLocks = pointerLocks,
            textRuntime = textRuntime,
            exclusiveServices = exclusiveServices,
            onSuspendWindowsChanged = ::refreshSuspend,
        )
        when (created) {
            is RequestResult.Failure -> return created
            is RequestResult.Success -> {
                val window = created.value
                windowRegistry += window
                try {
                    window.start()
                } catch (failure: Throwable) {
                    windowRegistry -= window
                    window.close()
                    throw failure
                }
                refreshSuspend()
                return created
            }
        }
    }

    override fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes,
    ): RequestResult<Window> =
        windowCreationFailure("adopting an existing Win32 surface is not implemented")

    override fun windows(): List<Window> = windowRegistry.filterNot(Win32Window::isClosed)

    override fun window(id: WindowId): Window? =
        windowRegistry.firstOrNull { window -> window.id == id && !window.isClosed }

    override fun displays(): DisplayTopology = displayTracker.topology()

    /** Publishes the initial display baseline before application startup. */
    internal fun openDisplays() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 displays must be opened on the event loop thread"
        }
        displayTracker.initialize()
    }

    /** Takes the post-`onStart` visibility/cloaking baseline on the owner thread. */
    internal fun startSuspend() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 suspend must start on the event loop thread"
        }
        suspendController.start(sampleVisibleUncloakedWindow())
    }

    /**
     * Refreshes the aggregate after a visibility, cloaking, creation, or close notification.
     * Sampling failures are recorded for the loop-thread drain instead of crossing a WNDPROC upcall.
     */
    internal fun refreshSuspend() {
        if (finished || !suspendController.isStarted) return
        val hasVisibleUncloakedWindow = try {
            sampleVisibleUncloakedWindow()
        } catch (error: Throwable) {
            suspendController.recordFailureAndWake(error)
            return
        }
        suspendController.refresh(hasVisibleUncloakedWindow)
    }

    /** Delivers actual suspend/resume edges after window and device callbacks. */
    internal fun drainSuspend(
        application: Application,
        includeExiting: Boolean = false,
        isCancelled: () -> Boolean = { false },
        captureFailure: (Throwable) -> Unit = { throw it },
    ) {
        check(Thread.currentThread() === ownerThread) {
            "Win32 suspend callbacks must run on the event loop thread"
        }
        suspendController.drain(
            deliver = { edge ->
                try {
                    when (edge) {
                        Win32SuspendTransition.SUSPENDED -> application.onSuspended(this)
                        Win32SuspendTransition.RESUMED -> application.onResumed(this)
                    }
                } catch (error: Throwable) {
                    if (includeExiting) captureFailure(error) else throw error
                }
            },
            isCancelled = { !includeExiting && (exitRequested || isCancelled()) },
        )
    }

    /** Takes a recorded suspend failure once for primary-failure arbitration. */
    internal fun takeSuspendFailure(): Throwable? = suspendController.takeFailure()

    /** Power and focus are deliberately excluded; only HWND visibility and DWM cloaking count. */
    private fun sampleVisibleUncloakedWindow(): Boolean = win32HasVisibleUncloakedWindow(
        windowRegistry.asSequence()
            .filterNot { window -> window.isClosed }
            .map { window -> suspendWindowSampler(window.hwnd) },
    )

    /** Resolves a published portable identity for read-only native display operations. */
    internal fun currentDisplaySample(monitor: Monitor): Win32DisplaySample? =
        displayTracker.currentSample(monitor)

    override fun gamepads(): GamepadSource? = gamepadManager

    /** Opens XInput before `onStart`; the manager waits for its initial detached snapshot. */
    internal fun openGamepads(
        opener: Win32GamepadMonitorOpener,
        isCancelled: () -> Boolean,
    ) {
        check(Thread.currentThread() === ownerThread) {
            "Win32 gamepads must be opened on the event loop thread"
        }
        check(!finished && gamepadManager == null) { "Win32 gamepads are already open or closed" }
        gamepadManager = Win32GamepadManager(
            opener = opener,
            onWakeUp = onWakeUp,
            isLoopThread = { Thread.currentThread() === ownerThread },
            isCancelled = isCancelled,
        )
    }

    internal fun rethrowGamepadFailure() {
        gamepadManager?.rethrowFailure()
    }

    /** Remaining time to the next exclusive retry, used to bound the native wait. */
    internal val exclusiveRecoveryRemainingNanos: Long?
        get() {
            check(Thread.currentThread() === ownerThread) {
                "Win32 exclusive recovery requires the event loop thread"
            }
            return exclusiveRecoveries.remainingUntilNextAttemptNanos()
        }

    /** Retries due leases on the owner thread; transient reports remain owned by the registry. */
    internal fun retryExclusiveRecoveries() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 exclusive recovery requires the event loop thread"
        }
        exclusiveRecoveries.retry()
    }

    /** Attempts every remaining owner once and reports unresolved terminal cleanup. */
    internal fun closeExclusiveRecoveries() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 exclusive recovery requires the event loop thread"
        }
        val report = exclusiveRecoveries.close()
        if (report.failures.isEmpty() && report.pendingCount == 0) return
        val detail = (listOf("pendingCount=${report.pendingCount}") + report.failures)
            .joinToString("; ")
        throw IllegalStateException("exclusive display recovery close failed: $detail")
    }

    override fun wakeUp() {
        onWakeUp()
    }

    /** Thread-safe so an owner command can release a loop blocked in a native wait. */
    override fun exit() {
        exitRequested = true
        onWakeUp()
    }

    /** Reads a key packet and offers it to TSF before TranslateMessage, then routes it by HWND. */
    internal fun beforeTranslate(message: Win32NativeMessage): Boolean {
        if (!isWin32KeyMessage(message.message)) return false
        val window = windowRegistry.firstOrNull {
            !it.isClosed && it.hwnd == message.hwnd
        } ?: return false
        return window.onKeyboardMessage(message)
    }

    internal fun enqueue(command: Win32HostCommand) {
        if (acceptingRequests) pending.addLast(command)
    }

    private fun enqueueWindow(window: Win32Window, event: WindowEvent) {
        enqueue(Win32HostCommand.Window(window, event))
    }

    /**
     * Records a detached display notification; sampling and delivery stay on the loop thread.
     * A removal retires its presence immediately so an earlier queued callback cannot resolve it.
     */
    internal fun enqueueDisplayRefresh(deviceEvent: Win32DisplayDeviceEvent? = null) {
        if (finished) return
        if (deviceEvent?.change == Win32DisplayDeviceChange.REMOVAL) {
            displayTracker.retire(deviceEvent.identity)
        }
        enqueue(Win32HostCommand.DisplayRefresh(deviceEvent))
    }

    /**
     * Drains on the loop thread, rechecking cancellation between commands during normal delivery.
     * Terminal delivery can capture each failure and continue until the command queue is quiet.
     */
    internal fun dispatchPending(
        application: Application,
        includeExiting: Boolean = false,
        isCancelled: () -> Boolean = { false },
        captureFailure: (Throwable) -> Unit = { throw it },
    ) {
        if (includeExiting || (!exitRequested && !isCancelled())) {
            try {
                pointerLocks.drain().forEach { pending.addLast(Win32HostCommand.Device(it)) }
            } catch (error: Throwable) {
                if (includeExiting) captureFailure(error) else throw error
            }
            try {
                gamepadManager?.drain()?.forEach { pending.addLast(Win32HostCommand.Gamepad(it)) }
            } catch (error: Throwable) {
                if (includeExiting) captureFailure(error) else throw error
            }
        }
        while (pending.isNotEmpty() &&
            (includeExiting || (!exitRequested && !isCancelled()))
        ) {
            try {
                when (val command = pending.removeFirst()) {
                    Win32HostCommand.Wake -> Unit
                    is Win32HostCommand.Window -> {
                        val window = command.window
                        if (window.shouldDeliver(command.event)) {
                            window.markDelivered(command.event)
                            application.onWindowEvent(window.id, command.event)
                        }
                    }
                    is Win32HostCommand.DisplayRefresh -> {
                        val deviceEvents = mutableListOf(command.deviceEvent)
                        while (pending.firstOrNull() is Win32HostCommand.DisplayRefresh) {
                            val next = pending.removeFirst() as Win32HostCommand.DisplayRefresh
                            deviceEvents += next.deviceEvent
                        }
                        for (deviceEvent in deviceEvents) {
                            if (deviceEvent != null &&
                                deviceEvent.change == Win32DisplayDeviceChange.REMOVAL
                            ) {
                                displayTracker.retire(deviceEvent.identity)
                            }
                        }
                        val events = displayTracker.refresh()
                        for (event in events.asReversed()) {
                            pending.addFirst(Win32HostCommand.Display(event))
                        }
                    }
                    is Win32HostCommand.Display -> application.onDeviceEvent(command.event)
                    is Win32HostCommand.Device -> application.onDeviceEvent(command.event)
                    is Win32HostCommand.Gamepad -> application.onDeviceEvent(command.event)
                }
            } catch (error: Throwable) {
                if (includeExiting) captureFailure(error) else throw error
            }
        }
    }

    /** Closes input, then delivers final window losses and actual pending suspend edges. */
    internal fun finish(application: Application?) {
        if (finished) return
        suspendController.close()
        finished = true
        var failure: Throwable? = null

        fun capture(error: Throwable) {
            val previous = failure
            failure = if (previous == null) {
                error
            } else {
                if (previous !== error) previous.addSuppressed(error)
                previous
            }
        }

        takeSuspendFailure()?.let(::capture)
        try {
            closeDisplays()
        } catch (error: Throwable) {
            capture(error)
        }
        try {
            closeGamepads()
        } catch (error: Throwable) {
            capture(error)
        }
        for (window in windowRegistry.toList()) {
            try {
                window.close()
            } catch (error: Throwable) {
                capture(error)
            }
        }
        try {
            pointerLocks.close()
        } catch (error: Throwable) {
            capture(error)
        }
        acceptingRequests = false
        if (application != null) {
            try {
                dispatchPending(
                    application,
                    includeExiting = true,
                    captureFailure = ::capture,
                )
            } catch (error: Throwable) {
                capture(error)
            }
            try {
                drainSuspend(
                    application,
                    includeExiting = true,
                    captureFailure = ::capture,
                )
            } catch (error: Throwable) {
                capture(error)
            }
        }
        suspendController.clear()
        windowRegistry.clear()
        failure?.let { throw it }
    }

    private fun closeDisplays() {
        pending.removeAll { command ->
            command is Win32HostCommand.Display || command is Win32HostCommand.DisplayRefresh
        }
        displayTracker.close()
    }

    private fun closeGamepads() {
        pending.removeAll { command -> command is Win32HostCommand.Gamepad }
        val manager = gamepadManager ?: return
        try {
            manager.close()
        } finally {
            gamepadManager = null
        }
    }

    internal fun clearQueue() {
        pending.clear()
        suspendController.clear()
    }

    private fun windowCreationFailure(message: String): RequestResult<Window> {
        if (exitRequested || finished || !acceptingRequests) {
            return RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
        }
        return RequestResult.Failure(RequestError.Unsupported(message))
    }
}

internal sealed interface Win32HostCommand {
    data object Wake : Win32HostCommand
    data class DisplayRefresh(val deviceEvent: Win32DisplayDeviceEvent? = null) : Win32HostCommand
    data class Display(val event: DisplayEvent) : Win32HostCommand
    data class Window(val window: Win32Window, val event: WindowEvent) : Win32HostCommand
    data class Device(val event: DeviceEvent) : Win32HostCommand
    data class Gamepad(val event: DeviceEvent) : Win32HostCommand
}
