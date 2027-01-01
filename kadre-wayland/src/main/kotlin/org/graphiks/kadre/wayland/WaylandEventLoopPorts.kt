package org.graphiks.kadre.wayland

import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kffi.wayland.managed.WaylandClient

/**
 * The display operations the event loop needs, ported so the loop can be driven by fakes in unit
 * tests. [KffiWaylandDisplayOps] is the production adapter over the kffi [WaylandClient]; PR4
 * changes only [flush] to the typed kffi result.
 */
internal interface WaylandDisplayOps {
    val fileDescriptor: Int
    fun prepareRead(): Int
    fun readEvents(): Boolean
    fun cancelRead()
    fun dispatchPending(): Boolean
    fun flush(): Int
    fun hasError(): Boolean
}

/**
 * The host operations the event loop needs, ported so the loop can be driven by fakes in unit
 * tests. [ApplicationHost.controlFlow] and [ApplicationHost.now] are inherited and not
 * redeclared. PR2 reuses these ports for the unwind policy.
 */
internal interface WaylandHostOps : ApplicationHost {
    val exitRequested: Boolean
    fun install()
    fun dispatchQueued(application: Application): Int
    fun dispatchRequests(application: Application): Int
    fun terminate(application: Application)
    fun clearQueue()
    fun drainCloseCommands()
    fun cutOffAndDestroyWindows()
}

/** The production [WaylandDisplayOps]: every member delegates directly to the kffi client. */
internal class KffiWaylandDisplayOps(private val client: WaylandClient) : WaylandDisplayOps {
    override val fileDescriptor: Int get() = client.fileDescriptor
    override fun prepareRead(): Int = client.prepareRead()
    override fun readEvents(): Boolean = client.readEvents()
    override fun cancelRead() = client.cancelRead()
    override fun dispatchPending(): Boolean = client.dispatchPending()
    override fun flush(): Int = client.flush()
    override fun hasError(): Boolean = client.hasError()
}
