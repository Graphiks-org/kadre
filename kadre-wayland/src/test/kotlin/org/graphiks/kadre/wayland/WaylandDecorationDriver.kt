package org.graphiks.kadre.wayland

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.wayland.managed.WaylandShmBuffer

/**
 * Drives the Wayland decoration contract inside the preview compositor, one process per invocation.
 *
 * Run through `docker/wayland-preview/run-test-main.sh` against the `kadre-wayland-decoration-test`
 * container. This is deliberately not part of `jvmCheck`: a laptop without a compositor must still
 * be able to run the portable tests.
 *
 * Commands:
 * - `ssd <before.png> <after.png>`: with `decorations = true`, sway must show a native title bar
 *   and a virtual-pointer drag on that title bar must move the window by exactly (100, 50).
 * - `opt-out`: with `decorations = false`, the same mapping recipe must keep no title bar.
 * - `creation-failure`: a child probe refuses an `activateOnShow = false` creation and an
 *   exclusive-fullscreen creation; the parent reads the child's `WAYLAND_DEBUG=1` log to prove
 *   the first refusal created no window proxy at all and that the second destroyed every proxy
 *   it had already created, in order, before the probe's post-close-turn marker.
 *
 * IPC assertions run on the settled compositor state: [SettleTracker] requires two reads at least
 * [SETTLE_INTERVAL] apart with identical nodes, inside the five-second deadline, and
 * `border=none` (sway's pre-commit transient) never counts as settled.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

private const val APP_ID = "org.graphiks.kadre.demo"

/** The real client content size every mapping run must deliver and keep. */
private val EXPECTED_CONTENT_SIZE = PhysicalSize(width = 800, height = 480)

private val FRAME_BUDGET = 16.milliseconds
private val SCENARIO_TIMEOUT = 5.seconds

/**
 * Stability window for the bounded settle polling: a compositor state only counts as settled once
 * two reads at least this far apart returned identical nodes. `border=none` never counts — it is
 * sway's pre-commit zero state for a freshly mapped container, not a settled one.
 */
private val SETTLE_INTERVAL = 100.milliseconds

private const val CHILD_TIMEOUT_SECONDS = 30L
private const val CHILD_DESTROY_GRACE_SECONDS = 5L

public fun main(args: Array<String>): Unit {
    when (val scenario = args.getOrElse(0) { "" }) {
        "ssd" -> {
            if (args.size < 3) {
                System.err.println("usage: WaylandDecorationDriverKt ssd <before.png> <after.png>")
                exitProcess(2)
            }
            runMappingScenario(expectedChrome = true, beforePng = args[1], afterPng = args[2])
        }

        "opt-out" -> runMappingScenario(expectedChrome = false, beforePng = null, afterPng = null)
        "creation-failure" -> runCreationFailureScenario()
        else -> {
            System.err.println("unknown command: $scenario (expected ssd, opt-out or creation-failure)")
            exitProcess(2)
        }
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun runMappingScenario(expectedChrome: Boolean, beforePng: String?, afterPng: String?) {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            val application = MappingApplication(expectedChrome, beforePng, afterPng)
            val loop = toolkit.createEventLoop()
            try {
                loop.runBlocking(application)
            } finally {
                application.cleanup()
                loop.close()
            }
        }
    }
}

/**
 * Bounded stability polling over [SwayIpc] reads. Returns the node once two reads at least
 * [SETTLE_INTERVAL] apart were identical in every field (type, border, rect, decoRect, geometry);
 * any different or missing read restarts the window, so only a state that held still across the
 * whole interval is ever returned. Polling spans event-loop callbacks so the client keeps pumping
 * and acknowledging the configures the settle is waiting on.
 */
private class SettleTracker {
    private var candidate: SwayWindow? = null
    private var since: Duration = Duration.ZERO

    fun advance(node: SwayWindow?, now: Duration): SwayWindow? {
        if (node == null) {
            candidate = null
            return null
        }
        val current = candidate
        if (current == null || current != node) {
            candidate = node
            since = now
            return null
        }
        return if (now - since >= SETTLE_INTERVAL) node else null
    }
}

