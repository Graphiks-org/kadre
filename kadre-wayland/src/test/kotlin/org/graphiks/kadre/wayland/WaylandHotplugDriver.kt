package org.graphiks.kadre.wayland

import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * Drives the real Wayland backend through one output hotplug cycle inside a compositor: output
 * creation, an integer scale change, removal, and replug.
 *
 * Run from the Linux preview container through docker/wayland-preview/run-test-main.sh with the
 * command `hotplug`. This is deliberately not part of `jvmCheck`: a laptop without a compositor
 * must still be able to run the portable tests. Sway commands are issued from onAboutToWait only,
 * never from inside an event callback, and every step is verified against the delivered events
 * and the published topology, never against IPC geometry.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

private enum class HotplugPhase {
    Started,
    Added,
    Changed,
    Removed,
    Done,
}

private val FRAME_BUDGET = 16.milliseconds
private val CYCLE_DEADLINE = 10.seconds

public fun main(args: Array<String>) {
    when (args.getOrElse(0) { "" }) {
        "hotplug" -> runHotplugCycle()
        else -> {
            System.err.println("unknown command: ${args.getOrElse(0) { "" }}")
            exitProcess(2)
        }
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun runHotplugCycle() {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
            exitProcess(2)
        }
        is RequestResult.Success -> connected.value.use { toolkit ->
            verify("toolkit claims display hotplug", toolkit.supports(Capability.DISPLAY_HOTPLUG))
            val application = HotplugApplication()
            val loop = toolkit.createEventLoop()
            try {
                loop.runBlocking(application)
            } finally {
                loop.close()
            }
            application.verifyFinalState()
        }
    }
}

private class HotplugApplication : Application {

    private var host: ApplicationHost? = null
    private var phase = HotplugPhase.Started
    private var deadline: Duration = Duration.ZERO
    private var pendingCommand: String? = null

    private var addedId: MonitorId? = null
    private var addedName: String? = null
    private var addedEvents = 0
    private var changedEvents = 0
    private var removedEvents = 0
    private var lostEvents = 0

    override fun onStart(host: ApplicationHost) {
        this.host = host
        deadline = host.now() + CYCLE_DEADLINE
        rearm(host)
        verify(
            "every monitor carries a non-null identity at start",
            host.displays()?.monitors()?.all { it.id != null } == true,
        )
        verify("the initial topology is non-empty", host.displays()?.monitors()?.isNotEmpty() == true)
        // A live window makes the "removal does not lose the surface" assertion meaningful.
        val created = host.createWindow(WindowAttributes(decorations = false))
        verify("a window is created before the cycle", created is RequestResult.Success, created.toString())
        // Outputs present at connection are the delivered baseline and produce no Added events.
        pendingCommand = "create_output"
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        val host = host ?: return
        when (event) {
            is DisplayEvent.Added -> onAdded(host, event)
            is DisplayEvent.Changed -> onChanged(host, event)
            is DisplayEvent.Removed -> onRemoved(host, event)
            else -> Unit
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if ((event as? WindowEvent.Surface)?.event is SurfaceEvent.Lost) lostEvents++
    }

    override fun onAboutToWait(host: ApplicationHost) {
        rearm(host)
        if (host.now() >= deadline) {
            verify("the hotplug cycle completes before the ten-second deadline", false, "phase=$phase")
            host.exit()
            return
        }
        val command = pendingCommand ?: return
        pendingCommand = null
        // Sway commands are issued only from here, on the loop thread, between event batches.
        try {
            SwayIpc.command(command)
            verify("the sway command succeeds: $command", true)
        } catch (throwable: Throwable) {
            verify("the sway command succeeds: $command", false, throwable.message ?: "$throwable")
            host.exit()
        }
    }

    private fun onAdded(host: ApplicationHost, event: DisplayEvent.Added) {
        addedEvents++
        // MonitorSnapshot.id is non-nullable by contract; the nullable-significant identity
        // checks live at Monitor level in onStart and in the conformance driver.
        val id = event.monitor.id
        verify(
            "the topology already contains the added monitor when the event is delivered",
            host.displays()?.monitors()?.any { it.id == id } == true,
        )
        when (phase) {
            HotplugPhase.Started -> {
                addedId = id
                val name = event.monitor.name
                addedName = name
                verify("the added monitor carries its compositor name", name != null, "name=$name")
                phase = HotplugPhase.Added
                if (name != null) pendingCommand = "output $name scale 2"
            }
            HotplugPhase.Removed -> {
                // Replug: the compositor may reuse the numeric global name and the output name;
                // the identity must still be fresh.
                verify(
                    "a replugged output receives a fresh identity",
                    id != addedId,
                    "old=$addedId new=$id",
                )
                phase = HotplugPhase.Done
                host.exit()
            }
            else -> verify("no output is added during $phase", false, "id=$id")
        }
    }

    private fun onChanged(host: ApplicationHost, event: DisplayEvent.Changed) {
        changedEvents++
        if (event.monitor.id != addedId) {
            verify("no output changes outside the added output", false, "id=${event.monitor.id}")
            return
        }
        when (phase) {
            HotplugPhase.Added -> {
                // A settling change before the requested scale arrived is recorded, not a failure;
                // the run advances on the changed state it asked for.
                if (event.monitor.scale.value == 2.0) {
                    verify(
                        "the topology already carries the new scale when the event is delivered",
                        host.displays()?.monitors()?.any { it.id == addedId && it.scale.value == 2.0 } == true,
                    )
                    phase = HotplugPhase.Changed
                    val name = addedName
                    if (name != null) pendingCommand = "output $name disable"
                }
            }
            HotplugPhase.Changed -> Unit // settling changes after the request are recorded, not failures
            else -> verify("no output changes during $phase", false, "id=${event.monitor.id}")
        }
    }

    private fun onRemoved(host: ApplicationHost, event: DisplayEvent.Removed) {
        removedEvents++
        when (phase) {
            HotplugPhase.Changed -> {
                verify("the removed monitor is the added one", event.monitor.id == addedId, "id=${event.monitor.id}")
                verify(
                    "the removed event carries the last known state",
                    event.monitor.scale.value == 2.0,
                    "scale=${event.monitor.scale.value}",
                )
                verify(
                    "the topology no longer contains the removed monitor",
                    host.displays()?.monitors()?.none { it.id == addedId } == true,
                )
                phase = HotplugPhase.Removed
                pendingCommand = "create_output"
            }
            else -> verify("no output is removed during $phase", false, "id=${event.monitor.id}")
        }
    }

    private fun rearm(host: ApplicationHost) {
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
    }

    fun verifyFinalState() {
        verify("exactly two outputs were added across the cycle", addedEvents == 2, "added=$addedEvents")
        verify("the scale change was delivered", changedEvents >= 1, "changed=$changedEvents")
        verify("exactly one output was removed", removedEvents == 1, "removed=$removedEvents")
        verify("no surface was lost during the cycle", lostEvents == 0, "lost=$lostEvents")
        verify("the cycle reached its final phase", phase == HotplugPhase.Done, "phase=$phase")
    }
}
