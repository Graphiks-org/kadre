package org.graphiks.kadre.headless

import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.Insets
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.SurfaceHost
import org.graphiks.kadre.VideoMode
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel

/**
 * A backend with no operating system behind it.
 *
 * Every other backend translates platform events into this contract; this one is the contract,
 * executed. It exists for three reasons: the contract can be tested without a compositor, consumers
 * get a way to test their own rendering and input code headlessly, and it becomes the reference the
 * real backends are compared against.
 *
 * Nothing here pretends to be real: there is no hidden thread, no wall clock and no timer. Events
 * arrive only through [HeadlessEventLoop.enqueue], surface transitions only through its explicit
 * methods, and time moves only when [clock] is advanced.
 */
public class HeadlessToolkit(
    public val clock: ManualClock = ManualClock(),
) : DesktopToolkit {
    override val platform: PlatformName get() = PlatformName.HEADLESS

    override fun supports(capability: Capability): Boolean = capability in SUPPORTED_CAPABILITIES

    override fun createEventLoop(config: EventLoopConfig): EventLoop = HeadlessEventLoop(clock)

    private companion object {
        /**
         * Deliberately not everything. Exclusive fullscreen needs a display mode to switch to, and a
         * headless backend has none: that single honest gap is what lets the contract exercise the
         * `Unsupported` path on every run, instead of waiting for a real monitor to misbehave.
         */
        val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.WINDOW_CHROME,
            Capability.WINDOW_POSITION,
            Capability.DECORATIONS,
            Capability.DISPLAY_TOPOLOGY,
            Capability.DISPLAY_HOTPLUG,
            Capability.POINTER_LOCK,
            Capability.CURSOR_ICON,
            Capability.CURSOR_POSITION,
            Capability.EXTERNAL_SURFACE,
        )
    }
}

/**
 * The event loop of the headless backend.
 *
 * Two entry points on purpose. [runBlocking] consumes it the way an application does, honouring
 * [ControlFlow]; [step] drives it one iteration at a time, which is what most tests want, because a
 * deterministic test must never wait on a loop that could also be waiting on it.
 */
