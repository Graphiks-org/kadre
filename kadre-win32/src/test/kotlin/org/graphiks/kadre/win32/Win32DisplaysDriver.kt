package org.graphiks.kadre.win32

import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue
import org.graphiks.kffi.win32.managed.Win32DisplaySnapshotValue
import org.graphiks.kffi.win32.managed.Win32Displays

/** Run the read-only Win32 display inventory scenario in a separate process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() == "inventory") {
        "expected the Win32 displays inventory scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 display scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 display scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        onNativeWorker(::verifyInventory)
        null
    } catch (error: Throwable) {
        error
    }
    val ok = failure == null
    println("${if (ok) "PASS" else "FAIL"}  inventory completed${failure?.let { "  [$it]" } ?: ""}")
    failure?.printStackTrace()
    println(if (ok) "RESULT ok" else "RESULT 1 failure(s)")
    exitProcess(if (ok) 0 else 1)
}

private fun verifyInventory() {
    val host = Win32Host {}
    val topology = host.displays() as Win32DisplayTopology
    val before = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    val monitors = topology.monitors()
    check(monitors.isNotEmpty()) { "no Win32 monitor was exposed" }
    check(host.displays() === topology) { "the host replaced its display topology" }

    val primary = checkNotNull(topology.primary) { "no primary monitor was exposed" }
    val nativePrimary = monitors.map { it as Win32Monitor }.single { it.reading.primary }
    check(primary === nativePrimary) { "primary does not use the native primary handle" }
    check(!nativePrimary.name.isNullOrEmpty()) { "the primary device name is missing" }

    for (monitor in monitors) {
        val native = monitor as Win32Monitor
        check(monitor.name == native.reading.deviceName)
        check(monitor.sizePx == native.reading.sizePx)
        check(monitor.sizePx.width > 0 && monitor.sizePx.height > 0)
        check(monitor.scale == native.reading.scale)
        val modes = monitor.videoModes()
        val current = monitor.currentVideoMode()
        if (current != null) check(modes.contains(current)) {
            "the current mode is absent from the public modes of ${native.identity}"
        }
    }

    val primaryModes = primary.videoModes()
    check(primaryModes.isNotEmpty()) { "the primary monitor exposed no video mode" }
    val current = checkNotNull(primary.currentVideoMode()) { "the primary current mode is missing" }
    check(primaryModes.contains(current)) { "the primary current mode is not in its mode list" }

    val repeated = topology.monitors()
    check(repeated.size == monitors.size)
    for (monitor in monitors) {
        check(repeated.any { it === monitor }) { "a repeated query replaced monitor ${monitor.name}" }
    }

    val otherHost = Win32Host {}
    val foreign = otherHost.displays().monitors().first()
    check(topology.currentMonitor(foreign) == null) { "a foreign monitor handle was accepted" }

    val after = Win32Displays.snapshot().map(::DisplayState).sortedBy { it.monitor }
    check(after == before) { "the display configuration changed during read-only queries" }
    println("PASS  ${monitors.size} monitor(s), primary ${primary.name}, ${primaryModes.size} public mode(s)")
}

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
