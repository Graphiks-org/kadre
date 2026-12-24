package org.graphiks.kadre.wayland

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
 * Drives the permanent Wayland resize scenario inside the preview compositor, one process per run.
 *
 * Run through `docker/wayland-preview/run-test-main.sh` against the `kadre-wayland-decoration-test`
 * container. This is deliberately not part of `jvmCheck`: a laptop without a compositor must still
 * be able to run the portable tests.
 *
 * Scenario `resize <after.png>`: one floating 800x480 demo window with `decorations = false`
 * receives two sway `resize set` commands. The size oracle is only what the backend delivers
 * through [SurfaceEvent.Created]/[SurfaceEvent.Resized] — never sway IPC geometry and never the
 * command dimensions, which can describe the outer frame. Every delivered event, including
 * duplicate sizes and events during the final observation window, is honoured with a freshly
 * allocated buffer whose width/height must equal the event size exactly; the replacement is
 * attached and flushed before the previous buffer is retired with [WaylandShmBuffer.retire]. IPC
 * reads serve only as the mapping-readiness gate. The scenario requires exactly two distinct
 * nonzero command-driven resized sizes, one bounded `grim` capture, and a 100 ms final observation
 * during which any late change fails the run.
 */
private var resizeFailures = 0

private fun resizeVerify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) resizeFailures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

private val RESIZE_FRAME_BUDGET = 16.milliseconds
private val RESIZE_SCENARIO_DEADLINE = 10.seconds
private val RESIZE_READINESS_INTERVAL = 100.milliseconds
private val RESIZE_FINAL_OBSERVATION = 100.milliseconds
private val RESIZE_EXPECTED_INITIAL = PhysicalSize(width = 800, height = 480)
private const val RESIZE_CAPTURE_TIMEOUT_SECONDS = 5L
private const val RESIZE_CAPTURE_DESTROY_GRACE_SECONDS = 2L

/** Explicit scenario phases; commands, capture and final assertions only ever run from onAboutToWait. */
private enum class ResizePhase {
    ReadyFirst,
    AwaitingFirst,
    ReadySecond,
    AwaitingSecond,
    ReadyCapture,
    FinalObservation,
    Done,
}

public fun main(args: Array<String>): Unit {
    when (val scenario = args.getOrElse(0) { "" }) {
        "resize" -> {
            if (args.size != 2) {
                System.err.println("usage: WaylandResizeDriverKt resize <after.png>")
                exitProcess(2)
            }
            runResizeScenario(args[1])
        }

        else -> {
            System.err.println("unknown scenario: $scenario (expected resize)")
            System.err.println("usage: WaylandResizeDriverKt resize <after.png>")
            exitProcess(2)
        }
    }
    println(if (resizeFailures == 0) "RESULT ok" else "RESULT $resizeFailures failure(s)")
    exitProcess(if (resizeFailures == 0) 0 else 1)
}

private fun runResizeScenario(afterPng: String) {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            val application = ResizeApplication(afterPng)
            val loop = toolkit.createEventLoop()
            try {
                loop.runBlocking(application)
            } catch (throwable: Throwable) {
                // An aborting loop must still produce the honest FAIL/RESULT contract.
                resizeVerify(
                    "the event loop runs the scenario without aborting",
                    false,
                    throwable.message ?: "$throwable",
                )
            } finally {
                application.resizeCleanup()
                try {
                    loop.close()
                } catch (throwable: Throwable) {
                    resizeVerify(
                        "the event loop closes during cleanup",
                        false,
                        throwable.message ?: "$throwable",
                    )
                }
            }
        }
    }
}

/**
 * Bounded mapping-readiness polling over [SwayIpc] reads: the window counts as mapped once two
 * reads at least [RESIZE_READINESS_INTERVAL] apart returned the identical non-null node; a null or
 * different read restarts the window. IPC is used only for this readiness gate, never as the size
 * oracle.
 */
private class ResizeReadinessTracker {
    private var candidate: SwayWindow? = null
    private var since: Duration = Duration.ZERO

    fun advance(node: SwayWindow?, now: Duration): Boolean {
        if (node == null) {
            candidate = null
            return false
        }
        val current = candidate
        if (current == null || current != node) {
            candidate = node
            since = now
            return false
        }
        return now - since >= RESIZE_READINESS_INTERVAL
    }
}

/**
 * The resize scenario: one window, two sway resize commands, and a size oracle built only from
 * delivered [SurfaceEvent] sizes plus the exact dimensions of the buffer attached for each event.
 */