public class HeadlessEventLoop internal constructor(
    private val clock: ManualClock,
) : EventLoop {
    private val queued: ArrayDeque<QueuedEvent> = ArrayDeque()
    private val host: HeadlessHost = HeadlessHost(clock) { wakeUps++ }

    private var loopClosed: Boolean = false
    private var started: Boolean = false

    /** Number of [wakeUp] calls received. Lets a test assert that a render thread really signalled. */
    public var wakeUps: Int = 0
        private set

    override fun runBlocking(application: Application) {
        check(!loopClosed) { "this event loop has been closed" }

        while (step(application)) {
            when (val flow = host.controlFlow) {
                is ControlFlow.Poll -> Unit
                // Nothing can wake an idle headless loop: events arrive only through this class.
                // Returning is honest; blocking forever would just hang the test that called it.
                is ControlFlow.Wait -> if (queued.isEmpty()) break
                is ControlFlow.WaitUntil -> if (queued.isEmpty()) clock.advanceTo(flow.deadline)
            }
        }

        application.onExit(host)
    }

    /**
     * Run one iteration: start the application if needed, dispatch everything queued, emit at most
     * one `RedrawRequested` and one `CloseRequested` per window, then call
     * [Application.onAboutToWait].
     *
     * @return `false` once the application asked to exit, in which case nothing else is dispatched.
     */
    public fun step(application: Application): Boolean {
        check(!loopClosed) { "this event loop has been closed" }

        if (!started) {
            started = true
            application.onStart(host)
        }
        if (host.exitRequested) return false

        while (queued.isNotEmpty()) {
            dispatch(queued.removeFirst(), application)
            if (host.exitRequested) return false
        }

        for (window in host.openWindows()) {
            // Coalesced: a hundred requestRedraw calls in one frame produce one event.
            if (window.consumeRedrawRequest()) {
                application.onWindowEvent(window.id, WindowEvent.RedrawRequested)
            }
            if (window.consumeCloseRequest()) {
                application.onWindowEvent(window.id, WindowEvent.CloseRequested)
            }
        }

        application.onAboutToWait(host)
        return !host.exitRequested
    }

    /** Queue a window event. This is the only path through which input reaches the application. */
    public fun enqueue(window: Window, event: WindowEvent) {
        queued.addLast(QueuedEvent.ToWindow(window.id, event))
    }

    public fun enqueue(event: DeviceEvent) {
        queued.addLast(QueuedEvent.ToDevices(event))
    }

    /**
     * Create the native surface of [window] and deliver [SurfaceEvent.Created].
     *
     * Real backends do this from the platform. Here it is explicit so a test decides exactly when a
     * renderer is allowed to see a surface.
     */
    public fun createSurface(
        window: Window,
        size: PhysicalSize,
        scale: ScaleFactor = ScaleFactor.ONE,
    ) {
        val target = requireWindow(window)
        target.surfaceHost.deliverCreation(size, scale)
        enqueue(
            window,
            WindowEvent.Surface(SurfaceEvent.Created(NativeSurface.Headless(size), size, scale)),
        )
    }

    public fun resizeSurface(window: Window, size: PhysicalSize, scale: ScaleFactor = ScaleFactor.ONE) {
        val target = requireWindow(window)
        target.surfaceHost.deliverResize(size, scale)
        enqueue(window, WindowEvent.Surface(SurfaceEvent.Resized(size, scale)))
    }

    public fun loseSurface(window: Window) {
        val target = requireWindow(window)
        target.surfaceHost.deliverLoss()
        enqueue(window, WindowEvent.Surface(SurfaceEvent.Lost))
    }

    /**
     * Add a monitor to the topology and queue [DisplayEvent.Added].
     *
     * The identifier is stable for this continuous presence; removing and re-adding the same
     * physical display yields a new identifier. Returns the assigned [MonitorId].
     */
    public fun addMonitor(
        name: String?,
        sizePx: PhysicalSize,
        scale: ScaleFactor = ScaleFactor.ONE,
        modes: List<VideoMode> = listOf(VideoMode(sizePx, 60_000)),
        currentMode: VideoMode? = modes.firstOrNull(),
    ): MonitorId {
        val snapshot = host.displaysState.add(name, sizePx, scale, modes, currentMode)
        enqueue(DisplayEvent.Added(snapshot))
        return snapshot.id
    }

    /**
     * Replace a monitor's state, keeping its identifier.
     *
     * When no portable field differs from the current snapshot, the topology is left untouched
     * and no [DisplayEvent.Changed] is queued: a refresh that changes nothing is not a change.
     */
    public fun changeMonitor(
        id: MonitorId,
        name: String?,
        sizePx: PhysicalSize,
        scale: ScaleFactor = ScaleFactor.ONE,
        modes: List<VideoMode> = listOf(VideoMode(sizePx, 60_000)),
        currentMode: VideoMode? = modes.firstOrNull(),
    ) {
        val previous = host.displaysState.current(id)
            ?: throw IllegalArgumentException("no monitor with id ${id.value}")
        val snapshot = host.displaysState.change(id, name, sizePx, scale, modes, currentMode)
        if (snapshot != previous) {
            enqueue(DisplayEvent.Changed(snapshot))
        }
    }

    /** Remove a monitor and queue [DisplayEvent.Removed] carrying its last known snapshot. */
    public fun removeMonitor(id: MonitorId) {
        val snapshot = host.displaysState.remove(id)
        enqueue(DisplayEvent.Removed(snapshot))
    }

    override fun wakeUp() {
        wakeUps++
    }

    override fun close() {
        loopClosed = true
        queued.clear()
    }

    private fun requireWindow(window: Window): HeadlessWindow =
        host.window(window.id) as? HeadlessWindow
            ?: error("window ${window.id.raw} is not open")

    private fun dispatch(event: QueuedEvent, application: Application) {
        when (event) {
            is QueuedEvent.ToWindow ->
                // A closed window must not receive anything: the id is dead as far as the app goes.
                if (host.window(event.id) != null) application.onWindowEvent(event.id, event.event)

            is QueuedEvent.ToDevices -> application.onDeviceEvent(event.event)
        }
    }

    private sealed interface QueuedEvent {
        data class ToWindow(val id: WindowId, val event: WindowEvent) : QueuedEvent
        data class ToDevices(val event: DeviceEvent) : QueuedEvent
    }
}

