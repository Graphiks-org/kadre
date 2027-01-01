package org.graphiks.kadre.win32

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kffi.win32.generated.GetCurrentThreadId
import org.graphiks.kffi.win32.generated.GetWindowThreadProcessId
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.generated.SendMessageW
import org.graphiks.kffi.win32.managed.Win32DisplayConfig
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceChange
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceEvent
import org.graphiks.kffi.win32.managed.Win32DisplayFlags
import org.graphiks.kffi.win32.managed.Win32DisplayIdentity
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue
import org.graphiks.kffi.win32.managed.Win32DisplayNotification
import org.graphiks.kffi.win32.managed.Win32DisplayNotificationException
import org.graphiks.kffi.win32.managed.Win32DisplaySnapshotValue
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32NotificationGuids

/** Run read-only Win32 display inventory and sent-notification scenarios in a separate process. */
public fun main(args: Array<String>): Unit {
    val scenarioName = args.singleOrNull()
    val scenario: () -> Unit = when (scenarioName) {
        "inventory" -> ::verifyInventory
        "notifications" -> ::verifyNotifications
        "loop" -> ::verifyLoop
        "sequential" -> ::verifySequentialLoops
        else -> throw IllegalArgumentException(
            "expected a Win32 displays inventory, notifications, loop or sequential scenario",
        )
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 display scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 display scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        onNativeWorker(scenario)
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  $scenarioName completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyInventory() {
    val before = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    val host = Win32Host {}
    host.openDisplays()
    val topology = host.displays() as Win32DisplayTopology
    val monitors = topology.monitors()
    check(monitors.isNotEmpty()) { "no Win32 monitor was exposed" }
    check(host.displays() === topology) { "the host replaced its immutable display topology" }
    check(monitors.all { it.id != null }) { "a published Win32 monitor has no portable identity" }

    val primary = checkNotNull(topology.primary) { "no primary monitor was exposed" }
    val nativePrimary = monitors.single { host.currentDisplaySample(it)?.primary == true }
    check(primary === nativePrimary) { "primary does not use the native primary snapshot" }
    check(!nativePrimary.name.isNullOrEmpty()) { "the primary device name is missing" }
    val primarySample = checkNotNull(host.currentDisplaySample(nativePrimary))
    val uniformScale = monitors.all { it.scale == primary.scale }

    for (monitor in monitors) {
        val native = checkNotNull(host.currentDisplaySample(monitor)) {
            "a published monitor has no current native sample"
        }
        check(monitor.name == native.deviceName)
        check(monitor.sizePx == native.sizePx)
        check(monitor.sizePx.width > 0 && monitor.sizePx.height > 0)
        check(monitor.scale == native.scale)
        if (uniformScale) {
            val scale = native.scale.value
            val expected = LogicalBounds(
                origin = LogicalPosition(
                    (native.left.toLong() - primarySample.left.toLong()) / scale,
                    (native.top.toLong() - primarySample.top.toLong()) / scale,
                ),
                size = LogicalSize(
                    native.sizePx.width / scale,
                    native.sizePx.height / scale,
                ),
            )
            check(monitor.bounds == expected) {
                "uniform-scale bounds differ for ${native.monitor}: ${monitor.bounds} != $expected"
            }
        } else {
            check(monitor.bounds == null) { "mixed-DPI bounds were fabricated for ${native.monitor}" }
        }
        val modes = monitor.videoModes()
        val current = monitor.currentVideoMode()
        if (current != null) check(modes.contains(current)) {
            "the current mode is absent from the public modes of ${native.monitor}"
        }
    }

    val primaryModes = primary.videoModes()
    check(primaryModes.isNotEmpty()) { "the primary monitor exposed no video mode" }
    val current = checkNotNull(primary.currentVideoMode()) { "the primary current mode is missing" }
    check(primaryModes.contains(current)) { "the primary current mode is not in its mode list" }

    val repeated = host.displays().monitors()
    check(host.displays() === topology)
    check(repeated.size == monitors.size)
    for (monitor in monitors) {
        check(repeated.any { it === monitor }) { "a repeated query replaced monitor ${monitor.name}" }
    }

    val otherHost = Win32Host {}
    otherHost.openDisplays()
    val foreign = otherHost.displays().monitors().first()
    check(host.currentDisplaySample(foreign) == null) { "a foreign monitor snapshot was accepted" }

    val after = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    check(after == before) { "the display configuration changed during read-only queries" }
    println("PASS  ${monitors.size} monitor(s), primary ${primary.name}, ${primaryModes.size} public mode(s)")
}

private typealias ReceivedDisplayNotification = Pair<Win32DisplayNotification, Win32DisplayDeviceEvent?>

private fun verifyNotifications() {
    val before = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    val received = mutableListOf<ReceivedDisplayNotification>()
    Win32DisplayNotificationSource.open { notification, deviceEvent ->
        received += notification to deviceEvent
    }.use { source ->
        check(source.hwnd != 0L) { "the display notification HWND was not created" }
        sendAndExpect(
            source,
            received,
            Win32DisplayFlags.WM_DISPLAYCHANGE,
            0L,
            Win32DisplayNotification.DISPLAY_CHANGED,
        )
        sendAndExpect(
            source,
            received,
            Win32DisplayFlags.WM_SETTINGCHANGE,
            0L,
            Win32DisplayNotification.SETTINGS_CHANGED,
        )
        sendAndExpect(
            source,
            received,
            Win32DisplayFlags.WM_DEVICECHANGE,
            Win32DisplayFlags.DBT_DEVNODES_CHANGED.toLong(),
            Win32DisplayNotification.DEVICES_CHANGED,
        )

        val devicePath = checkNotNull(
            Win32DisplayConfig.snapshotWithSourceNames(activeOnly = true).firstNotNullOfOrNull { observation ->
                observation.path.monitorDevicePath?.takeIf {
                    observation.path.targetAvailable && it.isNotBlank()
                }
            },
        ) { "the current topology exposes no monitor interface path" }
        val identity = Win32DisplayIdentity.canonical(devicePath)
        Arena.ofConfined().use { arena ->
            val payload = monitorPayload(arena, devicePath)
            sendAndExpect(
                source,
                received,
                Win32DisplayFlags.WM_DEVICECHANGE,
                Win32DisplayFlags.DBT_DEVICEARRIVAL.toLong(),
                Win32DisplayNotification.DEVICES_CHANGED,
                lParam = payload.address(),
                expectedDeviceEvent = Win32DisplayDeviceEvent(Win32DisplayDeviceChange.ARRIVAL, identity),
            )
            sendAndExpect(
                source,
                received,
                Win32DisplayFlags.WM_DEVICECHANGE,
                Win32DisplayFlags.DBT_DEVICEREMOVECOMPLETE.toLong(),
                Win32DisplayNotification.DEVICES_CHANGED,
                lParam = payload.address(),
                expectedDeviceEvent = Win32DisplayDeviceEvent(Win32DisplayDeviceChange.REMOVAL, identity),
            )
            val otherGuid = monitorPayload(arena, devicePath, Win32NotificationGuids.DEVINTERFACE_HID)
            sendAndExpect(
                source,
                received,
                Win32DisplayFlags.WM_DEVICECHANGE,
                Win32DisplayFlags.DBT_DEVICEARRIVAL.toLong(),
                Win32DisplayNotification.DEVICES_CHANGED,
                lParam = otherGuid.address(),
            )
        }
        check(received == listOf(
            Win32DisplayNotification.DISPLAY_CHANGED to null,
            Win32DisplayNotification.SETTINGS_CHANGED to null,
            Win32DisplayNotification.DEVICES_CHANGED to null,
            Win32DisplayNotification.DEVICES_CHANGED to
                Win32DisplayDeviceEvent(Win32DisplayDeviceChange.ARRIVAL, identity),
            Win32DisplayNotification.DEVICES_CHANGED to
                Win32DisplayDeviceEvent(Win32DisplayDeviceChange.REMOVAL, identity),
            Win32DisplayNotification.DEVICES_CHANGED to null,
        )) { "unexpected display notifications: $received" }
        val receivedSize = received.size
        SendMessageW(MemorySegment.ofAddress(source.hwnd), 0, 0L, 0L)
        source.rethrowFailure()
        check(received.size == receivedSize) { "an unrelated message produced a display notification" }
    }

    var malformedCallbacks = 0
    Win32DisplayNotificationSource.open { _, _ ->
        malformedCallbacks++
    }.use { source ->
        Arena.ofConfined().use { arena ->
            val payload = monitorPayload(arena, "\\\\?\\DISPLAY#INVALID", terminate = false)
            SendMessageW(
                MemorySegment.ofAddress(source.hwnd),
                Win32DisplayFlags.WM_DEVICECHANGE,
                Win32DisplayFlags.DBT_DEVICEARRIVAL.toLong(),
                payload.address(),
            )
        }
        val failure = try {
            source.rethrowFailure()
            null
        } catch (error: Throwable) {
            error
        }
        check(failure is Win32DisplayNotificationException) {
            "the malformed payload failure was not contained and rethrown: $failure"
        }
        check(malformedCallbacks == 0) { "a malformed payload reached the detached producer" }
    }

    var failingCallbacks = 0
    Win32DisplayNotificationSource.open { _, _ ->
        failingCallbacks++
        throw IllegalStateException("expected display producer failure")
    }.use { source ->
        SendMessageW(
            MemorySegment.ofAddress(source.hwnd),
            Win32DisplayFlags.WM_DISPLAYCHANGE,
            0L,
            0L,
        )
        val failure = try {
            source.rethrowFailure()
            null
        } catch (error: Throwable) {
            error
        }
        check(failure is IllegalStateException && failure.message == "expected display producer failure") {
            "the producer failure was not contained and rethrown: $failure"
        }
        check(failingCallbacks == 1) { "unexpected failing callback count: $failingCallbacks" }
    }
    val after = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    check(after == before) { "sent notifications changed the display configuration" }
    println("PASS  ${received.size} sent display notification(s), inventory unchanged")
}

private fun sendAndExpect(
    source: Win32DisplayNotificationSource,
    received: MutableList<ReceivedDisplayNotification>,
    message: Int,
    wParam: Long,
    expected: Win32DisplayNotification,
    lParam: Long = 0L,
    expectedDeviceEvent: Win32DisplayDeviceEvent? = null,
) {
    val expectedSize = received.size + 1
    val hwnd = MemorySegment.ofAddress(source.hwnd)
    val valid = IsWindow(hwnd) != 0
    val ownerThread = GetWindowThreadProcessId(hwnd, MemorySegment.NULL)
    val currentThread = GetCurrentThreadId()
    check(valid && ownerThread == currentThread) {
        "invalid notification HWND before message $message: valid=$valid, " +
            "owner=$ownerThread, current=$currentThread, received=$received"
    }
    SendMessageW(hwnd, message, wParam, lParam)
    source.rethrowFailure()
    check(received.size == expectedSize) { "notification $message was not delivered: $received" }
    check(received.last() == (expected to expectedDeviceEvent)) {
        "notification $message was $received, expected $expected with $expectedDeviceEvent"
    }
}

private fun monitorPayload(
    arena: Arena,
    path: String,
    guid: String = Win32NotificationGuids.DEVINTERFACE_MONITOR,
    terminate: Boolean = true,
): MemorySegment {
    val nameOffset = 28L
    val size = nameOffset + (path.length + 1) * 2L
    val segment = arena.allocate(size, 4)
    segment.fill(0)
    segment.set(ValueLayout.JAVA_INT, 0L, size.toInt())
    segment.set(ValueLayout.JAVA_INT, 4L, 5)
    writeGuid(segment, 12L, guid)
    path.forEachIndexed { index, character ->
        segment.set(ValueLayout.JAVA_CHAR, nameOffset + index * 2L, character)
    }
    if (!terminate) {
        segment.set(ValueLayout.JAVA_CHAR, nameOffset + path.length * 2L, 'X')
    }
    return segment
}

private fun writeGuid(segment: MemorySegment, offset: Long, value: String) {
    val uuid = UUID.fromString(value)
    val most = uuid.mostSignificantBits
    val least = uuid.leastSignificantBits
    segment.set(ValueLayout.JAVA_INT, offset, (most ushr 32).toInt())
    segment.set(ValueLayout.JAVA_SHORT, offset + 4L, (most ushr 16).toShort())
    segment.set(ValueLayout.JAVA_SHORT, offset + 6L, most.toShort())
    for (index in 0 until 8) {
        segment.set(
            ValueLayout.JAVA_BYTE,
            offset + 8L + index,
            (least ushr (56 - index * 8)).toByte(),
        )
    }
}

private fun verifyLoop() {
    val before = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    val samples = AtomicReference(listOf(loopDisplaySample(1)))
    var nextIdentity = 1L
    val tracker = Win32DisplayTracker(
        allocateId = { MonitorId("loop-${nextIdentity++}") },
        read = { samples.get() },
    )
    val gamepads = FakeWin32GamepadMonitorOpener()
    lateinit var source: Win32DisplayNotificationSource
    val loop = Win32EventLoop(
        ownerThread = Thread.currentThread(),
        gamepadMonitorOpener = gamepads.opener,
        displayTrackerFactory = { tracker },
        openDisplayNotifications = { onNotification ->
            Win32DisplayNotificationSource.open(onNotification).also { source = it }
        },
    )
    val owner = Thread.currentThread()
    val events = mutableListOf<DisplayEvent>()
    val callbackOnOwner = mutableListOf<Boolean>()
    val senderFailure = AtomicReference<Throwable?>(null)
    val completed = CountDownLatch(1)
    lateinit var hostRef: ApplicationHost
    var sender: Thread? = null
    val watchdog = Thread {
        try {
            if (!completed.await(WATCHDOG_SECONDS, TimeUnit.SECONDS)) loop.close()
        } catch (error: Throwable) {
            senderFailure.compareAndSet(null, error)
        }
    }.apply {
        name = "kadre-win32-display-loop-watchdog"
        isDaemon = true
        start()
    }
    val startedAt = System.nanoTime()
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    hostRef = host
                    check(host.displays()?.monitors()?.single()?.id == MonitorId("loop-1")) {
                        "the initial display baseline is not visible during onStart"
                    }
                    host.controlFlow = ControlFlow.Wait
                    sender = Thread {
                        try {
                            Thread.sleep(CONNECT_DELAY_MILLIS)
                            samples.set(
                                listOf(
                                    loopDisplaySample(1, width = 1024, height = 768),
                                    loopDisplaySample(2),
                                ),
                            )
                            SendMessageW(
                                MemorySegment.ofAddress(source.hwnd),
                                Win32DisplayFlags.WM_DISPLAYCHANGE,
                                0L,
                                0L,
                            )
                        } catch (error: Throwable) {
                            senderFailure.compareAndSet(null, error)
                        }
                    }.apply {
                        name = "kadre-win32-display-loop-sender"
                        isDaemon = true
                        start()
                    }
                }

                override fun onDeviceEvent(event: DeviceEvent) {
                    if (event !is DisplayEvent) return
                    events += event
                    callbackOnOwner += Thread.currentThread() === owner
                    val ids = hostRef.displays()?.monitors()?.map { it.id }.orEmpty()
                    check(ids == listOf(MonitorId("loop-1"), MonitorId("loop-2"))) {
                        "display callback ran before the final topology was published: $event, $ids"
                    }
                    if (events.size == 2) hostRef.exit()
                }
            },
        )
    } finally {
        completed.countDown()
        loop.close()
    }
    val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
    watchdog.join(1_000L)
    sender?.join(1_000L)
    check(!watchdog.isAlive) { "the display loop watchdog did not finish" }
    check(sender?.isAlive == false) { "the display notification sender did not finish" }
    check(senderFailure.get() == null) { "display loop sender failed: ${senderFailure.get()}" }
    check(events.size == 2) { "unexpected display events: $events" }
    check(events[0] is DisplayEvent.Changed && events[1] is DisplayEvent.Added) {
        "unexpected display event order: $events"
    }
    check(callbackOnOwner.size == 2 && callbackOnOwner.all { it }) {
        "display callbacks left the owner thread: $callbackOnOwner"
    }
    check(elapsedMillis >= 100L) { "Wait returned before the scheduled notification: ${elapsedMillis}ms" }
    check(IsWindow(MemorySegment.ofAddress(source.hwnd)) == 0) {
        "the display notification HWND survived loop teardown"
    }
    check(gamepads.monitor.closeCalls.get() == 1) { "the fake gamepad monitor was not closed once" }
    loop.close()
    val after = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    check(after == before) { "the loop scenario changed the native display configuration" }
    println("PASS  Wait woke for a display notification; Changed then Added on the owner thread")
}

