package org.graphiks.kadre.wayland

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * Drives the real public [Window.close] path against the preview compositor, one process per
 * invocation.
 *
 * Run through `docker/wayland-preview/run-native-suite.sh` as the `close-marshal` scenario with
 * `WAYLAND_DEBUG=1`: the suite reads this process's log and asserts the wire destruction order
 * against it. This is deliberately not part of `jvmCheck`: a laptop without a compositor must
 * still be able to run the portable tests.
 *
 * Commands:
 * - `close-marshal`: a worker thread closes a decorated window through the public [Window.close]
 *   while the loop waits in [ControlFlow.Wait]. Logical close and handle invalidation are
 *   immediate on the worker thread; the native destruction must be marshalled onto the loop
 *   thread and reach the wire before `PHASE onExit`.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/**
 * Bound for the whole scenario. The suite additionally wraps the process in a host-side
 * `timeout 20s`, so a wedged loop fails here first and the suite never hangs.
 */
private const val WATCHDOG_MILLIS = 10_000L

public fun main(args: Array<String>): Unit {
    when (val scenario = args.getOrElse(0) { "" }) {
        "close-marshal" -> runCloseMarshalScenario()
        else -> {
            System.err.println("unknown command: $scenario (expected close-marshal)")
            exitProcess(2)
        }
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun runCloseMarshalScenario() {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            lateinit var applicationHost: ApplicationHost
            var createdWindow: Window? = null
            var worker: Thread? = null
            var onExitCount = 0

            // Written by the worker thread, read by the loop thread and by main after the join.
            val closeReturned = AtomicBoolean(false)
            val surfaceNullAfterClose = AtomicBoolean(false)
            val workerFailure = AtomicReference<Throwable?>(null)
            val finished = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)

            val loop = toolkit.createEventLoop()
            val application = object : Application {
                override fun onStart(host: ApplicationHost) {
                    applicationHost = host
                    host.controlFlow = ControlFlow.Wait
                    when (val result = host.createWindow(WindowAttributes(decorations = true))) {
                        is RequestResult.Failure -> {
                            verify("window creation for close-marshal", false, result.error.message)
                            host.exit()
                        }

                        is RequestResult.Success -> createdWindow = result.value
                    }
                }

                override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                    if (event !is WindowEvent.Surface || event.event !is SurfaceEvent.Created) return
                    if (worker != null) return
                    val target = createdWindow ?: return
                    // Exactly one worker, started on the first Created: the public close path must
                    // be exercised from a non-loop thread, which is the case the close queue exists
                    // for. Hand-built commands would bypass the registration contract.
                    val newWorker = Thread {
                        try {
                            target.close()
                            surfaceNullAfterClose.set(target.surface.current == null)
                        } catch (thrown: Throwable) {
                            workerFailure.set(thrown)
                        } finally {
                            closeReturned.set(true)
                            println("PHASE close-returned")
                            // Guarantee a later onAboutToWait even when the close's own wake was
                            // already consumed: onAboutToWait exits only once closeReturned is
                            // visible, and this wake is signalled after that flag is set.
                            loop.wakeUp()
                        }
                    }
                    worker = newWorker
                    newWorker.start()
                }

                override fun onAboutToWait(host: ApplicationHost) {
                    if (closeReturned.get()) host.exit()
                }

                override fun onExit(host: ApplicationHost) {
                    println("PHASE onExit")
                    onExitCount++
                }
            }

            val watchdog = Thread {
                try {
                    Thread.sleep(WATCHDOG_MILLIS)
                    if (!finished.get()) {
                        timedOut.set(true)
                        applicationHost.exit()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            watchdog.isDaemon = true
            watchdog.start()
            try {
                loop.runBlocking(application)
            } finally {
                finished.set(true)
                watchdog.interrupt()
                watchdog.join(2_000)
                // Join before loop.close(): the worker's final wakeUp() must not race a closed loop.
                worker?.join(2_000)
                loop.close()
            }
            verify(
                "the first SurfaceEvent.Created starts the close worker",
                worker != null,
            )
            verify(
                "the public Window.close() returns on the worker thread",
                closeReturned.get() && workerFailure.get() == null,
                "closeReturned=${closeReturned.get()} failure=${workerFailure.get()}",
            )
            verify(
                "surface.current is null once close() returns",
                surfaceNullAfterClose.get(),
            )
            verify(
                "onExit runs exactly once",
                onExitCount == 1,
                "onExit=$onExitCount",
            )
            verify(
                "the scenario completes inside the ten-second watchdog",
                !timedOut.get(),
            )
        }
    }
}
