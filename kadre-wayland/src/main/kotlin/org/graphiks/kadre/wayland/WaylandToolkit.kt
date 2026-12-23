package org.graphiks.kadre.wayland

import org.graphiks.kadre.Capability
import org.graphiks.kadre.DesktopToolkit
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandSeat
import org.graphiks.kffi.wayland.managed.WaylandSeatCapabilities
import org.graphiks.kffi.wayland.managed.WaylandWindowingException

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
    private val seat: WaylandSeat?,
    private val capabilities: SeatCapabilities,
    private val ownerThread: Thread,
) : DesktopToolkit, AutoCloseable {

    private var closed: Boolean = false

    override val platform: PlatformName get() = PlatformName.LINUX_WAYLAND

    override fun supports(capability: Capability): Boolean = when (capability) {
        Capability.KEYBOARD -> capabilities.has(WaylandSeatCapabilities.KEYBOARD)
        Capability.POINTER -> capabilities.has(WaylandSeatCapabilities.POINTER)
        else -> capability in SUPPORTED_CAPABILITIES
    }

    override fun createEventLoop(config: EventLoopConfig): EventLoop {
        check(!closed) { "this toolkit has been closed" }
        check(config.anyThread || Thread.currentThread() === ownerThread) {
            "a Wayland event loop must run on the thread that connected, unless EventLoopConfig.anyThread is set"
        }
        return WaylandEventLoop(client, displays, seat, capabilities)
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

        // WINDOW_CHROME and DECORATIONS stay unclaimed: server-side decorations are negotiated at
        // creation on request, but the runtime decorations toggle is stored rather than applied,
        // and visible and level are enforced nowhere. The chrome object remains available for the
        // properties that work.
        private val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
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

            val globals = mutableListOf<AdvertisedGlobal>()
            val globalsListener = client.registry.addGlobalsListener(
                onGlobal = { name, interfaceName, version ->
                    globals += AdvertisedGlobal(name, interfaceName, version)
                },
            )
            if (!client.roundtrip()) {
                globalsListener.revoke()
                client.close()
                return RequestResult.Failure(
                    RequestError.Platform(0L, "the compositor closed the connection during the initial roundtrip"),
                )
            }

            val missing = REQUIRED_GLOBALS.filterNot { required ->
                globals.any { it.interfaceName == required }
            }
            if (missing.isNotEmpty()) {
                globalsListener.revoke()
                client.close()
                return RequestResult.Failure(
                    RequestError.Unsupported("compositor does not advertise: ${missing.joinToString()}"),
                )
            }

            val monitors: List<WaylandMonitor>
            val seat: WaylandSeat?
            try {
                monitors = bindOutputs(
                    globals = globals,
                    bind = { name, version -> client.bindOutput(name, maxVersion = version) },
                    createMonitor = { output ->
                        WaylandMonitor().also { monitor -> output.addListener(onState = monitor::accept) }
                    },
                    roundtrip = client::roundtrip,
                )
                seat = bindInputSeat(client, globals)
            } catch (failure: WaylandWindowingException) {
                globalsListener.revoke()
                client.close()
                return RequestResult.Failure(
                    RequestError.Platform(
                        0L,
                        failure.message ?: "the compositor closed the connection while binding Wayland globals",
                    ),
                )
            }
            globalsListener.revoke()
            return RequestResult.Success(
                WaylandToolkit(client, WaylandDisplays(monitors), seat, SeatCapabilities(), Thread.currentThread()),
            )
        }

        /**
         * Bind the seat, when the compositor advertises one.
         *
         * Optional rather than required: a headless or nested compositor may expose no seat at all,
         * and a toolkit that refused to start without input would make such a session unusable. The
         * absence stays visible — no window ever receives [org.graphiks.kadre.WindowEvent.Focused] —
         * instead of being papered over with a stub.
         */
        private fun bindInputSeat(client: WaylandClient, globals: List<AdvertisedGlobal>): WaylandSeat? {
            val global = globals.firstOrNull { it.interfaceName == "wl_seat" } ?: return null
            return client.bindSeat(global.name)
        }
    }
}

internal data class AdvertisedGlobal(val name: Int, val interfaceName: String, val version: Int)

/** Bind every output at most at v4, and never turn a failed bind or roundtrip into partial topology. */
internal fun <T> bindOutputs(
    globals: List<AdvertisedGlobal>,
    bind: (Int, Int) -> T?,
    createMonitor: (T) -> WaylandMonitor,
    roundtrip: () -> Boolean,
): List<WaylandMonitor> {
    val monitors = mutableListOf<WaylandMonitor>()
    for (global in globals) {
        if (global.interfaceName != "wl_output") continue
        val output = bind(global.name, minOf(global.version, 4))
            ?: throw WaylandWindowingException("failed to bind 'wl_output' global ${global.name}")
        monitors += createMonitor(output)
    }
    // Output state arrives as events: without a roundtrip the monitors stay empty until the
    // application happens to pump, and `displays()` would lie for the first frame.
    if (monitors.isNotEmpty()) requireRoundtrip("wl_output", roundtrip)
    return monitors
}

internal fun requireRoundtrip(interfaceName: String, roundtrip: () -> Boolean) {
    if (!roundtrip()) {
        throw WaylandWindowingException("wl_display roundtrip failed while resolving '$interfaceName'")
    }
}
