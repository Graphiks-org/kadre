package org.graphiks.kadre.wayland

import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes

/**
 * Child-process wire probe for the `creation-failure` scenario of [WaylandDecorationDriver].
 *
 * Run by the parent scenario with `WAYLAND_DEBUG=1` and its output redirected to a log: the parent
 * reads that log to prove the refused creation destroyed every proxy it had already created, in
 * order, and that the connection survived. Any failed [check] exits non-zero, which the parent
 * reports as a failure.
 */
public object WaylandCreationFailureWireProbe {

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
