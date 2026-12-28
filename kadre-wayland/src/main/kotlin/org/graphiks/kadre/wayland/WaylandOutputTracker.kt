package org.graphiks.kadre.wayland

import java.util.concurrent.ConcurrentLinkedQueue
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandOutput
import org.graphiks.kffi.wayland.managed.WaylandOutputState
import org.graphiks.kffi.wayland.managed.WaylandRegistry
import org.graphiks.kffi.wayland.managed.WaylandRegistryListener
import org.graphiks.kffi.wayland.managed.WaylandWindowingException

/** The kind of one raw output event, recorded by an upcall and processed on the loop thread. */
internal enum class RawOutputEventKind {
    GLOBAL_ADDED,
    GLOBAL_REMOVED,
    STATE_DELIVERED,
}

/**
 * One raw output event. Registry upcalls record the numeric global name, the kind, and for an
 * addition its advertised version; the state upcall additionally carries the immutable snapshot
 * kffi builds inside its own upcall. Nothing here ever binds, roundtrips or closes a native object.
 */
internal class RawOutputEvent(
    val kind: RawOutputEventKind,
    val globalName: Int,
    val state: WaylandOutputState?,
    val advertisedVersion: Int? = null,
)

/** A revocable registration, adapted from the kffi listener handles. */
internal fun interface Revocable {
    fun revoke()
}

/** One bound output, abstracted so the tracker can be driven by fakes in unit tests. */
internal interface BoundOutput {
    fun addStateListener(listener: (WaylandOutputState) -> Unit): Revocable
    fun close()
}

/**
 * Tracks the compositor's outputs for the whole lifetime of a connection.
 *
 * The registry listener stays installed from before the initial roundtrip until [close]. Every
 * upcall — registry or output state — only appends to the queue and wakes the event loop; all
 * binding, roundtripping, closing and publishing happens when the loop thread drains the queue,
 * outside native dispatch. Each drained batch publishes one immutable [WaylandDisplays] before
 * the coalesced [DisplayEvent]s are returned, so a topology already handed out never changes.
 *
 * A numeric global name is not an identity: the compositor may reuse it after a removal. An
 * addition is therefore bound only when no removal of the same name is still queued behind it,
 * and an addition processed after its removal starts a fresh binding with a fresh [MonitorId].
 */
