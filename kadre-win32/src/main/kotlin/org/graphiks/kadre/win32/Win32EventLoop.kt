package org.graphiks.kadre.win32

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import org.graphiks.kadre.Application
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kffi.win32.managed.Win32ControlWindow
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32DpiContext
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceEvent
import org.graphiks.kffi.win32.managed.Win32DisplayNotification
import org.graphiks.kffi.win32.managed.Win32XInputMonitor

/** Owner-thread event loop for the Win32 runtime. */
internal class Win32EventLoop(
    private val ownerThread: Thread,
    private val gamepadMonitorOpener: Win32GamepadMonitorOpener = { onFailure, onEvent ->
        Win32XInputMonitor.open(onFailure = onFailure, onEvent = onEvent)
    },
    private val displayTrackerFactory: () -> Win32DisplayTracker = { Win32DisplayTracker() },
    private val exclusiveRecoveries: Win32ExclusiveRecoveryRegistry =
        Win32ExclusiveRecoveryRegistry { System.nanoTime() },
    private val exclusiveServicesFactory: Win32ExclusiveServicesFactory =
        Win32ExclusiveServicesFactory(::win32KffiExclusiveServices),
    private val suspendWindowSampler: (Long) -> Win32SuspendWindowSample =
        ::readWin32SuspendWindowSample,
    private val openDisplayNotifications: (
        (Win32DisplayNotification, Win32DisplayDeviceEvent?) -> Unit
    ) -> Win32DisplayNotificationSource = { onNotification ->
        Win32DisplayNotificationSource.open(onNotification)
    },
) : EventLoop {
    private val closed = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val wakeUpRequested = AtomicBoolean(false)

    @Volatile
    private var pump: Win32MessagePump? = null

    override fun runBlocking(application: Application) {
        check(Thread.currentThread() === ownerThread) {
            "a Win32 event loop must run on the thread that created it"
        }
        check(!closed.get()) { "this event loop has been closed" }
        check(running.compareAndSet(false, true)) { "this event loop is already running" }

        val displayTracker = displayTrackerFactory()
        val host = Win32Host(
            displayTracker = displayTracker,
            onWakeUp = ::wakeUp,
            exclusiveRecoveries = exclusiveRecoveries,
            exclusiveServicesFactory = exclusiveServicesFactory,
            suspendWindowSampler = suspendWindowSampler,
        )
        var messagePump: Win32MessagePump? = null
        var textRuntime: Win32TextRuntime? = null
        var displayNotifications: Win32DisplayNotificationSource? = null
        var started = false
        var dpiContextToRestore: Win32DpiContext? = null
        var failure: Throwable? = null
        try {
            check(Win32ControlWindow.isSupported()) {
                "Win32 event loops require Windows; this platform is unsupported"
            }
            val originalDpiContext = Win32DpiAwareness.currentThreadContext()
            if (!Win32DpiAwareness.areEqual(
                    originalDpiContext,
                    Win32DpiAwareness.PER_MONITOR_AWARE_V2,
                )
            ) {
                dpiContextToRestore = originalDpiContext
                Win32DpiAwareness.setThreadContext(Win32DpiAwareness.PER_MONITOR_AWARE_V2)
                check(
                    Win32DpiAwareness.areEqual(
                        Win32DpiAwareness.PER_MONITOR_AWARE_V2,
                        Win32DpiAwareness.currentThreadContext(),
                    ),
                ) { "the Win32 per-monitor DPI context could not be established" }
            }
            val createdTextRuntime = Win32TextRuntime.open(onWakeUp = ::wakeUp)
            textRuntime = createdTextRuntime
            host.textRuntime = createdTextRuntime
            val createdPump = Win32MessagePump.open(
                ownerThread = ownerThread,
                onMessage = { message ->
                    if (message.message == Win32ControlWindow.COMMAND_MESSAGE) {
                        // Wake commands are queued instead of being dispatched to Application from
                        // inside the WNDPROC upcall.
                        host.enqueue(Win32HostCommand.Wake)
                    }
                },
                beforeTranslate = host::beforeTranslate,
            )
            messagePump = createdPump
            pump = createdPump
            val createdDisplayNotifications = openDisplayNotifications { _, deviceEvent ->
                host.enqueueDisplayRefresh(deviceEvent)
                createdPump.wakeUp()
            }
            displayNotifications = createdDisplayNotifications
            host.openDisplays()
            host.openGamepads(
                opener = gamepadMonitorOpener,
                isCancelled = { closed.get() },
            )
            if (!closed.get()) {
                createdDisplayNotifications.rethrowFailure()

                application.onStart(host)
                started = true
                host.startSuspend()
                while (!host.exitRequested && !closed.get()) {
                    host.retryExclusiveRecoveries()
                    val timeoutMillis = if (wakeUpRequested.getAndSet(false)) {
                        0
                    } else {
                        win32TimeoutMillis(
                            host.controlFlow,
                            host.now(),
                            host.exclusiveRecoveryRemainingNanos,
                        )
                    }
                    val result = createdPump.poll(timeoutMillis)
                    // A secondary-thread close wins over any queued application callback.
                    if (closed.get()) break
                    createdTextRuntime.rethrowFailure()
                    createdDisplayNotifications.rethrowFailure()
                    host.rethrowGamepadFailure()
                    if (result == Win32PumpResult.QUIT) host.exit()
                    host.dispatchPending(application, isCancelled = { closed.get() })
                    if (host.exitRequested || closed.get()) break
                    host.drainSuspend(application, isCancelled = { closed.get() })
                    if (host.exitRequested || closed.get()) break
                    application.onAboutToWait(host)
                }
            }
        } catch (error: Throwable) {
            // A secondary-thread close wins over startup and callback failures. An already recorded
            // suspend failure stays primary over a callback failure and is taken only once.
            if (!closed.get()) {
                val recorded = host.takeSuspendFailure()
                failure = when {
                    recorded == null -> error
                    recorded === error -> error
                    else -> {
                        recorded.addSuppressed(error)
                        recorded
                    }
                }
            }
        } finally {
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    val previous = failure
                    failure = if (previous == null) {
                        error
                    } else {
                        if (previous !== error) previous.addSuppressed(error)
                        previous
                    }
                }
            }
            if (started) {
                cleanup { host.finish(application) }
                cleanup { application.onExit(host) }
            } else {
                cleanup { host.finish(null) }
            }
            cleanup { host.closeExclusiveRecoveries() }
            cleanup { host.clearQueue() }
            cleanup { displayNotifications?.close() }
            cleanup { textRuntime?.close() }
            cleanup { messagePump?.close() }
            cleanup {
                pump = null
                displayNotifications = null
                running.set(false)
                wakeUpRequested.set(false)
                val originalDpiContext = dpiContextToRestore
                if (originalDpiContext != null) {
                    Win32DpiAwareness.setThreadContext(originalDpiContext)
                    check(
                        Win32DpiAwareness.areEqual(
                            originalDpiContext,
                            Win32DpiAwareness.currentThreadContext(),
                        ),
                    ) { "the caller DPI context could not be restored" }
                }
            }
        }
        failure?.let { throw it }
    }

    override fun wakeUp() {
        if (!closed.get()) signalWake()
    }

    /** Close is idempotent and wakes a loop blocked on another thread. */
    override fun close() {
        if (closed.compareAndSet(false, true)) signalWake()
    }

    private fun signalWake() {
        wakeUpRequested.set(true)
        // An owner-thread caller cannot be blocked in the native wait at the same time. Avoid
        // leaving an unnecessary posted message behind; a secondary thread must post to wake it.
        if (Thread.currentThread() !== ownerThread) pump?.wakeUp()
    }
}

/** Translate the portable control flow and next recovery retry into the Win32 wait timeout. */
internal fun win32TimeoutMillis(
    flow: ControlFlow,
    now: Duration,
    recoveryRemainingNanos: Long? = null,
): Int {
    val recoveryMillis = recoveryRemainingNanos?.let(::win32RecoveryTimeoutMillis)
    return when (flow) {
        ControlFlow.Poll -> 0
        ControlFlow.Wait -> recoveryMillis ?: -1
        is ControlFlow.WaitUntil -> {
            val remaining = flow.deadline - now
            val deadlineMillis = if (remaining <= Duration.ZERO) {
                0
            } else {
                // Round a positive sub-millisecond remainder up: rounding it down would spin.
                remaining.inWholeMilliseconds
                    .coerceAtLeast(1L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            }
            if (recoveryMillis == null) deadlineMillis else minOf(deadlineMillis, recoveryMillis)
        }
    }
}

private fun win32RecoveryTimeoutMillis(remainingNanos: Long): Int = when {
    remainingNanos <= 0L -> 0
    remainingNanos < 1_000_000L -> 1
    else -> (remainingNanos / 1_000_000L)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}
