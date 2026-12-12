package org.graphiks.kadre.internal.appkit

import org.graphiks.kadre.application.LifecycleCapabilities
import org.graphiks.kadre.application.LifecycleState
import org.graphiks.kadre.application.MemoryPressureLevel
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.window.WindowAttention
import org.graphiks.kadre.window.WindowId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private typealias AttentionReleaseDispatcher =
    (() -> List<KadreFailure.PlatformFailure>) -> List<KadreFailure.PlatformFailure>

internal interface AppKitLifecycleTarget {
    fun updateLifecycle(state: LifecycleState)

    fun updateLifecycleCapabilities(capabilities: LifecycleCapabilities) = Unit

    fun emitMemoryPressure(level: MemoryPressureLevel) = Unit

    fun detach()
}

/** Coordinates process-wide AppKit ownership without retaining a current Kadre session. */
internal class AppKitProcessBroker(
    private val displayBrokerFactory: () -> AppKitDisplayBroker = {
        AppKitDisplayBroker(KffiAppKitDisplayNative())
    },
    private val memoryPressureNative: AppKitMemoryPressureNative? = null,
    private val exclusiveDisplayBridge: AppKitExclusiveDisplayBridge = UnsupportedAppKitExclusiveDisplayBridge,
    private val exclusiveRecoveryExecutor: AppKitExclusiveExecutor = AppKitExclusiveExecutor { task ->
        task()
        true
    },
) {
    private val lock = Any()
    private val attentionTokens = linkedMapOf<WindowId, AppKitUserAttentionToken>()
    private val nextAttentionOwnerId = AtomicLong(0L)
    private var standaloneOwned = false
    private var standaloneMemoryTarget: AppKitLifecycleTarget? = null
    private val displayBroker = lazy(displayBrokerFactory)
    private val exclusiveDisplayBroker = lazy {
        AppKitExclusiveDisplayBroker(
            bridge = exclusiveDisplayBridge,
            displayBroker = displayBroker.value,
            recoveryExecutor = exclusiveRecoveryExecutor,
        )
    }
    private val memoryPressureBroker = lazy {
        AppKitMemoryPressureBroker(checkNotNull(memoryPressureNative), ::deliverMemoryPressure)
    }

    fun openDisplayPort(): AppKitDisplayPort = displayBroker.value.openPort()

    fun openExclusiveFullscreenPort(
        executor: AppKitExclusiveExecutor,
        windowPort: AppKitExclusiveWindowPort,
    ): AppKitExclusiveFullscreenPort = exclusiveDisplayBroker.value.openPort(executor, windowPort)

    fun memoryPressureAvailability(): FeatureAvailability = synchronized(lock) {
        if (memoryPressureNative == null) {
            FeatureAvailability.Unsupported
        } else {
            memoryPressureBroker.value.activate()
        }
    }

    fun tryAcquireStandalone(
        attentionOwner: AppKitUserAttentionOwner? = null,
    ): StandaloneLease? = synchronized(lock) {
        if (standaloneOwned) return@synchronized null
        standaloneOwned = true
        StandaloneLease(this, attentionOwner)
    }

    fun newUserAttentionOwner(nativeApplication: AppKitNativeApplication): AppKitUserAttentionOwner =
        AppKitUserAttentionOwner(this, nativeApplication, nextAttentionOwnerId.getAndIncrement())

    fun requestUserAttention(
        owner: AppKitUserAttentionOwner,
        windowId: WindowId,
        attention: WindowAttention,
    ): KadreResult<Unit> {
        if (!owner.isOpen()) {
            return KadreResult.Failure(KadreFailure.Closed(org.graphiks.kadre.diagnostics.KadreResourceKind.Host))
        }
        if (attention == WindowAttention.None) {
            return releaseUserAttention(owner, windowId)
        }
        val replaced = synchronized(lock) {
            val previous = attentionTokens[windowId]
            when {
                previous == null -> null
                previous.ownerId == owner.id -> attentionTokens.remove(windowId)
                else -> return KadreResult.Failure(KadreFailure.InvalidRequest("windowId"))
            }
        }
        if (replaced != null && !cancelUserAttention(owner.nativeApplication, replaced.token)) {
            return KadreResult.Failure(userAttentionFailure("cancel-exception"))
        }
        val token = try {
            owner.nativeApplication.requestUserAttention(attention)
        } catch (_: Exception) {
            return KadreResult.Failure(userAttentionFailure("request-exception"))
        } catch (_: LinkageError) {
            return KadreResult.Failure(userAttentionFailure("request-exception"))
        }
        val admitted = synchronized(lock) {
            if (owner.isOpen()) {
                attentionTokens[windowId] = AppKitUserAttentionToken(owner.id, token)
                true
            } else {
                false
            }
        }
        if (admitted) return KadreResult.Success(Unit)
        return if (cancelUserAttention(owner.nativeApplication, token)) {
            KadreResult.Failure(KadreFailure.Closed(org.graphiks.kadre.diagnostics.KadreResourceKind.Host))
        } else {
            KadreResult.Failure(userAttentionFailure("cancel-exception"))
        }
    }

    fun releaseUserAttention(owner: AppKitUserAttentionOwner, windowId: WindowId): KadreResult<Unit> {
        val token = synchronized(lock) {
            attentionTokens[windowId]?.takeIf { it.ownerId == owner.id }?.also { attentionTokens.remove(windowId) }
        } ?: return KadreResult.Success(Unit)
        return if (cancelUserAttention(owner.nativeApplication, token.token)) KadreResult.Success(Unit)
        else KadreResult.Failure(userAttentionFailure("cancel-exception"))
    }

    fun releaseAllUserAttention(owner: AppKitUserAttentionOwner): List<KadreFailure.PlatformFailure> {
        return releaseUserAttentionOwner(owner)
    }

    fun hasUserAttention(owner: AppKitUserAttentionOwner, windowId: WindowId? = null): Boolean =
        synchronized(lock) {
            if (windowId == null) {
                attentionTokens.values.any { it.ownerId == owner.id }
            } else {
                attentionTokens[windowId]?.ownerId == owner.id
            }
        }

    private fun releaseUserAttentionOwner(owner: AppKitUserAttentionOwner): List<KadreFailure.PlatformFailure> {
        val tokens = synchronized(lock) {
            attentionTokens.entries
                .filter { (_, token) -> token.ownerId == owner.id }
                .map { (windowId, token) ->
                    attentionTokens.remove(windowId)
                    token.token
                }
        }
        return tokens.mapNotNull { token ->
            if (cancelUserAttention(owner.nativeApplication, token)) null else userAttentionFailure("cancel-exception")
        }
    }

    private fun releaseStandalone(attentionOwner: AppKitUserAttentionOwner?) {
        synchronized(lock) {
            check(standaloneOwned) { "AppKit standalone ownership is not held" }
            standaloneOwned = false
            standaloneMemoryTarget = null
        }
        attentionOwner?.close()
    }

    internal class StandaloneLease internal constructor(
        private val broker: AppKitProcessBroker,
        private val attentionOwner: AppKitUserAttentionOwner?,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        fun installMemoryTarget(target: AppKitLifecycleTarget) {
            synchronized(broker.lock) {
                check(!closed.get()) { "AppKit standalone lease is closed" }
                check(broker.standaloneOwned) { "AppKit standalone ownership is not held" }
                check(broker.standaloneMemoryTarget == null) { "AppKit standalone memory target is already installed" }
                broker.standaloneMemoryTarget = target
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) broker.releaseStandalone(attentionOwner)
        }
    }

    internal class AppKitUserAttentionOwner internal constructor(
        private val broker: AppKitProcessBroker,
        internal val nativeApplication: AppKitNativeApplication,
        internal val id: Long,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val failureReporter = AtomicReference<((KadreFailure.PlatformFailure) -> Unit)?>(null)
        private val releaseDispatcher = AtomicReference<AttentionReleaseDispatcher?>(null)

        fun isOpen(): Boolean = !closed.get()

        fun installFailureReporter(reporter: (KadreFailure.PlatformFailure) -> Unit) {
            check(failureReporter.compareAndSet(null, reporter)) {
                "AppKit user-attention failure reporter is already installed"
            }
        }

        fun installReleaseDispatcher(dispatcher: AttentionReleaseDispatcher) {
            check(releaseDispatcher.compareAndSet(null, dispatcher)) {
                "AppKit user-attention release dispatcher is already installed"
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (!broker.hasUserAttention(this)) return
            val release = { broker.releaseUserAttentionOwner(this) }
            val failures = releaseDispatcher.get()?.invoke(release) ?: release()
            failures.forEach { failure ->
                try {
                    failureReporter.get()?.invoke(failure)
                } catch (_: Exception) {
                    // Diagnostics cannot destabilise AppKit ownership cleanup.
                } catch (_: LinkageError) {
                    // Diagnostics cannot destabilise AppKit ownership cleanup.
                }
            }
        }
    }

    private data class AppKitUserAttentionToken(
        val ownerId: Long,
        val token: Long,
    )

    private companion object {
        fun userAttentionFailure(code: String): KadreFailure.PlatformFailure = KadreFailure.PlatformFailure(
            KadrePlatform.AppKit,
            "user-attention",
            code,
        )
    }

    private fun cancelUserAttention(nativeApplication: AppKitNativeApplication, token: Long): Boolean = try {
        nativeApplication.cancelUserAttentionRequest(token)
        true
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    private fun deliverMemoryPressure(level: MemoryPressureLevel) {
        val targets = synchronized(lock) {
            if (!standaloneOwned) emptyList() else listOfNotNull(standaloneMemoryTarget)
        }
        targets.forEach { target ->
            try {
                target.emitMemoryPressure(level)
            } catch (_: Exception) {
                // A session may race its terminal teardown after source admission.
            } catch (_: LinkageError) {
                // Diagnostics must not let a failing host callback escape the source owner.
            }
        }
    }
}

internal object ProcessAppKitProcessBroker {
    private val displaySource = KffiAppKitDisplayNative()
    val value: AppKitProcessBroker = AppKitProcessBroker(
        displayBrokerFactory = { AppKitDisplayBroker(displaySource) },
        memoryPressureNative = KffiAppKitMemoryPressureNative,
        exclusiveDisplayBridge = KffiAppKitExclusiveDisplayBridge(displaySource),
    )
}