internal class WaylandOutputTracker(
    private val bindOutput: (name: Int, maxVersion: Int) -> BoundOutput?,
    private val roundtrip: () -> Boolean,
    private val reportFailure: (String) -> Unit,
) {

    private class Entry(
        val output: BoundOutput,
        var listener: Revocable?,
        var id: MonitorId?,
        var snapshot: MonitorSnapshot?,
    )

    private val queue = ConcurrentLinkedQueue<RawOutputEvent>()
    private val entries = LinkedHashMap<Int, Entry>()
    private val removedSnapshots = mutableMapOf<MonitorId, MonitorSnapshot>()
    private var delivered: Map<MonitorId, MonitorSnapshot> = emptyMap()
    private var nextIdentity = 1
    private var hadFailure = false

    @Volatile
    private var wakeUp: () -> Unit = {}

    @Volatile
    internal var topology: WaylandDisplays = WaylandDisplays(emptyList())
        private set

    private var registryListener: WaylandRegistryListener? = null

    /** Records an announced output global. Called from the registry upcall: enqueue and wake only. */
    internal fun enqueueGlobalAdded(globalName: Int, advertisedVersion: Int = MAX_OUTPUT_VERSION) {
        queue.add(RawOutputEvent(RawOutputEventKind.GLOBAL_ADDED, globalName, null, advertisedVersion))
        wakeUp()
    }

    /** Records a removed global. Called from the registry upcall: enqueue and wake only. */
    internal fun enqueueGlobalRemoved(globalName: Int) {
        queue.add(RawOutputEvent(RawOutputEventKind.GLOBAL_REMOVED, globalName, null))
        wakeUp()
    }

    /** Records one delivered output state. Called from the state upcall: enqueue and wake only. */
    internal fun enqueueState(globalName: Int, state: WaylandOutputState) {
        queue.add(RawOutputEvent(RawOutputEventKind.STATE_DELIVERED, globalName, state))
        wakeUp()
    }

    /** Installs the loop's wakeup; the upcalls call it on every recorded event. */
    internal fun installWakeUp(wakeUp: () -> Unit) {
        this.wakeUp = wakeUp
        if (queue.isNotEmpty()) wakeUp()
    }

    /**
     * Installs the persistent registry listener. Output announcements are filtered by interface
     * name; removals carry only the numeric name, so every removal is recorded and the ones that
     * match no bound output are ignored when drained.
     */
    internal fun installRegistryListener(registry: WaylandRegistry) {
        registryListener = registry.addGlobalsListener(
            onGlobal = { name, interfaceName, version ->
                if (interfaceName == "wl_output") enqueueGlobalAdded(name, version)
            },
            onGlobalRemove = { name -> enqueueGlobalRemoved(name) },
            onFailure = { throwable ->
                reportFailure(throwable.message ?: "the Wayland registry listener failed")
            },
        )
    }

    /**
     * Drains the events recorded since the listener was installed and adopts the resulting
     * topology as the delivered baseline. Outputs present at connection produce no `Added`
     * events: no application callback exists yet, and they are simply there in the first
     * `displays()` call.
     *
     * @throws WaylandWindowingException when any bind or roundtrip failed: a connection that
     * could not resolve its initial outputs must not start on a partial topology.
     */
    internal fun drainInitial() {
        drain()
        if (hadFailure) {
            throw WaylandWindowingException("the initial Wayland output resolution failed")
        }
        delivered = currentSnapshots().associateBy { it.id }
    }

    /**
     * Drains one batch on the loop thread and returns the net display events against the last
     * delivered topology. A failed bind or roundtrip is reported and leaves the last good
     * topology and baseline untouched; it never throws here and never emits a partial event.
     */
    internal fun drainBatch(): List<DisplayEvent> {
        drain()
        val current = currentSnapshots()
        val events = coalesce(delivered, current)
        delivered = current.associateBy { it.id }
        removedSnapshots.clear()
        return events
    }

    /** Revokes the registry listener and releases every bound output; idempotent. */
    internal fun close() {
        registryListener?.revoke()
        registryListener = null
        for (entry in entries.values) {
            entry.listener?.revoke()
            entry.output.close()
        }
        entries.clear()
        queue.clear()
    }

    private fun drain() {
        hadFailure = false
        while (true) {
            val event = queue.poll() ?: break
            when (event.kind) {
                RawOutputEventKind.GLOBAL_ADDED -> processAdded(
                    event.globalName,
                    event.advertisedVersion ?: MAX_OUTPUT_VERSION,
                )
                RawOutputEventKind.GLOBAL_REMOVED -> processRemoved(event.globalName)
                RawOutputEventKind.STATE_DELIVERED -> {
                    val state = event.state
                    if (state != null) processState(event.globalName, state)
                }
            }
        }
        publish()
    }

    private fun processAdded(globalName: Int, advertisedVersion: Int) {
        if (entries.containsKey(globalName)) return
        // A removal still queued behind this addition retracts it: the global went away before
        // it was ever bound, and binding a name the compositor already dropped would either
        // fail or resurrect a stale output.
        if (queue.any { it.kind == RawOutputEventKind.GLOBAL_REMOVED && it.globalName == globalName }) return

        val output = try {
            bindOutput(globalName, minOf(advertisedVersion, MAX_OUTPUT_VERSION))
        } catch (failure: WaylandWindowingException) {
            reportFailure(failure.message ?: "failed to bind 'wl_output' global $globalName")
            hadFailure = true
            return
        }
        if (output == null) {
            // The bind refreshes the registry with its own roundtrip first: the global may have
            // been removed while that refresh dispatched. A removal queued in the meantime
            // retracts the addition quietly; anything else is a real failure.
            if (queue.any { it.kind == RawOutputEventKind.GLOBAL_REMOVED && it.globalName == globalName }) return
            reportFailure("failed to bind 'wl_output' global $globalName")
            hadFailure = true
            return
        }

        val entry = Entry(output, null, null, null)
        entries[globalName] = entry
        // The listener goes on before the roundtrip so a done dispatched by that roundtrip is
        // recorded rather than lost; it is only enqueued here, never processed inside the upcall.
        entry.listener = output.addStateListener { state -> enqueueState(globalName, state) }
        if (!roundtrip()) {
            entry.listener?.revoke()
            output.close()
            entries.remove(globalName)
            reportFailure("wl_display roundtrip failed while resolving 'wl_output' global $globalName")
            hadFailure = true
        }
    }

    private fun processState(globalName: Int, state: WaylandOutputState) {
        val entry = entries[globalName] ?: return
        // The identity is assigned at the first done and never changes for this binding; a name
        // reused after a removal is a new entry and therefore a new identity.
        val id = entry.id ?: MonitorId("wayland-output-${nextIdentity++}").also { entry.id = it }
        entry.snapshot = state.toMonitorSnapshot(id)
    }

    private fun processRemoved(globalName: Int) {
        // Unknown removals — a global that was never bound, or already retracted — are ignored
        // and record nothing, so they cannot poison a later addition of the same name.
        val entry = entries.remove(globalName) ?: return
        entry.listener?.revoke()
        // close() releases the proxy with wl_output.release on v3+ and falls back to a local
        // destroy below that; the compositor has already dropped the global.
        entry.output.close()
        val snapshot = entry.snapshot ?: return
        removedSnapshots[snapshot.id] = snapshot
    }

    private fun currentSnapshots(): List<MonitorSnapshot> = entries.values.mapNotNull { it.snapshot }

    private fun publish() {
        val snapshots = currentSnapshots()
        // Republish only on change: a batch that moved nothing keeps handing out the same instance.
        if (snapshots != topology.monitors()) topology = WaylandDisplays(snapshots)
    }

    /**
     * Net transitions per monitor identity between the last delivered topology and this batch's
     * final one. Additions and changes follow bind order, removals follow the previously
     * delivered order, and the additions and changes are emitted before the removals.
     */
    private fun coalesce(
        delivered: Map<MonitorId, MonitorSnapshot>,
        current: List<MonitorSnapshot>,
    ): List<DisplayEvent> {
        val events = mutableListOf<DisplayEvent>()
        val currentIds = current.mapTo(HashSet()) { it.id }
        for (snapshot in current) {
            val previous = delivered[snapshot.id]
            when {
                previous == null -> events += DisplayEvent.Added(snapshot)
                previous != snapshot -> events += DisplayEvent.Changed(snapshot)
            }
        }
        for ((id, previous) in delivered) {
            if (id !in currentIds) {
                events += DisplayEvent.Removed(removedSnapshots[id] ?: previous)
            }
        }
        return events
    }

    internal companion object {
        /** Outputs are bound at most at v4: name and description arrive with it. */
        private const val MAX_OUTPUT_VERSION = 4

        /**
         * Builds the tracker on a live connection and installs the persistent registry listener.
         * The caller must do this before the initial roundtrip so no announcement is missed.
         */
        fun connect(client: WaylandClient, reportFailure: (String) -> Unit): WaylandOutputTracker {
            val tracker = WaylandOutputTracker(
                bindOutput = { name, version ->
                    client.bindOutput(name, maxVersion = version)?.let { output ->
                        KffiBoundOutput(output, reportFailure)
                    }
                },
                roundtrip = client::roundtrip,
                reportFailure = reportFailure,
            )
            tracker.installRegistryListener(client.registry)
            return tracker
        }
    }
}

/** Adapts one kffi [WaylandOutput] to the [BoundOutput] port. */
private class KffiBoundOutput(
    private val output: WaylandOutput,
    private val reportFailure: (String) -> Unit,
) : BoundOutput {
    override fun addStateListener(listener: (WaylandOutputState) -> Unit): Revocable {
        val handle = output.addListener(
            onState = listener,
            onFailure = { throwable ->
                reportFailure(throwable.message ?: "the Wayland output listener failed")
            },
        )
        return Revocable { handle.revoke() }
    }

    override fun close() {
        output.close()
    }
}
