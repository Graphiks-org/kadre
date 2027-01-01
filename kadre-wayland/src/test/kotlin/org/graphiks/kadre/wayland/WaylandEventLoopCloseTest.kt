package org.graphiks.kadre.wayland

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.posix.PosixWakeup

/**
 * Hardcoded poll bits so the fake poller never touches the native `PollEventBits.posix()` default,
 * which would load the POSIX binding in a unit-test JVM. The fake display's `prepareRead()` returns
 * non-zero, so `poll()` is never actually invoked; only construction must stay native-free.
 */
private val FAKE_POLL_EVENTS = PollEventBits(
    input = 0x01,
    error = 0x08,
    hangup = 0x10,
    invalid = 0x20,
)

class WaylandEventLoopCloseTest {

    private class FakeHost : WaylandHostOps {
        override var controlFlow: ControlFlow = ControlFlow.Poll
        override var exitRequested: Boolean = false
        val closeQueue = WaylandCloseQueue()

        override fun now(): Duration = Duration.ZERO
        override fun createWindow(attributes: WindowAttributes): RequestResult<Window> =
            error("not used by this fake")
        override fun createWindow(target: ExternalSurface, attributes: WindowAttributes): RequestResult<Window> =
            error("not used by this fake")
        override fun windows(): List<Window> = emptyList()
        override fun window(id: WindowId): Window? = null
        override fun displays(): DisplayTopology? = null
        override fun gamepads(): GamepadSource? = null
        override fun wakeUp() {}
        override fun exit() { exitRequested = true }
        override fun install() {}
        override fun dispatchQueued(application: Application): Int = 0
        override fun dispatchRequests(application: Application): Int = 0
        override fun terminate(application: Application) { exitRequested = true }
        override fun clearQueue() {}
        override fun drainCloseCommands() = destroy(closeQueue.drain())
        override fun cutOffAndDestroyWindows() = destroy(closeQueue.cutOffAndSweep())

        private fun destroy(result: Pair<List<WaylandCloseCommand>, List<Throwable>>) {
            val failures = result.second.toMutableList()
            for (command in result.first) {
                try { command.destroyOnLoop() } catch (failure: Throwable) { failures += failure }
            }
            throwCombinedFailures(failures)
        }
    }

    private class FakeDisplay : WaylandDisplayOps {
        override val fileDescriptor: Int = 0
        override fun prepareRead(): Int = -1
        override fun readEvents(): Boolean = true
        override fun cancelRead() {}
        override fun dispatchPending(): Boolean = true
        override fun flush(): Int = 0
        override fun hasError(): Boolean = false
    }

    private class FakeWakeup : PosixWakeup {
        override val readFd: Int = 0
        override fun signal(): Boolean = true
        override fun drain(): Boolean = true
        override fun close() {}
    }

    private fun newLoop(host: FakeHost): WaylandEventLoop {
        val tracker = WaylandOutputTracker(
            bindOutput = { _, _ -> null },
            roundtrip = { true },
            reportFailure = {},
        )
        return WaylandEventLoop(
            FakeDisplay(),
            tracker,
            host,
            DisplayPoller(0, 0, {}, events = FAKE_POLL_EVENTS) { _, _, _ -> 0 },
            FakeWakeup(),
        )
    }

    @Test
    fun closeDestroysOnLoopBeforeOnExit() {
        val host = FakeHost()
        val loop = newLoop(host)
        val loopThread = Thread.currentThread()
        val destructionThreads = mutableListOf<Thread>()
        val destructionCount = AtomicInteger()
        val command = WaylandCloseCommand(WaylandWindowLifecycle()) {
            destructionThreads += Thread.currentThread()
            destructionCount.incrementAndGet()
        }
        host.closeQueue.register(command)
        assertEquals(CloseOffer.QUEUED, host.closeQueue.offer(command) {})
        var exitCalls = 0
        val application = object : Application {
            override fun onAboutToWait(host: ApplicationHost) { host.exit() }
            override fun onExit(host: ApplicationHost) {
                exitCalls++
                assertEquals(1, destructionCount.get())
            }
        }

        loop.runBlocking(application)
        assertEquals(listOf(loopThread), destructionThreads)
        assertEquals(1, exitCalls)
    }

    @Test
    fun exceptionalUnwindPreservesPrimaryAndSuppressesCleanup() {
        val fakeHost = FakeHost()
        val loop = newLoop(fakeHost)
        val cleanup = IllegalStateException("cleanup")
        val primary = IllegalArgumentException("primary")
        val command = WaylandCloseCommand(WaylandWindowLifecycle()) { throw cleanup }
        fakeHost.closeQueue.register(command)
        val application = object : Application {
            override fun onAboutToWait(host: ApplicationHost) {
                // Offer, then fail in the same callback: the command is still pending when
                // runBlocking enters its cutoff sweep.
                fakeHost.closeQueue.offer(command) {}
                throw primary
            }
        }

        val result = runCatching { loop.runBlocking(application) }

        assertTrue(result.isFailure)
        assertSame(primary, result.exceptionOrNull())
        assertEquals(listOf<Throwable>(cleanup), primary.suppressed.toList())
    }

    @Test
    fun workerCloseIsVisibleImmediatelyAndDestructionRunsOnTheLoop() {
        val host = FakeHost()
        val loop = newLoop(host)
        val loopThread = Thread.currentThread()
        val lifecycle = WaylandWindowLifecycle()
        val surfaceHost = WaylandSurfaceHost(PhysicalSize(640, 480), lifecycle::isOpen)
        val surface = NativeSurface.Wayland(NativeAddress(1), NativeAddress(2))
        surfaceHost.expose(surface)
        assertEquals(surface, surfaceHost.current)
        val destructionThreads = mutableListOf<Thread>()
        val command = WaylandCloseCommand(lifecycle) { destructionThreads += Thread.currentThread() }
        host.closeQueue.register(command)

        val workerSeen = AtomicReference<NativeSurface?>(surface)
        val worker = Thread {
            // The worker offers the close (the first CAS wins) and invalidates the handle,
            // exactly like WaylandWindow.close() does from the calling thread.
            host.closeQueue.offer(command) {}
            surfaceHost.invalidate()
            workerSeen.set(surfaceHost.current)
        }
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive)

        // Logical close and handle invalidation are visible on the worker as soon as close returns.
        assertNull(workerSeen.get())
        assertNull(surfaceHost.current)

        val application = object : Application {
            override fun onAboutToWait(host: ApplicationHost) { host.exit() }
        }
        loop.runBlocking(application)

        // Native destruction ran on the loop thread, not on the worker that requested the close.
        assertEquals(listOf(loopThread), destructionThreads)
    }
}
