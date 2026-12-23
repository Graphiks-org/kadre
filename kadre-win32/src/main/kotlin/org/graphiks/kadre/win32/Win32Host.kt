package org.graphiks.kadre.win32

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.ExternalSurface
import org.graphiks.kadre.GamepadSource
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

/**
 * Application host for the phase-1 Win32 loop.
 *
 * Native producers only enqueue commands. [dispatchPending] is called by the owner thread after
 * the native pump returns, so application callbacks never run inside a WNDPROC upcall. Window and
 * device commands are provided for the following phases; the wake command is used by this loop.
 */
internal class Win32Host(
    private val onWakeUp: () -> Unit,
) : ApplicationHost {
    override var controlFlow: ControlFlow = ControlFlow.Wait

    private val originNanos: Long = System.nanoTime()
    private val pending: ArrayDeque<Win32HostCommand> = ArrayDeque()

    @Volatile
    var exitRequested: Boolean = false
        private set

    @Volatile
    private var acceptingRequests: Boolean = true

    override fun now(): Duration = (System.nanoTime() - originNanos).nanoseconds

    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> =
        windowCreationFailure("Win32 window creation is implemented in phase 2")

    override fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes,
    ): RequestResult<Window> =
        windowCreationFailure("adopting an existing Win32 surface is not implemented")

    override fun windows(): List<Window> = emptyList()

    override fun window(id: WindowId): Window? = null

    override fun displays(): DisplayTopology? = null

    override fun gamepads(): GamepadSource? = null

    override fun wakeUp() {
        onWakeUp()
    }

    /** Thread-safe so an owner command can release a loop blocked in a native wait. */
    override fun exit() {
        exitRequested = true
        onWakeUp()
    }

    internal fun enqueue(command: Win32HostCommand) {
        if (acceptingRequests) pending.addLast(command)
    }

    /** Drain commands on the loop thread, never from the native callback that produced them. */
    internal fun dispatchPending(application: Application) {
        while (pending.isNotEmpty() && !exitRequested) {
            when (val command = pending.removeFirst()) {
                Win32HostCommand.Wake -> Unit
                is Win32HostCommand.Window -> application.onWindowEvent(command.id, command.event)
                is Win32HostCommand.Device -> application.onDeviceEvent(command.event)
            }
        }
    }

    internal fun finish() {
        acceptingRequests = false
    }

    internal fun clearQueue() {
        pending.clear()
    }

    private fun windowCreationFailure(message: String): RequestResult<Window> {
        if (exitRequested || !acceptingRequests) {
            return RequestResult.Failure(RequestError.Invalid("the event loop is already exiting"))
        }
        return RequestResult.Failure(RequestError.Unsupported(message))
    }
}

internal sealed interface Win32HostCommand {
    data object Wake : Win32HostCommand
    data class Window(val id: WindowId, val event: WindowEvent) : Win32HostCommand
    data class Device(val event: DeviceEvent) : Win32HostCommand
}
