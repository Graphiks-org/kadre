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
    private val tracker: WaylandOutputTracker,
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
        return WaylandEventLoop.create(client, tracker, seat, capabilities)
    }

    override fun close() {
        if (closed) return
        closed = true
        tracker.close()
        client.close()
    }

    public companion object {
        /**
         * Globals this backend cannot work without. `wl_shm` is included although the toolkit does
         * not allocate buffers itself: every consumer of [org.graphiks.kadre.NativeSurface.Wayland]
         * that falls back to software rendering needs it, and a backend that reports a capability
         * set is responsible for the ground it stands on.
         */
        internal val REQUIRED_GLOBALS: List<String> = listOf("wl_compositor", "wl_shm", "xdg_wm_base")

        // WINDOW_CHROME and DECORATIONS stay unclaimed: server-side decorations are negotiated at
        // creation on request, but the runtime decorations toggle is stored rather than applied,
        // and visible and level are enforced nowhere. The chrome object remains available for the
        // properties that work. DISPLAY_HOTPLUG is claimed because the tracker keeps the registry
        // listener installed for the connection's lifetime, publishes every batch before delivery
        // and gives every monitor a stable identity.
        internal val SUPPORTED_CAPABILITIES: Set<Capability> = setOf(
            Capability.DISPLAY_TOPOLOGY,
            Capability.DISPLAY_HOTPLUG,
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
            // The output tracker installs its persistent registry listener before the initial
            // roundtrip, so no output announcement can fall between the roundtrip and the listener
            // installation. Runtime failures are reported on stderr; they never tear down a
            // working connection.
            val tracker = WaylandOutputTracker.connect(client) { message ->
                System.err.println("kadre: $message")
            }
            if (!client.roundtrip()) {
                globalsListener.revoke()
                tracker.close()
                client.close()
                return RequestResult.Failure(
                    RequestError.Platform(0L, "the compositor closed the connection during the initial roundtrip"),
                )
            }

            val missing = missingRequiredGlobals(globals)
            if (missing.isNotEmpty()) {
                globalsListener.revoke()
                tracker.close()
                client.close()
                return RequestResult.Failure(
                    RequestError.Unsupported("compositor does not advertise: ${missing.joinToString()}"),
                )
            }

            val seat: WaylandSeat?
            try {
                // Adopts the outputs announced so far as the delivered baseline; a failed initial
                // resolution fails the connection rather than starting on a partial topology.
                tracker.drainInitial()
                // The seat is optional: a headless or nested compositor may expose none, and the
                // absence stays visible (no window ever receives focus) instead of being hidden.
                seat = globals.seatGlobal()?.let { client.bindSeat(it.name) }
            } catch (failure: WaylandWindowingException) {
                globalsListener.revoke()
                tracker.close()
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
                WaylandToolkit(client, tracker, seat, SeatCapabilities(), Thread.currentThread()),
            )
        }
    }
}

internal data class AdvertisedGlobal(val name: Int, val interfaceName: String, val version: Int)

/** The required globals this connection did not advertise, in requirement order. */
internal fun missingRequiredGlobals(globals: List<AdvertisedGlobal>): List<String> =
    WaylandToolkit.REQUIRED_GLOBALS.filterNot { required -> globals.any { it.interfaceName == required } }

/** The first advertised seat, when the compositor exposes one. */
internal fun List<AdvertisedGlobal>.seatGlobal(): AdvertisedGlobal? =
    firstOrNull { it.interfaceName == "wl_seat" }