private fun verifySequentialLoops() {
    val before = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    var factoryCalls = 0
    val startedIds = mutableListOf<MonitorId?>()
    val gamepads = FakeWin32GamepadMonitorOpener()
    val loop = Win32EventLoop(
        ownerThread = Thread.currentThread(),
        gamepadMonitorOpener = gamepads.opener,
        displayTrackerFactory = {
            factoryCalls++
            Win32DisplayTracker(read = { listOf(loopDisplaySample(1)) })
        },
    )
    val application = object : Application {
        override fun onStart(host: ApplicationHost) {
            startedIds += host.displays()?.monitors()?.single()?.id
            host.exit()
        }
    }
    try {
        loop.runBlocking(application)
        loop.runBlocking(application)
    } finally {
        loop.close()
    }

    check(factoryCalls == 2) { "expected two display tracker creations, got $factoryCalls" }
    check(startedIds.size == 2 && startedIds.all { it != null }) {
        "a sequential run had no initial display baseline: $startedIds"
    }
    check(startedIds[0] != startedIds[1]) { "sequential runs reused a retired presence: $startedIds" }
    check(gamepads.openCalls == 2 && gamepads.monitor.closeCalls.get() == 2) {
        "sequential gamepad open/close counts were ${gamepads.openCalls}/${gamepads.monitor.closeCalls.get()}"
    }
    val after = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    check(after == before) { "sequential loops changed the native display configuration" }
    println("PASS  two sequential runs received fresh display baselines")
}

