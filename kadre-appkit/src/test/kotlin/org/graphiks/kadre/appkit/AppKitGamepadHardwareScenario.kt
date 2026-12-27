@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.GamepadInfo

/**
 * Manual opt-in hardware scenario for the AppKit gamepad backend.
 *
 * Runs the PRODUCTION toolkit against a real GameController monitor for a bounded window and prints
 * what the backend observes: connected pads with their recognized button/axis counts, then every
 * device event delivered while a human presses controls. A human compares the printed events with
 * the physical presses (A -> SOUTH, shoulders -> bumpers, stick Y positive up, and so on). Nothing
 * here is asserted about hardware: with no pad connected it reports RESULT no-gamepad, and the
 * automated test only checks that the scenario ran and reported honestly. CI never sets the opt-in
 * and must not claim hardware proof from the fake-native tests.
 */
fun main() {
    if (System.getProperty("os.name")?.startsWith("Mac OS") != true ||
        System.getenv("KADRE_APPKIT_GAMEPAD_HARDWARE") != "1" ||
        !appKitIsMacOs13OrLater()
    ) {
        println("RESULT skipped: hardware scenario requires macOS 13+ and KADRE_APPKIT_GAMEPAD_HARDWARE=1")
        return
    }

    val application = HardwareScenarioApplication()
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    val failure = try {
        loop.runBlocking(application)
        null
    } catch (error: Throwable) {
        error
    } finally {
        loop.close()
    }
    if (failure != null) {
        println("RESULT failed: ${failure::class.qualifiedName}: ${failure.message}")
        exitProcess(1)
    }

    val infos = application.infosAtStart.orEmpty()
    println("pads visible during onStart: ${infos.size}")
    infos.forEach { info ->
        println("  pad ${info.id.raw}: name=${info.name} buttons=${info.buttonCount} axes=${info.axisCount}")
    }
    println("device events delivered during the observation window: ${application.deviceEvents.size}")
    application.deviceEvents.take(MAX_PRINTED_EVENTS).forEach { event -> println("  $event") }
    if (application.deviceEvents.size > MAX_PRINTED_EVENTS) {
        println("  ... ${application.deviceEvents.size - MAX_PRINTED_EVENTS} more events not printed")
    }
    if (infos.isEmpty() && application.deviceEvents.isEmpty()) {
        println("RESULT no-gamepad: no controller was connected; nothing about hardware is validated")
    } else {
        println("RESULT ok: scenario ran; a human must compare the printed events with physical presses")
    }
}

private const val MAX_PRINTED_EVENTS = 200

private class HardwareScenarioApplication : Application {
    var infosAtStart: List<GamepadInfo>? = null
    val deviceEvents = mutableListOf<DeviceEvent>()
    private var host: ApplicationHost? = null
    private var startedAtNanos = 0L

    override fun onStart(host: ApplicationHost) {
        this.host = host
        startedAtNanos = System.nanoTime()
        infosAtStart = host.gamepads()?.gamepads()
        // Bounded observation window: live input wakes the loop earlier; the deadline bounds it.
        host.controlFlow = ControlFlow.WaitUntil(host.now() + OBSERVATION_WINDOW.seconds)
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        deviceEvents += event
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (System.nanoTime() - startedAtNanos >= OBSERVATION_WINDOW_NANOS) {
            host.exit()
        }
    }

    private companion object {
        const val OBSERVATION_WINDOW = 6L
        const val OBSERVATION_WINDOW_NANOS = 6_000_000_000L
    }
}