private class ResizeApplication(private val afterPng: String) : Application {
    private var resizeWindow: Window? = null
    private var buffer: WaylandShmBuffer? = null
    private var initialSize: PhysicalSize? = null
    private var latestSize: PhysicalSize? = null
    private val resizeResults = mutableListOf<PhysicalSize>()
    private var captureSize: PhysicalSize? = null
    private var lateResize: Boolean = false
    private var phase: ResizePhase = ResizePhase.ReadyFirst
    private var finished: Boolean = false
    private var surfaceLost: Boolean = false
    private var deadline: Duration = Duration.ZERO
    private var finalObservationSince: Duration = Duration.ZERO
    private val readiness = ResizeReadinessTracker()
    private var lastIpcError: String? = null
    private var resizeEventCount: Int = 0
    private var bufferOracleFailures: Int = 0

    override fun onStart(host: ApplicationHost) {
        deadline = host.now() + RESIZE_SCENARIO_DEADLINE
        host.controlFlow = ControlFlow.WaitUntil(host.now() + RESIZE_FRAME_BUDGET)
        when (val result = host.createWindow(
            WindowAttributes(
                title = "kadre — Wayland resize test",
                appId = "org.graphiks.kadre.demo",
                size = LogicalSize(800.0, 480.0),
                visible = true,
                decorations = false,
            ),
        )) {
            is RequestResult.Failure -> {
                resizeVerify("window creation succeeds", false, result.error.message)
                finished = true
                host.exit()
            }

            is RequestResult.Success -> resizeWindow = result.value
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (finished) return
        val surface = (event as? WindowEvent.Surface)?.event ?: return
        when (surface) {
            is SurfaceEvent.Created -> resizeOnSizeEvent(surface.sizePx, isCreated = true)
            is SurfaceEvent.Resized -> resizeOnSizeEvent(surface.sizePx, isCreated = false)
            SurfaceEvent.Lost -> {
                // Recorded here; the finish (final assertions + exit) runs from onAboutToWait.
                surfaceLost = true
                resizeVerify(
                    "the surface is not lost during the resize scenario",
                    false,
                    "phase=$phase latest=$latestSize",
                )
            }
        }
    }

    /**
     * The size oracle for one delivered [SurfaceEvent.Created]/[SurfaceEvent.Resized], including
     * duplicate sizes and events during the final observation: the delivered size — never an IPC
     * geometry or a sway command dimension — drives an exactly matching buffer replacement, then
     * the phase machine counts only actual changes.
     */
    private fun resizeOnSizeEvent(sizePx: PhysicalSize, isCreated: Boolean) {
        val firstCreated = isCreated && initialSize == null
        if (firstCreated) {
            initialSize = sizePx
            resizeVerify(
                "the initial Created size is exactly 800x480",
                sizePx == RESIZE_EXPECTED_INITIAL,
                "size=$sizePx",
            )
        }

        resizeReplaceBuffer(sizePx)

        val previousSize = latestSize
        val duplicate = previousSize != null && sizePx == previousSize
        latestSize = sizePx
        if (firstCreated || duplicate) return

        when (phase) {
            ResizePhase.ReadyFirst -> resizeVerify(
                "no unexpected resize arrives before the first sway command",
                false,
                "size=$sizePx previous=$previousSize",
            )

            ResizePhase.AwaitingFirst -> {
                if (sizePx != initialSize) {
                    resizeResults.add(sizePx)
                    phase = ResizePhase.ReadySecond
                }
            }

            ResizePhase.ReadySecond -> resizeVerify(
                "no unexpected resize arrives between the two sway commands",
                false,
                "size=$sizePx previous=$previousSize",
            )

            ResizePhase.AwaitingSecond -> {
                if (resizeResults.isNotEmpty() && sizePx != resizeResults[0]) {
                    resizeResults.add(sizePx)
                    captureSize = sizePx
                    phase = ResizePhase.ReadyCapture
                }
            }

            ResizePhase.ReadyCapture -> Unit
            ResizePhase.FinalObservation -> {
                if (sizePx != captureSize) lateResize = true
            }

            ResizePhase.Done -> Unit
        }
    }

    /**
     * Buffer replacement for one delivered event: require nonzero dimensions, allocate through the
     * window's own client, require the buffer's width/height to equal the event size exactly,
     * attach and flush the replacement, and only then retire the previous buffer. The match is
     * recorded incrementally for every event, never deferred to a final aggregate.
     */
    private fun resizeReplaceBuffer(sizePx: PhysicalSize) {
        resizeEventCount++
        val label = "the attached buffer dimensions exactly match the delivered event size"
        if (sizePx.width <= 0 || sizePx.height <= 0) {
            bufferOracleFailures++
            resizeVerify(label, false, "event=${sizePx.width}x${sizePx.height} reason=zero-size")
            return
        }
        val backend = resizeWindow?.waylandBackend()
        if (backend == null) {
            bufferOracleFailures++
            resizeVerify(label, false, "event=${sizePx.width}x${sizePx.height} reason=no-wayland-backend")
            return
        }
        val attached = try {
            backend.client.createShmBuffer(sizePx.width, sizePx.height)
        } catch (throwable: Throwable) {
            bufferOracleFailures++
            resizeVerify(
                label,
                false,
                "event=${sizePx.width}x${sizePx.height} reason=allocation-failed: ${throwable.message}",
            )
            return
        }
        val matches = attached.width == sizePx.width && attached.height == sizePx.height
        if (!matches) bufferOracleFailures++
        resizeVerify(
            label,
            matches,
            "event=${sizePx.width}x${sizePx.height} buffer=${attached.width}x${attached.height}",
        )
        val previous = buffer
        try {
            backend.surface.attachAndCommit(attached)
            backend.client.flush()
        } catch (throwable: Throwable) {
            bufferOracleFailures++
            resizeVerify(
                "the replacement buffer attach and flush succeed",
                false,
                "event=${sizePx.width}x${sizePx.height} error=${throwable.message}",
            )
            // Exceptional/forced destruction only: a failed marshal may already have reached the
            // compositor, so the half-attached replacement is force-closed, never retired.
            try {
                attached.close()
            } catch (_: Throwable) {
                // Best-effort forced destruction; the recorded FAIL already stands.
            }
            return
        }
        // The replacement is attached and flushed first; the previous buffer is retired only
        // after that, so the compositor keeps a valid buffer until the new one is committed.
        previous?.retire()
        buffer = attached
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finished) return
        if (surfaceLost) {
            finishResizeScenario(host)
            return
        }
        val now = host.now()
        if (now >= deadline) {
            resizeVerify(
                "the resize scenario completes before the ten-second deadline",
                false,
                "phase=$phase elapsed=$now lastIpcError=$lastIpcError",
            )
            finishResizeScenario(host)
            return
        }
        when (phase) {
            ResizePhase.ReadyFirst -> {
                if (!readiness.advance(resizeReadWindow(), now)) {
                    resizeRearm(host)
                    return
                }
                val sent = try {
                    SwayIpc.command("[app_id=\"org.graphiks.kadre.demo\"] resize set 640 400")
                    true
                } catch (throwable: Throwable) {
                    resizeVerify(
                        "the first sway resize command succeeds",
                        false,
                        throwable.message ?: "$throwable",
                    )
                    false
                }
                if (!sent) {
                    finishResizeScenario(host)
                    return
                }
                resizeVerify("the first sway resize command succeeds", true)
                phase = ResizePhase.AwaitingFirst
                resizeRearm(host)
            }

            ResizePhase.AwaitingFirst -> resizeRearm(host)
            ResizePhase.ReadySecond -> {
                val sent = try {
                    SwayIpc.command("[app_id=\"org.graphiks.kadre.demo\"] resize set 720 440")
                    true
                } catch (throwable: Throwable) {
                    resizeVerify(
                        "the second sway resize command succeeds",
                        false,
                        throwable.message ?: "$throwable",
                    )
                    false
                }
                if (!sent) {
                    finishResizeScenario(host)
                    return
                }
                resizeVerify("the second sway resize command succeeds", true)
                phase = ResizePhase.AwaitingSecond
                resizeRearm(host)
            }

            ResizePhase.AwaitingSecond -> resizeRearm(host)
            ResizePhase.ReadyCapture -> resizeCapture(host)
            ResizePhase.FinalObservation -> {
                if (now - finalObservationSince >= RESIZE_FINAL_OBSERVATION) {
                    finishResizeScenario(host)
                } else {
                    resizeRearm(host)
                }
            }

            ResizePhase.Done -> Unit
        }
    }

