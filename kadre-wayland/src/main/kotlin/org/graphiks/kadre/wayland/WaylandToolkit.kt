package org.graphiks.kadre.wayland

import org.graphiks.kadre.Capability
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.wayland.managed.WaylandClient

/**
 * The Wayland backend: one `wl_display` connection, many surfaces.
 *
 * The connection is opened here rather than in [createEventLoop] because the contract's
 * [createEventLoop] cannot report failure, and "there is no compositor" must not become an
 * exception. The toolkit is therefore the thing you acquire, and it is [AutoCloseable] — which the
 * portable [org.graphiks.kadre.Toolkit] interface is not. That gap is real: every backend that owns
 * a connection needs a lifecycle the contract does not model.
 */
public class WaylandToolkit private constructor(
    private val client: WaylandClient,
    private val displays: WaylandDisplays,
    private val ownerThread: Thread,
) : DesktopToolkit, AutoCloseable {

    private var closed: Boolean = false

    override val platform: PlatformName get() = PlatformName.LINUX_WAYLAND

    override fun supports(capability: Capability): Boolean = capability in SUPPORTED_CAPABILITIES

    override fun createEventLoop(config: EventLoopConfig): EventLoop {
        check(!closed) { "this toolkit has been closed" }
        check(config.anyThread || Thread.currentThread() === ownerThread) {
            "a Wayland event loop must run on the thread that connected, unless EventLoopConfig.anyThread is set"
        }
        return WaylandEventLoop(client, displays)
    }

    override fun close() {
        if (closed) return
        closed = true
        client.close()
    }

    public companion object {
        /**
         * Globals this backend cannot work without. `wl_shm` is included although the toolkit does
         * not allocate buffers itself: every consumer of [org.graphiks.kadre.NativeSurface.Wayland]
         * that falls back to software rendering needs it, and a backend that reports a capability
         * set is responsible for the ground it stands on.
         */
        private val REQUIRED_GLOBALS: List<String> = listOf("wl_compositor", "wl_shm", "xdg_wm_base")

        private val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.WINDOW_CHROME,
            Capability.DISPLAY_TOPOLOGY,
        )

        /**
         * Connect to the compositor named by `WAYLAND_DISPLAY`, or to the default one.
         *
         * Returns a typed failure instead of throwing when there is no compositor: a process
         * started from a desktop session with no Wayland socket is a normal condition, not a bug.
         */
        public fun connect(): RequestResult<WaylandToolkit> {
            val client = WaylandClient.connect()
                ?: return RequestResult.Failure(
                    RequestError.Platform(
                        0L,
                        "no Wayland compositor: WAYLAND_DISPLAY is unset or the socket refused the connection",
                    ),
                )

            val globals = LinkedHashMap<String, Int>()
            val globalsListener = client.registry.addGlobalsListener(
                onGlobal = { name, interfaceName, _ -> globals[interfaceName] = name },
            )
            if (!client.roundtrip()) {
                globalsListener.revoke()
                client.close()
                return RequestResult.Failure(
                    RequestError.Platform(0L, "the compositor closed the connection during the initial roundtrip"),
                )
            }

            val missing = REQUIRED_GLOBALS.filterNot(globals::containsKey)
            if (missing.isNotEmpty()) {
                globalsListener.revoke()
                client.close()
                return RequestResult.Failure(
                    RequestError.Unsupported("compositor does not advertise: ${missing.joinToString()}"),
                )
            }

            val monitors = bindOutputs(client, globals)
            globalsListener.revoke()
            return RequestResult.Success(
                WaylandToolkit(client, WaylandDisplays(monitors), Thread.currentThread()),
            )
        }

        private fun bindOutputs(client: WaylandClient, globals: Map<String, Int>): List<WaylandMonitor> {
            val monitors = mutableListOf<WaylandMonitor>()
            for ((interfaceName, name) in globals) {
                if (interfaceName != "wl_output") continue
                val output = client.bindOutput(name, maxVersion = 4) ?: continue
                val monitor = WaylandMonitor()
                output.addListener(onState = monitor::accept)
                monitors.add(monitor)
            }
            // Output state arrives as events: without a roundtrip the monitors stay empty until the
            // application happens to pump, and `displays()` would lie for the first frame.
            if (monitors.isNotEmpty()) client.roundtrip()
            return monitors
        }
    }
}