internal class HeadlessHost(
    private val clock: ManualClock,
    private val onWakeUp: () -> Unit,
) : ApplicationHost {
    internal val displaysState: HeadlessDisplays = HeadlessDisplays()

    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val windows: MutableList<HeadlessWindow> = mutableListOf()
    private var nextWindowId: Long = 1L

    var exitRequested: Boolean = false
        private set

    override fun now() = clock.now

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> =
        register(attributes, hostsExternalSurface = false)

    override fun createWindow(target: ExternalSurface, attributes: WindowAttributes): RequestResult<Window> =
        register(attributes, hostsExternalSurface = true)

    override fun windows(): List<Window> = openWindows()

    override fun window(id: WindowId): Window? = windows.firstOrNull { it.id == id && !it.isClosed }

    override fun displays(): DisplayTopology = displaysState.snapshot()

    override fun gamepads(): GamepadSource? = null

    override fun wakeUp() {
        onWakeUp()
    }

    override fun exit() {
        exitRequested = true
    }

    internal fun openWindows(): List<HeadlessWindow> = windows.filterNot { it.isClosed }

    private fun register(attributes: WindowAttributes, hostsExternalSurface: Boolean): RequestResult<Window> {
        val window = HeadlessWindow(WindowId(nextWindowId++), hostsExternalSurface, attributes)
        windows.add(window)
        return RequestResult.Success(window)
    }
}

internal class HeadlessWindow(
    override val id: WindowId,
    hostsExternalSurface: Boolean,
    attributes: WindowAttributes,
) : Window {
    internal val surfaceHost: HeadlessSurfaceHost = HeadlessSurfaceHost(attributes.size)

    override val surface: SurfaceHost get() = surfaceHost

    // A borrowed surface comes without chrome: the host owns title, position and stacking, and this
    // backend must not pretend otherwise.
    override val chrome: WindowChrome? =
        if (hostsExternalSurface) null else HeadlessChrome(attributes)

    override val pointerLock: PointerLock? =
        if (hostsExternalSurface) null else HeadlessPointerLock()

    override val cursor: CursorControl? =
        if (hostsExternalSurface) null else HeadlessCursor()

    private var redrawRequested: Boolean = false
    private var closeRequested: Boolean = false

    var isClosed: Boolean = false
        private set

    override fun requestRedraw() {
        if (!isClosed) redrawRequested = true
    }

    override fun requestClose() {
        if (!isClosed) closeRequested = true
    }

    override fun close() {
        isClosed = true
        redrawRequested = false
        closeRequested = false
    }

    internal fun consumeRedrawRequest(): Boolean {
        val pending = redrawRequested
        redrawRequested = false
        return pending
    }

    internal fun consumeCloseRequest(): Boolean {
        val pending = closeRequested
        closeRequested = false
        return pending
    }
}

internal class HeadlessSurfaceHost(initialSize: LogicalSize) : SurfaceHost {
    private var handle: NativeSurface? = null

    override val current: NativeSurface? get() = handle

    override var sizePx: PhysicalSize = initialSize.toPhysical(ScaleFactor.ONE)
        private set

    override var scale: ScaleFactor = ScaleFactor.ONE
        private set

    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)

    override val insets: Insets = Insets.ZERO

    fun deliverCreation(size: PhysicalSize, newScale: ScaleFactor) {
        sizePx = size
        scale = newScale
        handle = NativeSurface.Headless(size)
    }

    fun deliverResize(size: PhysicalSize, newScale: ScaleFactor) {
        sizePx = size
        scale = newScale
        if (handle != null) {
            handle = NativeSurface.Headless(size)
        }
    }

    fun deliverLoss() {
        handle = null
    }
}

internal class HeadlessChrome(attributes: WindowAttributes) : WindowChrome {
    override var title: String = attributes.title
    override var visible: Boolean = attributes.visible
    override var resizable: Boolean = attributes.resizable
    override var decorations: Boolean = attributes.decorations
    override var level: WindowLevel = attributes.level