private const val WATCHDOG_SECONDS = 5L
private const val CONNECT_DELAY_MILLIS = 150L

private fun loopDisplaySample(
    monitor: Long,
    identity: String? = "loop-display-$monitor",
    width: Int = 800,
    height: Int = 500,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    identity = identity,
    deviceName = "DISPLAY$monitor",
    primary = monitor == 1L,
    left = 0,
    top = 0,
    right = width,
    bottom = height,
    sizePx = PhysicalSize(width, height),
    scale = ScaleFactor.ONE,
    modes = emptyList(),
    current = null,
)

private fun onNativeWorker(block: () -> Unit) {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-displays-driver").apply { isDaemon = true }
    }
    val future = executor.submit(
        Callable {
            val worker = Thread.currentThread()
            val previousHandler = worker.uncaughtExceptionHandler
            worker.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                callbackFailures += error
            }
            try {
                block()
            } finally {
                worker.uncaughtExceptionHandler = previousHandler
            }
        },
    )
    try {
        future.get(20L, TimeUnit.SECONDS)
        check(callbackFailures.isEmpty()) { "native callback failures: $callbackFailures" }
    } catch (failure: Throwable) {
        if (callbackFailures.isNotEmpty()) {
            failure.addSuppressed(IllegalStateException("native callback failures: $callbackFailures"))
        }
        throw failure
    } finally {
        future.cancel(true)
        executor.shutdownNow()
    }
}

private data class DisplayState(
    val monitor: Long,
    val deviceName: String?,
    val primary: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val scale: Double,
    val current: ModeState?,
) {
    constructor(snapshot: Win32DisplaySnapshotValue) : this(
        monitor = snapshot.monitor,
        deviceName = snapshot.deviceName,
        primary = snapshot.primary,
        left = snapshot.left,
        top = snapshot.top,
        right = snapshot.right,
        bottom = snapshot.bottom,
        scale = snapshot.scale,
        current = snapshot.current?.let(::ModeState),
    )
}

private data class ModeState(
    val key: Long,
    val width: Int,
    val height: Int,
    val hz: Int,
    val bits: Int,
) {
    constructor(mode: Win32DisplayModeValue) : this(
        key = mode.key,
        width = mode.width,
        height = mode.height,
        hz = mode.hz,
        bits = mode.bits,
    )
}
