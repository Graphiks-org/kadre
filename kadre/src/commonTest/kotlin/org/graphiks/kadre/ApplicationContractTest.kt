package org.graphiks.kadre

import org.graphiks.kadre.headless.HeadlessEventLoop
import org.graphiks.kadre.headless.HeadlessToolkit
import org.graphiks.kadre.headless.HeadlessWindow
import org.graphiks.kadre.headless.ManualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The contract every backend must honour, executed against the headless backend.
 *
 * Written from the consumer's point of view: these assert what a game is allowed to rely on. Until
 * this file existed, the same assertions ran against fakes and therefore tested test code; they now
 * drive a real event loop, real coalescing and real error paths.
 */
class ApplicationContractTest {
    private class Harness {
        val clock: ManualClock = ManualClock()
        val toolkit: HeadlessToolkit = HeadlessToolkit(clock)
        val loop: HeadlessEventLoop = toolkit.createEventLoop() as HeadlessEventLoop
        val app: RecordingApplication = RecordingApplication()

        init {
            // Start the application so that onStart has handed out its host.
            loop.step(app)
        }

        val host: ApplicationHost get() = requireNotNull(app.host)

        fun window(attributes: WindowAttributes = WindowAttributes()): Window =
            (host.createWindow(attributes) as RequestResult.Success).value
    }

    private class RecordingApplication : Application {
        val windowEvents: MutableList<Pair<WindowId, WindowEvent>> = mutableListOf()
        val deviceEvents: MutableList<DeviceEvent> = mutableListOf()
        var host: ApplicationHost? = null
        var aboutToWait: Int = 0
        var exited: Boolean = false

        override fun onStart(host: ApplicationHost) {
            this.host = host
        }

        override fun onWindowEvent(window: WindowId, event: WindowEvent) {
            windowEvents.add(window to event)
        }

        override fun onDeviceEvent(event: DeviceEvent) {
            deviceEvents.add(event)
        }

        override fun onAboutToWait(host: ApplicationHost) {
            aboutToWait++
        }

        override fun onExit(host: ApplicationHost) {
            exited = true
        }

        fun surfaceEvents(): List<SurfaceEvent> =
            windowEvents.mapNotNull { (it.second as? WindowEvent.Surface)?.event }

        fun count(eventPredicate: (WindowEvent) -> Boolean): Int =
            windowEvents.count { eventPredicate(it.second) }
    }

    @Test
    fun surfaceLifecycleArrivesInOrder() {
        val harness = Harness()
        val window = harness.window()

        harness.loop.createSurface(window, PhysicalSize(1920, 1080), ScaleFactor(1.5))
        harness.loop.step(harness.app)
        harness.loop.resizeSurface(window, PhysicalSize(2560, 1440), ScaleFactor(2.0))
        harness.loop.step(harness.app)
        harness.loop.loseSurface(window)
        harness.loop.step(harness.app)

        val events = harness.app.surfaceEvents()
        assertEquals(3, events.size)
        assertTrue(events[0] is SurfaceEvent.Created)
        assertTrue(events[1] is SurfaceEvent.Resized)
        assertEquals(SurfaceEvent.Lost, events[2])
    }

    @Test
    fun surfaceHandleIsNullBetweenLossAndNextCreation() {
        val harness = Harness()
        val window = harness.window()

        harness.loop.createSurface(window, PhysicalSize(800, 600))
        harness.loop.step(harness.app)
        assertTrue(window.surface.current != null)

        harness.loop.loseSurface(window)
        harness.loop.step(harness.app)

        assertNull(window.surface.current, "a lost surface must never be handed back to a renderer")
    }

    @Test
    fun surfaceSizeFollowsTheInjectedScale() {
        val harness = Harness()
        val window = harness.window()

        harness.loop.createSurface(window, PhysicalSize(1600, 1200), ScaleFactor(1.25))

        assertEquals(PhysicalSize(1600, 1200), window.surface.sizePx)
        assertEquals(LogicalSize(1280.0, 960.0), window.surface.sizeLogical)
    }

    @Test
    fun windowIdsAreUniqueAndResolveToTheSameWindow() {
        val harness = Harness()

        val first = harness.window()
        val second = harness.window()

        assertTrue(first.id != second.id)
        assertSame(first, harness.host.window(first.id))
        assertEquals(2, harness.host.windows().size)
    }

    @Test
    fun closingAWindowIsIdempotentAndRetiresItsId() {
        val harness = Harness()
        val window = harness.window()

        window.close()
        window.close()

        assertTrue((window as HeadlessWindow).isClosed)
        assertNull(harness.host.window(window.id), "a closed window must not be resolvable")
        assertEquals(0, harness.host.windows().size)
    }

    @Test
    fun aClosedWindowReceivesNoFurtherEvents() {
        val harness = Harness()
        val window = harness.window()

        harness.loop.enqueue(window, WindowEvent.PointerEntered(true))
        window.close()
        harness.loop.step(harness.app)

        assertTrue(harness.app.windowEvents.isEmpty())
    }