    var position: LogicalPosition? = null
        private set

    var minSize: LogicalSize? = attributes.minSize
        private set

    var maxSize: LogicalSize? = null
        private set

    var fullscreen: FullscreenMode? = attributes.fullscreen
        private set

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        this.position = position
        return RequestResult.Success(Unit)
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        minSize = size
        return RequestResult.Success(Unit)
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        maxSize = size
        return RequestResult.Success(Unit)
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> = when (mode) {
        is FullscreenMode.Exclusive -> RequestResult.Failure(
            RequestError.Unsupported(
                "exclusive fullscreen needs a display mode to switch to, and a headless backend has none",
            ),
        )

        else -> {
            fullscreen = mode
            RequestResult.Success(Unit)
        }
    }
}

internal class HeadlessPointerLock : PointerLock {
    override var isLocked: Boolean = false
        private set

    override fun setLocked(locked: Boolean): RequestResult<Unit> {
        isLocked = locked
        return RequestResult.Success(Unit)
    }
}

internal class HeadlessCursor : CursorControl {
    var icon: CursorIcon = CursorIcon.DEFAULT
        private set

    var isVisible: Boolean = true
        private set

    var position: PhysicalPosition = PhysicalPosition(0, 0)
        private set

    override fun setIcon(icon: CursorIcon): RequestResult<Unit> {
        this.icon = icon
        return RequestResult.Success(Unit)
    }

    override fun setVisible(visible: Boolean): RequestResult<Unit> {
        isVisible = visible
        return RequestResult.Success(Unit)
    }

    override fun setPosition(position: PhysicalPosition): RequestResult<Unit> {
        this.position = position
        return RequestResult.Success(Unit)
    }
}

/**
 * The mutable display topology of one headless host.
 *
 * Each continuous presence of a monitor owns a stable [MonitorId]; a monitor that is removed and
 * added back receives a fresh identifier. [snapshot] publishes an immutable copy: topologies
 * handed out earlier never change under their consumer. [change] returns the existing snapshot
 * when no portable field differs, so a backend can skip delivering an event for a no-op refresh.
 */
internal class HeadlessDisplays {
    private val monitors = mutableListOf<MonitorSnapshot>()
    private var nextIdentity = 1L

    init {
        add(
            name = "headless",
            sizePx = PhysicalSize(1920, 1080),
            scale = ScaleFactor.ONE,
            modes = listOf(VideoMode(PhysicalSize(1920, 1080), 60_000)),
            currentMode = VideoMode(PhysicalSize(1920, 1080), 60_000),
        )
    }

    fun snapshot(): DisplayTopology {
        val current = monitors.toList()
        return object : DisplayTopology {
            override fun monitors(): List<Monitor> = current
            override val primary: Monitor? get() = current.firstOrNull()
        }
    }

    fun current(id: MonitorId): MonitorSnapshot? = monitors.firstOrNull { it.id == id }

    fun add(
        name: String?,
        sizePx: PhysicalSize,
        scale: ScaleFactor,
        modes: List<VideoMode>,
        currentMode: VideoMode?,
    ): MonitorSnapshot {
        val snapshot = MonitorSnapshot(
            id = MonitorId("headless-${nextIdentity++}"),
            name = name,
            sizePx = sizePx,
            scale = scale,
            modes = modes,
            currentMode = currentMode,
        )
        monitors.add(snapshot)
        return snapshot
    }

    fun change(
        id: MonitorId,
        name: String?,
        sizePx: PhysicalSize,
        scale: ScaleFactor,
        modes: List<VideoMode>,
        currentMode: VideoMode?,
    ): MonitorSnapshot {
        val index = monitors.indexOfFirst { it.id == id }
        require(index >= 0) { "no monitor with id ${id.value}" }
        val existing = monitors[index]
        val next = MonitorSnapshot(id, name, sizePx, scale, modes, currentMode)
        if (next == existing) return existing
        monitors[index] = next
        return next
    }

    fun remove(id: MonitorId): MonitorSnapshot {
        val index = monitors.indexOfFirst { it.id == id }
        require(index >= 0) { "no monitor with id ${id.value}" }
        return monitors.removeAt(index)
    }
}