/**
 * The shared mapping recipe for `ssd` and `opt-out`: one floating 800x480 demo window.
 *
 * The real content size is tracked from the `SurfaceEvent.Created`/`SurfaceEvent.Resized` sizes
 * the backend actually delivers — never from the compositor IPC alone, which can keep reporting
 * the requested geometry while a later configure shrinks the real content. Every delivered size
 * is honoured with a freshly attached buffer, so a reducing configure cannot hide behind a stale
 * surface.
 */
private class MappingApplication(
    private val expectedChrome: Boolean,
    private val beforePng: String?,
    private val afterPng: String?,
) : Application {
    private var window: Window? = null
    private var buffer: WaylandShmBuffer? = null
    private var initialSize: PhysicalSize? = null
    private var latestSize: PhysicalSize? = null
    private var deadline: Duration = Duration.ZERO
    private var finished: Boolean = false

    private val preSettle = SettleTracker()
    private val postSettle = SettleTracker()
    private var lastNode: SwayWindow? = null
    private var before: SwayWindow? = null
    private var dragDone: Boolean = false

    override fun onStart(host: ApplicationHost) {
        deadline = host.now() + SCENARIO_TIMEOUT
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
        when (val result = host.createWindow(
            WindowAttributes(
                title = "kadre — Wayland SSD test",
                appId = APP_ID,
                size = LogicalSize(800.0, 480.0),
                visible = true,
                decorations = expectedChrome,
            ),
        )) {
            is RequestResult.Failure -> {
                verify("window creation succeeds", false, result.error.message)
                finished = true
                host.exit()
            }

            is RequestResult.Success -> window = result.value
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        val surface = (event as? WindowEvent.Surface)?.event ?: return
        val sizePx = when (surface) {
            is SurfaceEvent.Created -> {
                if (initialSize == null) initialSize = surface.sizePx
                surface.sizePx
            }

            is SurfaceEvent.Resized -> surface.sizePx
            SurfaceEvent.Lost -> return
        }
        latestSize = sizePx
        val backend = this.window?.waylandBackend() ?: return
        val previous = buffer
        val attached = backend.client.createShmBuffer(sizePx.width, sizePx.height)
        buffer = attached
        backend.surface.attachAndCommit(attached)
        backend.client.flush()
        // The replacement is attached and flushed first; the compositor may retain the previous
        // buffer until it releases it, so retiring here defers its destruction to that release
        // rather than claiming immediate destruction.
        previous?.retire()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) return
        if (host.now() >= deadline) {
            onDeadline(host)
            return
        }
        val node = SwayIpc.window(APP_ID)
        if (node != null) lastNode = node
        // `border=none` is the pre-commit transient of a freshly mapped container, never a settled
        // state, so such reads restart the stability window instead of counting toward it.
        val eligible = node?.takeIf { it.border != "none" }
        if (!expectedChrome) {
            val settled = preSettle.advance(eligible, host.now())
            if (settled == null) {
                rearm(host)
                return
            }
            finished = true
            runOptOutAssertions(settled)
            host.exit()
            return
        }
        if (!dragDone) {
            val settled = preSettle.advance(eligible, host.now())
            if (settled == null) {
                rearm(host)
                return
            }
            before = settled
            runSsdBeforeAssertions(settled)
            capture(beforePng, "before")
            // In this one-output (0,0) floating layout `decoRect` is the global title-bar rectangle
            // and `rect` is the content rectangle, which may start below the title bar — so the
            // drag starts at the `decoRect` centre, never at `rect.y + decoRect.height`.
            val startX = settled.decoRect.x + settled.decoRect.width / 2.0
            val startY = settled.decoRect.y + settled.decoRect.height / 2.0
            VirtualPointerDrag.connect().use { pointer -> pointer.drag(startX, startY) }
            dragDone = true
            rearm(host)
            return
        }
        val settled = postSettle.advance(eligible, host.now())
        if (settled == null) {
            rearm(host)
            return
        }
        finished = true
        runSsdAfterAssertions(checkNotNull(before) { "drag completed without a settled before-state" }, settled)
        capture(afterPng, "after")
        host.exit()
    }

    private fun rearm(host: ApplicationHost) {
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
    }

    /**
     * Deadline path: the settle window never closed inside [SCENARIO_TIMEOUT]. Records the settle
     * failure and then the existing assertions evaluated against the last observed
     * state, so the output shows exactly what the compositor last reported.
     */
    private fun onDeadline(host: ApplicationHost) {
        finished = true
        val node = lastNode
        if (node == null) {
            verify(
                "the compositor maps the window before the five-second deadline",
                false,
                "elapsed=${host.now()}",
            )
        } else {
            verify(
                "the compositor state stabilizes before the five-second deadline",
                false,
                "elapsed=${host.now()} last=$node",
            )
            val baseline = before
            when {
                dragDone && baseline != null -> runSsdAfterAssertions(baseline, node)
                expectedChrome -> runSsdBeforeAssertions(node)
                else -> runOptOutAssertions(node)
            }
        }
        host.exit()
    }

    fun cleanup() {
        buffer?.retire()
        buffer = null
        window?.close()
        window = null
    }

    /**
     * `ssd`, before the drag: the settled node must carry a native title bar and the requested
     * geometry. These assertions are never relaxed — a settled `border=none` is impossible because
     * such reads never count toward the settle window.
     */
    private fun runSsdBeforeAssertions(node: SwayWindow) {
        verify("the sway node is a floating container", node.type == "floating_con", "type=${node.type}")
        verify("the sway border is normal", node.border == "normal", "border=${node.border}")
        verify(
            "the decoration rect is non-empty",
            node.decoRect.width > 0 && node.decoRect.height > 0,
            "decoRect=${node.decoRect}",
        )
        verify(
            "the window geometry is 800x480",
            node.geometry.width == 800 && node.geometry.height == 480,
            "geometry=${node.geometry}",
        )
        verifyRealContentSize("before the drag")
    }

    /**
     * The real client content size, as delivered by `SurfaceEvent.Created`/`Resized`, must be
     * exactly [EXPECTED_CONTENT_SIZE]. The observed sizes are printed so a failure is diagnosable
     * against the wire configures.
     */
    private fun verifyRealContentSize(phase: String) {
        verify(
            "the real client content size is 800x480 $phase",
            latestSize == EXPECTED_CONTENT_SIZE,
            "latest=$latestSize initial=$initialSize expected=$EXPECTED_CONTENT_SIZE",
        )
    }

    /**
     * `ssd`, after the drag: the position must have stabilized again within the same deadline, then
     * the move must measure exactly (100, 50) with the geometry still 800x480.
     */
    private fun runSsdAfterAssertions(before: SwayWindow, after: SwayWindow) {
        verify(
            "the drag moves the window right by 100 px",
            after.rect.x - before.rect.x == 100,
            "dx=${after.rect.x - before.rect.x}",
        )
        verify(
            "the drag moves the window down by 50 px",
            after.rect.y - before.rect.y == 50,
            "dy=${after.rect.y - before.rect.y}",
        )
        verify(
            "the geometry stays 800x480 after the drag",
            after.geometry.width == 800 && after.geometry.height == 480,
            "geometry=${after.geometry}",
        )
        verifyRealContentSize("after the drag")
    }

    /** `opt-out`: the same mapping recipe with `decorations = false` must keep no title bar. */
    private fun runOptOutAssertions(node: SwayWindow) {
        verify("the opt-out keeps no title bar", node.decoRect.height == 0, "decoRect=${node.decoRect}")
        verify("the opt-out border is not normal", node.border != "normal", "border=${node.border}")
        verifyRealContentSize("in the opt-out")
    }

    private fun capture(path: String?, label: String) {
        if (path == null) return
        val process = ProcessBuilder("grim", path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        verify("grim captures the $label frame to $path", exit == 0, if (exit == 0) "" else output)
    }
}

/**
 * `creation-failure`: runs the wire probe as a child process and reads its `WAYLAND_DEBUG=1` log.
 *
 * The child refuses an exclusive-fullscreen creation with `decorations = true`, then creates and
 * closes a valid window — proving the refused creation's cleanup did not kill the connection. The
 * log must show every proxy of the refused window destroyed, decoration first, all of it before
 * the probe's `PHASE post-close-turn` marker: the first pump after `onStart` drains both queued
 * closes, so the destruction belongs to that later turn and not to loop teardown. The manager
 * itself is destroyed when the toolkit closes. The child is bounded by [CHILD_TIMEOUT_SECONDS]
 * seconds and destroyed forcibly on timeout, so a hung probe fails the run instead of hanging it.
 */
private fun runCreationFailureScenario() {
    val log = Files.createTempFile("kadre-creation-failure", ".log").toFile()
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val builder = ProcessBuilder(
        java,
        "--enable-native-access=ALL-UNNAMED",
        "-cp",
        System.getProperty("java.class.path"),
        "org.graphiks.kadre.wayland.WaylandCreationFailureWireProbe",
    )
    // WAYLAND_DISPLAY and XDG_RUNTIME_DIR are inherited from this process; the wire log needs debug.
    builder.environment()["WAYLAND_DEBUG"] = "1"
    builder.redirectErrorStream(true)
    builder.redirectOutput(log)
    val process = builder.start()
    val exited = process.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    if (!exited) {
        process.destroyForcibly()
        process.waitFor(CHILD_DESTROY_GRACE_SECONDS, TimeUnit.SECONDS)
        verify(
            "the creation-failure wire probe exits 0",
            false,
            "timed out after ${CHILD_TIMEOUT_SECONDS}s and was destroyed; log=${log.absolutePath}",
        )
    } else {
        verify(
            "the creation-failure wire probe exits 0",
            process.exitValue() == 0,
            "exit=${process.exitValue()} log=${log.absolutePath}",
        )
    }

    val lines = log.readLines()

    // The activateOnShow=false refusal is decided in the host before the first proxy exists:
    // no window proxy may appear in the wire log before the probe's marker line.
    val markerIndex = lines.indexOfFirst {
        it.contains(WaylandCreationFailureWireProbe.ACTIVATION_REFUSAL_MARKER)
    }
    verify("the wire log shows the activation-refusal marker", markerIndex >= 0, "line=$markerIndex")
    val windowProxies = listOf(
        "wl_surface@",
        "xdg_surface@",
        "xdg_toplevel@",
        "zxdg_toplevel_decoration_v1@",
    )
    val proxiesBeforeMarker = lines.take(markerIndex.coerceAtLeast(0)).filter { line ->
        windowProxies.any { prefix -> line.contains(prefix) }
    }
    verify(
        "the activateOnShow=false refusal creates no window proxy",
        markerIndex >= 0 && proxiesBeforeMarker.isEmpty(),
        proxiesBeforeMarker.take(3).toString(),
    )

    val destructors = listOf(
        "zxdg_toplevel_decoration_v1@" to ".destroy",
        "xdg_toplevel@" to ".destroy",
        "xdg_surface@" to ".destroy",
        "wl_surface@" to ".destroy",
    )
    val positions = destructors.map { (owner, request) ->
        lines.indexOfFirst { line -> line.contains(owner) && line.contains(request) }
    }
    destructors.forEachIndexed { index, (owner, request) ->
        verify("the wire log shows $owner$request", positions[index] >= 0, "line=${positions[index]}")
    }
    verify(
        "the destruction order is decoration, toplevel, xdg_surface, wl_surface",
        positions.all { it >= 0 } && positions.zipWithNext().all { (first, second) -> first < second },
        positions.toString(),
    )
    val marker = lines.indexOfFirst { line -> line.contains("PHASE post-close-turn") }
    verify(
        "all wire destructions precede the post-close turn",
        marker >= 0 && positions.all { it >= 0 && it < marker },
        "marker=$marker positions=$positions",
    )
    verify(
        "the decoration manager is destroyed when the toolkit closes",
        lines.any { line -> line.contains("zxdg_decoration_manager_v1@") && line.contains(".destroy") },
    )
}