    @Test
    fun borrowedSurfaceComesWithoutChrome() {
        val harness = Harness()
        val target = ExternalSurface.Win32Window(NativeAddress(0x1234L))

        val window = (harness.host.createWindow(target) as RequestResult.Success).value

        assertNull(window.chrome, "the host owns title, position and stacking of a borrowed surface")
        assertNull(window.pointerLock)
        assertNull(window.cursor)
    }

    @Test
    fun unsupportedRequestsAreReportedNotThrown() {
        val harness = Harness()
        val chrome = requireNotNull(harness.window().chrome)

        val exclusive = chrome.setFullscreen(FullscreenMode.Exclusive())
        val borderless = chrome.setFullscreen(FullscreenMode.Borderless)

        assertFalse(exclusive.isSuccess)
        assertTrue((exclusive as RequestResult.Failure).error is RequestError.Unsupported)
        assertTrue(borderless.isSuccess, "borderless fullscreen needs no display mode")
    }

    @Test
    fun defaultWindowIsCreatedHidden() {
        // Encodes the anti-white-flash decision: a window is shown from the first rendered frame.
        assertFalse(WindowAttributes().visible)
        assertTrue(WindowAttributes().decorations)
        assertTrue(WindowAttributes().resizable)
    }

    @Test
    fun redrawRequestsAreCoalescedIntoOneEventPerStep() {
        val harness = Harness()
        val window = harness.window()

        repeat(100) { window.requestRedraw() }
        harness.loop.step(harness.app)

        assertEquals(1, harness.app.count { it is WindowEvent.RedrawRequested })
    }

    @Test
    fun closeRequestIsDeliveredOnceAndKeepsTheSurface() {
        val harness = Harness()
        val window = harness.window()
        harness.loop.createSurface(window, PhysicalSize(800, 600))
        harness.loop.step(harness.app)

        window.requestClose()
        harness.loop.step(harness.app)
        harness.loop.step(harness.app)

        assertEquals(1, harness.app.count { it is WindowEvent.CloseRequested })
        assertTrue(window.surface.current != null, "requesting a close must not destroy the surface on its own")
    }

    @Test
    fun deviceEventsReachTheApplication() {
        val harness = Harness()

        harness.loop.enqueue(DeviceEvent.RawPointerMotion(3.0, -2.0))
        harness.loop.step(harness.app)

        assertEquals(listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(3.0, -2.0)), harness.app.deviceEvents)
    }

    @Test
    fun waitUntilAdvancesTheManualClock() {
        val clock = ManualClock()
        val loop = HeadlessToolkit(clock).createEventLoop() as HeadlessEventLoop
        val deadline = 16.milliseconds
        val seen = mutableListOf<Duration>()

        val app = object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.WaitUntil(deadline)
            }

            override fun onAboutToWait(host: ApplicationHost) {
                seen.add(host.now())
                if (host.now() >= deadline) host.exit()
            }
        }

        loop.runBlocking(app)

        assertTrue(seen.isNotEmpty())
        assertEquals(deadline, clock.now, "the loop must move simulated time to the deadline")
    }

    @Test
    fun pollLoopsUntilExit() {
        val loop = HeadlessToolkit().createEventLoop() as HeadlessEventLoop
        var iterations = 0
        var exited = false

        val app = object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Poll
            }

            override fun onAboutToWait(host: ApplicationHost) {
                iterations++
                if (iterations == 3) host.exit()
            }

            override fun onExit(host: ApplicationHost) {
                exited = true
            }
        }

        loop.runBlocking(app)

        assertEquals(3, iterations)
        assertTrue(exited)
    }

    @Test
    fun waitWithNoPendingEventReturnsInsteadOfHanging() {
        val loop = HeadlessToolkit().createEventLoop() as HeadlessEventLoop
        var exited = false

        val app = object : Application {
            override fun onStart(host: ApplicationHost) {
                host.controlFlow = ControlFlow.Wait
            }

            override fun onExit(host: ApplicationHost) {
                exited = true
            }
        }

        loop.runBlocking(app)

        assertTrue(exited, "an idle headless loop must return; blocking would hang the caller")
    }

    @Test
    fun wakeUpIsCountedSoAThreadCanProveItSignalled() {
        val loop = HeadlessToolkit().createEventLoop() as HeadlessEventLoop

        loop.wakeUp()
        loop.wakeUp()

        assertEquals(2, loop.wakeUps)
    }

    @Test
    fun displaysReportOneSyntheticMonitor() {
        val harness = Harness()

        val topology = requireNotNull(harness.host.displays())

        assertEquals(1, topology.monitors().size)
        assertEquals(PhysicalSize(1920, 1080), topology.primary?.sizePx)
    }
}