    /** IPC is read only for mapping readiness; a failed read restarts the readiness window. */
    private fun resizeReadWindow(): SwayWindow? {
        return try {
            SwayIpc.window("org.graphiks.kadre.demo")
        } catch (throwable: Throwable) {
            val message = throwable.message ?: "$throwable"
            if (message != lastIpcError) {
                lastIpcError = message
                System.err.println("kadre: sway IPC read failed: $message")
            }
            null
        }
    }

    /**
     * One bounded `grim` capture with captured diagnostic output; any failure is recorded and the
     * scenario still moves to the final observation instead of hanging.
     */
    private fun resizeCapture(host: ApplicationHost) {
        try {
            val process = ProcessBuilder("grim", afterPng).redirectErrorStream(true).start()
            val exited = process.waitFor(RESIZE_CAPTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!exited) {
                process.destroyForcibly()
                process.waitFor(RESIZE_CAPTURE_DESTROY_GRACE_SECONDS, TimeUnit.SECONDS)
            }
            val exit = when {
                exited -> process.exitValue()
                !process.isAlive -> process.exitValue()
                else -> -1
            }
            val output = if (process.isAlive) {
                "<process still alive after forced destroy>"
            } else {
                try {
                    process.inputStream.bufferedReader().use { it.readText() }
                } catch (throwable: Throwable) {
                    "<unreadable: ${throwable.message}>"
                }
            }
            resizeVerify(
                "grim captures the after frame to $afterPng",
                exited && exit == 0,
                if (exited && exit == 0) "" else "exit=$exit output=$output",
            )
        } catch (throwable: Throwable) {
            resizeVerify(
                "grim captures the after frame to $afterPng",
                false,
                "capture aborted: ${throwable.message ?: throwable}",
            )
        } finally {
            phase = ResizePhase.FinalObservation
            finalObservationSince = host.now()
        }
    }

