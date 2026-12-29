@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main(args: Array<String>) {
    require(args.size == 1) { "expected one lifecycle scenario" }
    val scenario = args.single()
    val driver = LifecycleDriver(scenario)
    val loop = AppKitToolkit().createEventLoop()
    val failure = try {
        loop.runBlocking(driver)
        null
    } catch (error: Throwable) {
        error
    } finally {
        loop.close()
    }

    when (scenario) {
        "normal", "late-create" -> verify(
            "the scenario does not throw",
            failure == null,
            failure?.toString() ?: "null",
        )
        "exception", "exception-with-cleanup-failure" -> verify(
            "the application failure propagates",
            failure is LifecycleFailure,
            failure?.toString() ?: "null",
        )
        else -> error("unknown lifecycle scenario $scenario")
    }
    verify("onExit runs exactly once", driver.exitCalls == 1, "calls=${driver.exitCalls}")
    verify(
        "onExit runs after the windows are closed",
        driver.windowsAtExit == 0 && driver.surfaceAtExit == false,
        "windows=${driver.windowsAtExit} surface=${driver.surfaceAtExit}",
    )
    val lostOccurrences = driver.journal.count { it == "Lost" }
    verify(
        "exactly one surface Lost is delivered",
        lostOccurrences == 1,
        "journal=${driver.journal}",
    )
    val lostIndex = driver.journal.indexOf("Lost")
    val exitIndex = driver.journal.indexOf("onExit")
    verify(
        "the final surface Lost is delivered before onExit",
        lostIndex >= 0 && exitIndex >= 0 && lostIndex < exitIndex,
        "journal=${driver.journal}",
    )

    val host = driver.host
    val window = driver.window
    verify("the host is present", host != null)
    verify("the window was created", window != null)
    verify(
        "runBlocking closes windows still open at exit",
        host?.windows()?.isEmpty() == true,
        host?.windows()?.size?.toString() ?: "null",
    )
    verify(
        "the host purges the closed window",
        host != null && window != null && host.window(window.id) == null,
        window?.let { host?.window(it.id)?.toString() } ?: "null",
    )
    val afterClose = window?.chrome?.setPosition(LogicalPosition(10.0, 10.0))
    verify(
        "the remaining window is really closed",
        afterClose is RequestResult.Failure && afterClose.error is RequestError.Invalid,
        afterClose?.toString() ?: "null",
    )
    if (scenario == "late-create") {
        val late = driver.lateCreate
        verify(
            "creation after exit reports Invalid",
            late is RequestResult.Failure && late.error is RequestError.Invalid,
            late?.toString() ?: "null",
        )
    }
    if (scenario == "exception-with-cleanup-failure") {
        verify(
            "the cleanup failure is suppressed into the application failure",
            failure?.suppressedExceptions?.any { it is CleanupFailure } == true,
            failure?.suppressedExceptions?.toString() ?: "null",
        )
    }

    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private class LifecycleDriver(
    private val scenario: String,
) : Application {
    var host: ApplicationHost? = null
        private set

    var window: Window? = null
        private set

    var exitCalls: Int = 0
        private set

    var windowsAtExit: Int? = null
        private set

    var surfaceAtExit: Boolean? = null
        private set

    var lateCreate: RequestResult<Window>? = null
        private set

    /** Ordered callback journal: Created/Lost window events and the onExit marker. */
    val journal = mutableListOf<String>()

    override fun onStart(host: ApplicationHost) {
        this.host = host
        host.controlFlow = ControlFlow.Poll
        window = host.createWindow(
            WindowAttributes(
                title = "kadre appkit lifecycle",
                size = LogicalSize(320.0, 240.0),
                visible = true,
            ),
        ).getOrNull()
        check(window != null) { "the lifecycle window was not created" }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (scenario.startsWith("exception")) throw LifecycleFailure("expected lifecycle failure")
        host.exit()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        when ((event as? WindowEvent.Surface)?.event) {
            is SurfaceEvent.Created -> journal += "Created"
            SurfaceEvent.Lost -> journal += "Lost"
            else -> Unit
        }
    }

    override fun onExit(host: ApplicationHost) {
        journal += "onExit"
        exitCalls++
        windowsAtExit = host.windows().size
        surfaceAtExit = window?.surface?.current != null
        if (scenario == "late-create") {
            lateCreate = host.createWindow(
                WindowAttributes(
                    title = "kadre appkit late window",
                    size = LogicalSize(160.0, 120.0),
                ),
            )
        }
        if (scenario == "exception-with-cleanup-failure") {
            throw CleanupFailure("expected cleanup failure")
        }
    }
}

private class LifecycleFailure(message: String) : RuntimeException(message)

private class CleanupFailure(message: String) : RuntimeException(message)
