package org.graphiks.kadre.wayland

import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel

/**
 * Drives the real Wayland backend through the contract inside a compositor.
 *
 * Run with `:kadre-wayland:waylandConformance` when `WAYLAND_DISPLAY` is set, or build
 * `:kadre-wayland:waylandConformanceDist` and run [main] from the resulting directory inside the
 * Linux preview container. This is deliberately not part of `jvmCheck`: a laptop without a
 * compositor must still be able to run the portable tests.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

public fun main(): Unit {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            verify(
                "toolkit does not claim chrome properties it does not enforce",
                !toolkit.supports(Capability.WINDOW_CHROME),
            )
            verify(
                "toolkit claims display hotplug with stable monitor identities",
                toolkit.supports(Capability.DISPLAY_HOTPLUG),
            )
            val driver = ConformanceDriver()
            val loop = toolkit.createEventLoop()
            try {
                loop.runBlocking(driver)
            } finally {
                loop.close()
            }
            println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
            exitProcess(if (failures == 0) 0 else 1)
        }
    }
}

private class ConformanceDriver : Application {
    private var host: ApplicationHost? = null
    private var window: Window? = null
    private var created: SurfaceEvent.Created? = null
    private var deadline: Duration = Duration.ZERO
    private var closeChecked: Boolean = false

    override fun onStart(host: ApplicationHost) {
        this.host = host
        verify(
            "every monitor carries a non-null identity",
            host.displays()?.monitors()?.all { it.id != null } == true,
        )
        deadline = host.now() + CONFIGURE_TIMEOUT
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)

        val exclusive = host.createWindow(
            WindowAttributes(fullscreen = FullscreenMode.Exclusive(), decorations = false),
        )
        verify(
            "creation refuses exclusive fullscreen",
            exclusive is RequestResult.Failure && exclusive.error is RequestError.Unsupported,
            exclusive.toString(),
        )
        (exclusive as? RequestResult.Success)?.value?.close()

        val createdResult = host.createWindow(
            WindowAttributes(
                title = "kadre wayland conformance",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                decorations = false,
            ),
        )
        window = createdResult.getOrNull()
        verify("owned window creation succeeds", window != null, createdResult.toString())
        if (window == null) host.exit()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        val surface = (event as? WindowEvent.Surface)?.event
        if (surface is SurfaceEvent.Created) created = surface
    }

    override fun onAboutToWait(host: ApplicationHost) {
        val current = window
        if (current != null && created != null && !closeChecked) {
            closeChecked = true
            checkClosedWindowContract(current, host)
            return
        }
        if (host.now() >= deadline && !closeChecked) {
            verify(
                "the compositor delivers the first configure before the wall-clock deadline",
                false,
                "elapsed=${host.now()}",
            )
            host.exit()
            return
        }
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
    }

    private fun checkClosedWindowContract(current: Window, host: ApplicationHost) {
        verify("the surface exists before close", current.surface.current != null)
        current.close()
        verify(
            "close invalidates the surface handle",
            current.surface.current == null,
            current.surface.current.toString(),
        )

        val chrome = current.chrome
        val requests = listOf(
            "setPosition" to runCatching {
                chrome?.setPosition(LogicalPosition(10.0, 10.0))
            },
            "setMinSize" to runCatching {
                chrome?.setMinSize(LogicalSize(100.0, 100.0))
            },
            "setMaxSize" to runCatching {
                chrome?.setMaxSize(null)
            },
            "setFullscreen" to runCatching {
                chrome?.setFullscreen(null)
            },
        )
        for ((name, result) in requests) {
            verify(
                "$name refuses a closed window",
                result.isInvalidRefusal(),
                result.describe(),
            )
        }

        val titleBefore = chrome?.title
        val visibleBefore = chrome?.visible
        val resizableBefore = chrome?.resizable
        val decorationsBefore = chrome?.decorations
        val levelBefore = chrome?.level
        val writes = listOf(
            "title" to runCatching {
                if (chrome != null) chrome.title = "written after close"
            },
            "visible" to runCatching {
                if (chrome != null) chrome.visible = visibleBefore != true
            },
            "resizable" to runCatching {
                if (chrome != null) chrome.resizable = resizableBefore != true
            },
            "decorations" to runCatching {
                if (chrome != null) chrome.decorations = decorationsBefore != true
            },
            "level" to runCatching {
                if (chrome != null) {
                    chrome.level = if (levelBefore == WindowLevel.ALWAYS_ON_TOP) {
                        WindowLevel.NORMAL
                    } else {
                        WindowLevel.ALWAYS_ON_TOP
                    }
                }
            },
        )
        for ((name, result) in writes) {
            verify(
                "$name write is ignored after close",
                result.isSuccess,
                result.exceptionOrNull()?.toString().orEmpty(),
            )
        }
        verify(
            "a closed window keeps its previous chrome state",
            chrome?.title == titleBefore &&
                chrome?.visible == visibleBefore &&
                chrome?.resizable == resizableBefore &&
                chrome?.decorations == decorationsBefore &&
                chrome?.level == levelBefore,
        )
        host.exit()
    }

    private fun Result<RequestResult<Unit>?>.isInvalidRefusal(): Boolean {
        val value = getOrNull()
        return isSuccess && value is RequestResult.Failure && value.error is RequestError.Invalid
    }

    private fun Result<RequestResult<Unit>?>.describe(): String =
        exceptionOrNull()?.toString() ?: getOrNull().toString()

    private companion object {
        val FRAME_BUDGET = 16.milliseconds
        val CONFIGURE_TIMEOUT = 5.seconds
    }
}