    private fun resizeRearm(host: ApplicationHost) {
        host.controlFlow = ControlFlow.WaitUntil(host.now() + RESIZE_FRAME_BUDGET)
    }

    /** Runs the final assertions once, then marks Done/finished and ends the loop. */
    private fun finishResizeScenario(host: ApplicationHost) {
        if (finished) return
        runFinalAssertions()
        phase = ResizePhase.Done
        finished = true
        host.exit()
    }

    /**
     * Final assertions, evaluated against the last observed state on every finish path (normal
     * completion, lost surface, command failure, deadline) so no path can silently pass.
     */
    private fun runFinalAssertions() {
        resizeVerify(
            "the initial Created event was delivered at exactly 800x480",
            initialSize == RESIZE_EXPECTED_INITIAL,
            "initial=$initialSize",
        )
        resizeVerify(
            "exactly two distinct nonzero command-driven resize results were delivered",
            resizeResults.size == 2 &&
                resizeResults[0] != resizeResults[1] &&
                resizeResults.all { it.width > 0 && it.height > 0 },
            "results=$resizeResults",
        )
        resizeVerify(
            "every delivered event, including duplicates, had an exactly matching attached buffer",
            resizeEventCount > 0 && bufferOracleFailures == 0,
            "events=$resizeEventCount oracleFailures=$bufferOracleFailures",
        )
        resizeVerify(
            "no late resize arrived after the capture",
            !lateResize,
            "lateResize=$lateResize capture=$captureSize latest=$latestSize",
        )
        resizeVerify(
            "latestSize equals captureSize and the second resize result",
            latestSize != null &&
                latestSize == captureSize &&
                resizeResults.size == 2 &&
                latestSize == resizeResults[1],
            "latest=$latestSize capture=$captureSize results=$resizeResults",
        )
        val current = buffer
        val latest = latestSize
        resizeVerify(
            "the current buffer still exists with dimensions matching latestSize",
            current != null && latest != null &&
                current.width == latest.width && current.height == latest.height,
            "buffer=${current?.width}x${current?.height} latest=$latest",
        )
    }

    /**
     * Normal teardown retires the current buffer and closes the window; the event loop is closed by
     * the caller and `toolkit.use` then closes the client, which forces any still-pending retired
     * buffer. `close()` is kept only for exceptional/forced destruction, and nothing here may throw
     * past the already-computed RESULT contract.
     */
    fun resizeCleanup() {
        val current = buffer
        buffer = null
        if (current != null) {
            try {
                current.retire()
            } catch (throwable: Throwable) {
                resizeVerify(
                    "the current buffer retires during cleanup",
                    false,
                    throwable.message ?: "$throwable",
                )
                try {
                    current.close()
                } catch (_: Throwable) {
                    // Forced destruction is best-effort; the RESULT contract must still print.
                }
            }
        }
        val window = resizeWindow
        resizeWindow = null
        if (window != null) {
            try {
                window.close()
            } catch (throwable: Throwable) {
                resizeVerify(
                    "the window closes during cleanup",
                    false,
                    throwable.message ?: "$throwable",
                )
            }
        }
    }
}
