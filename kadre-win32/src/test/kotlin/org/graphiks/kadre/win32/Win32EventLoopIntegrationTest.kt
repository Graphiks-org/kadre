package org.graphiks.kadre.win32

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32DpiContext
import org.junit.jupiter.api.Assumptions.assumeTrue

class Win32EventLoopIntegrationTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun pollCallbacksStayOnTheOwnerThreadAndCloseIsIdempotent() {
        val callbacks = onLoopThread { loop ->
            val owner = Thread.currentThread()
            val events = mutableListOf<String>()
            loop.runBlocking(
                object : Application {
                    override fun onStart(host: ApplicationHost) {
                        check(Thread.currentThread() === owner)
                        events += "start"
                        host.controlFlow = ControlFlow.Poll
                    }

                    override fun onAboutToWait(host: ApplicationHost) {
                        check(Thread.currentThread() === owner)
                        events += "wait"
                        if (events.count { it == "wait" } == 3) host.exit()
                    }

                    override fun onExit(host: ApplicationHost) {
                        check(Thread.currentThread() === owner)
                        events += "exit"
                    }
                },
            )
            loop.close()
            loop.close()
            events
        }
        assertEquals(listOf("start", "wait", "wait", "wait", "exit"), callbacks)
    }

    @Test
    fun crossThreadWakeReleasesWaitAndRunsCallbacksOnTheOwnerThread() {
        val wakeFinished = AtomicBoolean(false)
        val wakeFailure = AtomicReference<Throwable?>()
        val wakeThread = AtomicReference<Thread>()
        val result = onLoopThread { loop ->
            val owner = Thread.currentThread()
            val startedAt = System.nanoTime()
            var callbacks = 0
            loop.runBlocking(
                object : Application {
                    override fun onStart(host: ApplicationHost) {
                        host.controlFlow = ControlFlow.Wait
                        wakeThread.set(
                            Thread {
                                try {
                                    Thread.sleep(150L)
                                    // Set the observable flag before posting. If an unrelated
                    // native message wins the race, the following post still wakes the loop.
                                    wakeFinished.set(true)
                                    loop.wakeUp()
                                } catch (failure: Throwable) {
                                    wakeFailure.set(failure)
                                }
                            }.apply {
                                name = "kadre-win32-wake-test"
                                isDaemon = true
                                start()
                            },
                        )
                    }

                    override fun onAboutToWait(host: ApplicationHost) {
                        check(Thread.currentThread() === owner)
                        callbacks++
                        if (wakeFinished.get()) host.exit()
                    }
                },
            )
            wakeThread.get()?.join(1_000L)
            callbacks to (System.nanoTime() - startedAt) / 1_000_000L
        }
        assertEquals(null, wakeFailure.get())
        assertTrue(wakeFinished.get())
        assertTrue(result.first >= 1)
        assertTrue(result.second >= 100L, "wait returned before the cross-thread wake: ${result.second}ms")
    }

    @Test
    fun waitUntilHonoursItsDeadlineWithoutBusyLooping() {
        val startedAt = System.nanoTime()
        var callbacks = 0
        onLoopThread { loop ->
            loop.runBlocking(
                object : Application {
                    private var deadline: Duration = Duration.ZERO

                    override fun onStart(host: ApplicationHost) {
                        deadline = host.now() + 200.milliseconds
                        host.controlFlow = ControlFlow.WaitUntil(deadline)
                    }

                    override fun onAboutToWait(host: ApplicationHost) {
                        callbacks++
                        if (host.now() >= deadline) host.exit()
                    }
                },
            )
        }
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
        assertTrue(callbacks >= 1)
        assertTrue(elapsedMillis >= 150L, "WaitUntil returned too early: ${elapsedMillis}ms")
        assertTrue(callbacks <= 10, "WaitUntil appears to busy-loop: $callbacks callbacks")
    }

    @Test
    fun crossThreadExitReleasesWaitAndStillDeliversOnExit() {
        val exitThread = AtomicReference<Thread>()
        val exitFailure = AtomicReference<Throwable?>()
        val exitCalls = AtomicBoolean(false)
        onLoopThread { loop ->
            loop.runBlocking(
                object : Application {
                    override fun onStart(host: ApplicationHost) {
                        host.controlFlow = ControlFlow.Wait
                        exitThread.set(
                            Thread {
                                try {
                                    Thread.sleep(150L)
                                    host.exit()
                                } catch (failure: Throwable) {
                                    exitFailure.set(failure)
                                }
                            }.apply {
                                name = "kadre-win32-exit-test"
                                isDaemon = true
                                start()
                            },
                        )
                    }

                    override fun onExit(host: ApplicationHost) {
                        exitCalls.set(true)
                    }
                },
            )
            exitThread.get()?.join(1_000L)
        }
        assertEquals(null, exitFailure.get())
        assertTrue(exitCalls.get())
    }

    @Test
    fun crossThreadCloseReleasesWaitAndStillDeliversOnExit() {
        val closeThread = AtomicReference<Thread>()
        val closeFailure = AtomicReference<Throwable?>()
        val exitCalls = AtomicBoolean(false)
        onLoopThread { loop ->
            loop.runBlocking(
                object : Application {
                    override fun onStart(host: ApplicationHost) {
                        host.controlFlow = ControlFlow.Wait
                        closeThread.set(
                            Thread {
                                try {
                                    Thread.sleep(150L)
                                    loop.close()
                                } catch (failure: Throwable) {
                                    closeFailure.set(failure)
                                }
                            }.apply {
                                name = "kadre-win32-close-test"
                                isDaemon = true
                                start()
                            },
                        )
                    }

                    override fun onExit(host: ApplicationHost) {
                        exitCalls.set(true)
                    }
                },
            )
            closeThread.get()?.join(1_000L)
        }
        assertEquals(null, closeFailure.get())
        assertTrue(exitCalls.get())
    }

    @Test
    fun perMonitorContextIsScopedToTheLoopAndCallerContextIsRestored() {
        onLoopThread { loop ->
            val callerContext = Win32DpiAwareness.currentThreadContext()
            val previousContext = Win32DpiContext(-3L)
            Win32DpiAwareness.setThreadContext(previousContext)
            try {
                var callbackContext: Win32DpiContext? = null
                loop.runBlocking(
                    object : Application {
                        override fun onStart(host: ApplicationHost) {
                            callbackContext = Win32DpiAwareness.currentThreadContext()
                            host.exit()
                        }
                    },
                )
                check(
                    Win32DpiAwareness.areEqual(
                        Win32DpiAwareness.PER_MONITOR_AWARE_V2,
                        checkNotNull(callbackContext),
                    ),
                ) { "the loop did not establish per-monitor v2" }
                check(
                    Win32DpiAwareness.areEqual(
                        previousContext,
                        Win32DpiAwareness.currentThreadContext(),
                    ),
                ) { "the loop did not restore its caller context" }
            } finally {
                Win32DpiAwareness.setThreadContext(callerContext)
            }
        }
    }

    /** Run on a daemon owner thread and bound every native scenario with a watchdog. */
    private fun <T> onLoopThread(block: (EventLoop) -> T): T {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "kadre-win32-loop-test").apply { isDaemon = true }
        }
        val loopReference = AtomicReference<EventLoop>()
        val future = executor.submit(
            Callable {
                val loop = Win32Toolkit().createEventLoop(EventLoopConfig())
                loopReference.set(loop)
                block(loop)
            },
        )
        try {
            return future.get(8L, TimeUnit.SECONDS)
        } finally {
            // close() is deliberately called from this secondary thread: it must wake a loop
            // stuck in MsgWaitForMultipleObjectsEx before the executor is torn down.
            loopReference.get()?.close()
            future.cancel(true)
            executor.shutdownNow()
        }
    }
}
