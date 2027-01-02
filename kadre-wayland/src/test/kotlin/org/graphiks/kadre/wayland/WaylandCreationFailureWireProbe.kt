package org.graphiks.kadre.wayland

import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes

/**
 * Child-process wire probe for the `creation-failure` scenario of [WaylandDecorationDriver].
 *
 * Run by the parent scenario with `WAYLAND_DEBUG=1` and its output redirected to a log: the parent
 * reads that log to prove the `activateOnShow = false` refusal created no window proxy at all
 * (nothing appears before [ACTIVATION_REFUSAL_MARKER]), and that the exclusive-fullscreen refusal
 * destroyed every proxy it had already created, in order, before the `PHASE post-close-turn`
 * marker, and that the connection survived. Any failed [check] exits non-zero, which the parent
 * reports as a failure.
 */
public object WaylandCreationFailureWireProbe {

    /**
     * Printed on stdout once the `activateOnShow = false` refusal has returned. The parent
     * scenario asserts that no window proxy (`wl_surface`, `xdg_surface`, `xdg_toplevel`,
     * `zxdg_toplevel_decoration_v1`) appears in the wire log before this marker, which proves
     * the refusal happened before any native resource was created.
     */
    public const val ACTIVATION_REFUSAL_MARKER: String = "KADRE-PROBE activation-refused"

    @JvmStatic
    public fun main(args: Array<String>): Unit {
        when (val connected = WaylandToolkit.connect()) {
            is RequestResult.Failure -> {
                System.err.println("kadre: ${connected.error.message}")
                exitProcess(2)
            }

            is RequestResult.Success -> connected.value.use { toolkit ->
                val application = object : Application {
                    override fun onStart(host: ApplicationHost) {
                        host.controlFlow = ControlFlow.WaitUntil(host.now() + 16.milliseconds)
                        // Refused in the host before the first proxy exists: nothing may reach
                        // the wire for this request.
                        val activationRefused = host.createWindow(
                            WindowAttributes(activateOnShow = false),
                        )
                        check(activationRefused is RequestResult.Failure)
                        check(activationRefused.error is RequestError.Unsupported)
                        println(ACTIVATION_REFUSAL_MARKER)

                        val refused = host.createWindow(
                            WindowAttributes(
                                appId = "org.graphiks.kadre.creation-failure",
                                decorations = true,
                                fullscreen = FullscreenMode.Exclusive(),
                            ),
                        )
                        check(refused is RequestResult.Failure)
                        check(refused.error is RequestError.Unsupported)
                        val valid = host.createWindow(WindowAttributes(decorations = false))
                        check(valid is RequestResult.Success)
                        valid.value.close()
                    }

                    override fun onAboutToWait(host: ApplicationHost) {
                        println("PHASE post-close-turn")
                        host.exit()
                    }
                }
                val loop = toolkit.createEventLoop()
                try {
                    loop.runBlocking(application)
                } finally {
                    loop.close()
                }
            }
        }
    }
}
