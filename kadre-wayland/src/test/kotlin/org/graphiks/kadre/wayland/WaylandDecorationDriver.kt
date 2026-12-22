package org.graphiks.kadre.wayland

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.wayland.managed.WaylandShmBuffer

/**
 * Drives the Wayland decoration contract inside the preview compositor, one process per scenario.
 *
 * Run through `docker/wayland-preview/run-test-main.sh` against the `kadre-wayland-decoration-test`
 * container. This is deliberately not part of `jvmCheck`: a laptop without a compositor must still
 * be able to run the portable tests.
 *
 * Scenarios:
 * - `ssd <before.png> <after.png>`: with `decorations = true`, sway must show a native title bar
 *   and a virtual-pointer drag on that title bar must move the window by exactly (100, 50).
 * - `opt-out`: with `decorations = false`, the same mapping recipe must keep no title bar.
 * - `creation-failure`: a child probe refuses an exclusive-fullscreen creation and the parent
 *   reads the child's `WAYLAND_DEBUG=1` log to prove every proxy is destroyed, in order.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

private const val APP_ID = "org.graphiks.kadre.demo"
private val FRAME_BUDGET = 16.milliseconds
private val SCENARIO_TIMEOUT = 5.seconds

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
            System.err.println("unknown scenario: $scenario (expected ssd, opt-out or creation-failure)")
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

/** The shared mapping recipe for `ssd` and `opt-out`: one floating 800x480 demo window. */
private class MappingApplication(
    private val expectedChrome: Boolean,
    private val beforePng: String?,
    private val afterPng: String?,
) : Application {
    private var window: Window? = null
    private var buffer: WaylandShmBuffer? = null
    private var deadline: Duration = Duration.ZERO
    private var finished: Boolean = false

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
        val created = (event as? WindowEvent.Surface)?.event as? SurfaceEvent.Created ?: return
        if (buffer != null) return
        val backend = this.window?.waylandBackend() ?: return
        val attached = backend.client.createShmBuffer(created.sizePx.width, created.sizePx.height)
        buffer = attached
        backend.surface.attachAndCommit(attached)
        backend.client.flush()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) return
        if (host.now() >= deadline) {
            verify(
                "the compositor maps the window before the five-second deadline",
                false,
                "elapsed=${host.now()}",
            )
            finished = true
            host.exit()
            return
        }
        val node = SwayIpc.window(APP_ID) ?: run {
            host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
            return
        }
        finished = true
        if (expectedChrome) runSsdScenario(node, host) else runOptOutScenario(node, host)
    }

    fun cleanup() {
        buffer?.close()
        buffer = null
        window?.close()
        window = null
    }

    /**
     * `ssd`: the node must carry a native title bar, and dragging that title bar with the virtual
     * pointer must move the window by exactly (100, 50) while the geometry stays 800x480.
     *
     * In this one-output (0,0) floating layout `decoRect` is the global title-bar rectangle and
     * `rect` is the content rectangle, which may start below the title bar — so the drag starts at
     * the `decoRect` centre, never at `rect.y + decoRect.height`.
     */
    private fun runSsdScenario(node: SwayWindow, host: ApplicationHost) {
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

        capture(beforePng, "before")
        val startX = node.decoRect.x + node.decoRect.width / 2.0
        val startY = node.decoRect.y + node.decoRect.height / 2.0
        VirtualPointerDrag.connect().use { pointer -> pointer.drag(startX, startY) }

        val after = SwayIpc.window(APP_ID)
        if (after == null) {
            verify("the sway node survives the drag", false)
        } else {
            verify(
                "the drag moves the window right by 100 px",
                after.rect.x - node.rect.x == 100,
                "dx=${after.rect.x - node.rect.x}",
            )
            verify(
                "the drag moves the window down by 50 px",
                after.rect.y - node.rect.y == 50,
                "dy=${after.rect.y - node.rect.y}",
            )
            verify(
                "the geometry stays 800x480 after the drag",
                after.geometry.width == 800 && after.geometry.height == 480,
                "geometry=${after.geometry}",
            )
        }
        capture(afterPng, "after")
        host.exit()
    }

    /** `opt-out`: the same mapping recipe with `decorations = false` must keep no title bar. */
    private fun runOptOutScenario(node: SwayWindow, host: ApplicationHost) {
        verify("the opt-out keeps no title bar", node.decoRect.height == 0, "decoRect=${node.decoRect}")
        verify("the opt-out border is not normal", node.border != "normal", "border=${node.border}")
        host.exit()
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
 * log must show every proxy of the refused window destroyed, decoration first, then the manager
 * when the toolkit closes.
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
    val exit = builder.start().waitFor()
    verify("the creation-failure wire probe exits 0", exit == 0, "exit=$exit log=${log.absolutePath}")

    val lines = log.readLines()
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
    verify(
        "the decoration manager is destroyed when the toolkit closes",
        lines.any { line -> line.contains("zxdg_decoration_manager_v1@") && line.contains(".destroy") },
    )
}
