@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.util.concurrent.ConcurrentHashMap
import org.graphiks.kffi.objc.GCInputButtonA
import org.graphiks.kffi.objc.GCInputButtonB
import org.graphiks.kffi.objc.GCInputButtonHome
import org.graphiks.kffi.objc.GCInputButtonMenu
import org.graphiks.kffi.objc.GCInputButtonOptions
import org.graphiks.kffi.objc.GCInputButtonX
import org.graphiks.kffi.objc.GCInputButtonY
import org.graphiks.kffi.objc.GCInputDirectionPad
import org.graphiks.kffi.objc.GCInputLeftShoulder
import org.graphiks.kffi.objc.GCInputLeftThumbstick
import org.graphiks.kffi.objc.GCInputLeftThumbstickButton
import org.graphiks.kffi.objc.GCInputLeftTrigger
import org.graphiks.kffi.objc.GCInputRightShoulder
import org.graphiks.kffi.objc.GCInputRightThumbstick
import org.graphiks.kffi.objc.GCInputRightThumbstickButton
import org.graphiks.kffi.objc.GCInputRightTrigger
import org.graphiks.kffi.objc.NSOperatingSystemVersion
import org.graphiks.kffi.objc.NSProcessInfo
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.GameControllerDevice
import org.graphiks.kffi.objc.managed.GameControllerDeviceId
import org.graphiks.kffi.objc.managed.GameControllerLifecycleEvent
import org.graphiks.kffi.objc.managed.GameControllerMonitor
import org.graphiks.kffi.objc.managed.GameControllerPhysicalInput
import org.graphiks.kffi.objc.managed.GameControllerPhysicalInputObservation
import org.graphiks.kffi.objc.managed.GameControllerProfile

/**
 * The GameController physical-input callback requires macOS 13; availability annotations are not a
 * runtime gate. Pre-13 the backend reports no gamepad capability and opens no native factory.
 */
internal fun appKitIsMacOs13OrLater(): Boolean = autoreleasePool {
    NSProcessInfo(NSProcessInfo.processInfo()).isOperatingSystemAtLeastVersion(
        NSOperatingSystemVersion(13L, 0L, 0L),
    )
}

/**
 * Opaque native controller identity.
 *
 * Only equality matters: the production adapter wraps the kffi [GameControllerDeviceId], whose raw
 * value is internal to kffi, and fakes wrap their own tokens. The kadre manager never reads the
 * key; it allocates the portable [org.graphiks.kadre.GamepadId] itself.
 */
internal class AppKitGamepadNativeId internal constructor(internal val key: Any) {
    override fun equals(other: Any?): Boolean =
        other is AppKitGamepadNativeId && key == other.key

    override fun hashCode(): Int = key.hashCode()

    override fun toString(): String = "AppKitGamepadNativeId(${Integer.toHexString(hashCode())})"
}

/** The semantic mapping a native controller profile advertises. */
internal enum class AppKitNativeGamepadProfile {
    STANDARD,
    NATIVE,
}

/** Detached controller metadata copied out of the native callback. */
internal data class AppKitNativeGamepadDescriptor(
    val vendorName: String?,
    val profile: AppKitNativeGamepadProfile,
)

/** A detached controller projection: opaque id, metadata and the initial input snapshot. */
internal data class AppKitNativeGamepad(
    val id: AppKitGamepadNativeId,
    val descriptor: AppKitNativeGamepadDescriptor,
    val initialInputs: List<AppKitNativeInput>,
)

/** Detached lifecycle notifications delivered by [AppKitGamepadNativeOpener.open]. */
internal sealed interface AppKitNativeLifecycle {
    data class Connected(val gamepad: AppKitNativeGamepad) : AppKitNativeLifecycle

    data class Disconnected(val id: AppKitGamepadNativeId) : AppKitNativeLifecycle
}

/** A detached physical-input update for one opaque native controller identity. */
internal data class AppKitNativeInputEvent(
    val id: AppKitGamepadNativeId,
    val input: AppKitNativeInput,
)

/** One closeable physical-input observation owned by the native bridge. */
internal interface AppKitNativeInputObservation : AutoCloseable {
    override fun close()
}

/**
 * The native GameController session behind one manager.
 *
 * The kffi monitor registers controllers that were already connected when it opened WITHOUT
 * emitting a [AppKitNativeLifecycle.Connected] event — only notifications arriving during its
 * initialization are delivered as callbacks — so the session exposes a [controllers] snapshot that
 * the manager enumerates at initialization. Live connections and disconnections arrive as
 * [AppKitNativeLifecycle] callbacks, and per-controller input observations are installed through
 * [observeInput].
 */
internal interface AppKitGamepadNativeSession : AutoCloseable {
    /** Snapshot of the controllers the native session already tracks, detached like callbacks. */
    fun controllers(): List<AppKitNativeGamepad>

    /**
     * Installs live input observation. Returns null when the controller exposes no physical input
     * or disappears before installation; the lifecycle disconnect remains responsible for teardown.
     * Unexpected native failures are thrown so the manager can record and rethrow them at close.
     *
     * @throws IllegalStateException if a concurrent native close interrupts installation.
     */
    fun observeInput(
        id: AppKitGamepadNativeId,
        onInput: (AppKitNativeInputEvent) -> Unit,
    ): AppKitNativeInputObservation?

    override fun close()
}

/**
 * Opens a native session. Live lifecycle notifications go to [onLifecycle]; controllers already
 * connected at open time are enumerated through [AppKitGamepadNativeSession.controllers].
 */
internal fun interface AppKitGamepadNativeOpener {
    fun open(onLifecycle: (AppKitNativeLifecycle) -> Unit): AppKitGamepadNativeSession
}

/**
 * A detached physical-control snapshot copied out of the native callback.
 *
 * [nativeNames] are the exact GameController element names currently associated with the element,
 * copied into Kotlin strings inside the native autorelease pool, so no borrowed pointer escapes the
 * adapter. The mapper decides from these names whether the input is a recognized standard control.
 */
internal sealed interface AppKitNativeInput {
    val nativeNames: Set<String>

    /** A digital button; [value] is its analog level and [pressed] its digital state. */
    data class Button(
        override val nativeNames: Set<String>,
        val value: Float,
        val pressed: Boolean,
    ) : AppKitNativeInput

    /** A pure analog axis. */
    data class Axis(
        override val nativeNames: Set<String>,
        val value: Float,
    ) : AppKitNativeInput

    /** A two-axis direction pad or thumbstick; both axes are positive up/right natively. */
    data class DirectionPad(
        override val nativeNames: Set<String>,
        val x: Float,
        val y: Float,
    ) : AppKitNativeInput

    /** An element the adapter could not classify; always ignored by the mapper. */
    data class Other(
        override val nativeNames: Set<String>,
        val analog: Boolean,
    ) : AppKitNativeInput
}

/** Creates the loop's gamepad manager, or null without opening any native factory pre-13. */
internal fun interface AppKitGamepadFactory {
    fun create(onWakeUp: () -> Unit): AppKitGamepadManager?
}

/** The factory existing native scenario drivers use: no gamepad manager at all. */
internal object NoAppKitGamepadFactory : AppKitGamepadFactory {
    override fun create(onWakeUp: () -> Unit): AppKitGamepadManager? = null
}

/**
 * The production gamepad factory.
 *
 * The macOS 13+ gate is checked before anything native is opened, so pre-13 systems get no manager
 * and no native factory. Name resolution runs inside the manager after the session opened, because
 * creating the monitor is what loads the GameController framework whose `GCInput*` symbols are
 * resolved.
 */
internal class AppKitKffiGamepadFactory(
    private val isMacOs13OrLater: () -> Boolean = ::appKitIsMacOs13OrLater,
    private val opener: AppKitGamepadNativeOpener = KffiAppKitGamepadNativeOpener,
    private val resolveNames: () -> Map<AppKitNativeControlName, String> =
        KffiAppKitGamepadNativeNames::resolve,
) : AppKitGamepadFactory {
    override fun create(onWakeUp: () -> Unit): AppKitGamepadManager? {
        if (!isMacOs13OrLater()) return null
        return AppKitGamepadManager(opener, onWakeUp, resolveNames)
    }
}

/**
 * The kffi GameController opener.
 *
 * Every native value is detached at the callback boundary: ids become opaque wrappers, descriptors
 * and input snapshots become Kotlin data, and element names are already Kotlin strings copied by
 * kffi inside its own autorelease pool. The id bijection lets [observeInput] find the kffi identity
 * again without ever reading its internal raw value.
 *
 * The bijection owner is created before the monitor because the monitor callback fires
 * synchronously during [GameControllerMonitor.create]; it must not reference a session that does
 * not exist yet.
 */
internal object KffiAppKitGamepadNativeOpener : AppKitGamepadNativeOpener {
    override fun open(onLifecycle: (AppKitNativeLifecycle) -> Unit): AppKitGamepadNativeSession {
        val owner = KffiGamepadDetachOwner()
        val monitor = GameControllerMonitor.create { event ->
            when (event) {
                is GameControllerLifecycleEvent.Connected ->
                    onLifecycle(AppKitNativeLifecycle.Connected(owner.detach(event.controller)))

                is GameControllerLifecycleEvent.Disconnected -> {
                    val opaque = AppKitGamepadNativeId(event.id)
                    owner.forget(opaque)
                    onLifecycle(AppKitNativeLifecycle.Disconnected(opaque))
                }
            }
        }
        return KffiAppKitGamepadNativeSession<GameControllerDeviceId>(
            controllersSnapshot = { monitor.controllers.map(owner::detach) },
            nativeIdFor = owner::kffiId,
            observePhysicalInput = { id, kffiId, onInput ->
                monitor.observePhysicalInput(kffiId) { event ->
                    onInput(AppKitNativeInputEvent(id, event.input.toDetached()))
                }.map { observation -> KffiAppKitNativeInputObservation(observation) }
            },
            closeSession = {
                owner.clear()
                monitor.close()
            },
        )
    }
}

/** Owns the opaque-id bijection shared by the monitor callback and the session. */
private class KffiGamepadDetachOwner {
    private val ids = ConcurrentHashMap<AppKitGamepadNativeId, GameControllerDeviceId>()

    fun detach(device: GameControllerDevice): AppKitNativeGamepad {
        val opaque = AppKitGamepadNativeId(device.id)
        ids[opaque] = device.id
        return AppKitNativeGamepad(
            id = opaque,
            descriptor = AppKitNativeGamepadDescriptor(
                vendorName = device.descriptor.vendorName,
                profile = if (device.descriptor.profile == GameControllerProfile.Standard) {
                    AppKitNativeGamepadProfile.STANDARD
                } else {
                    AppKitNativeGamepadProfile.NATIVE
                },
            ),
            initialInputs = device.initialPhysicalInputs.map(GameControllerPhysicalInput::toDetached),
        )
    }

    fun forget(id: AppKitGamepadNativeId) {
        ids.remove(id)
    }

    fun kffiId(id: AppKitGamepadNativeId): GameControllerDeviceId? = ids[id]

    fun clear() {
        ids.clear()
    }
}

/**
 * Detached native session whose kffi boundary is injectable. [controllersSnapshot] supplies
 * existing pads, [nativeIdFor] resolves opaque identities, [observePhysicalInput] installs an
 * observation and [closeSession] releases native resources.
 */
internal class KffiAppKitGamepadNativeSession<N>(
    private val controllersSnapshot: () -> List<AppKitNativeGamepad>,
    private val nativeIdFor: (AppKitGamepadNativeId) -> N?,
    private val observePhysicalInput: (
        AppKitGamepadNativeId,
        N,
        (AppKitNativeInputEvent) -> Unit,
    ) -> Result<AppKitNativeInputObservation>,
    private val closeSession: () -> Unit,
) : AppKitGamepadNativeSession {
    override fun controllers(): List<AppKitNativeGamepad> = controllersSnapshot()

    override fun observeInput(
        id: AppKitGamepadNativeId,
        onInput: (AppKitNativeInputEvent) -> Unit,
    ): AppKitNativeInputObservation? {
        val nativeId = nativeIdFor(id) ?: return null
        // kffi removes a disconnected controller before its lifecycle callback. Missing-controller
        // and unavailable-observation failures stay null so a disconnect race cannot become a
        // timing-dependent close failure; unexpected failures still reach the manager.
        return observePhysicalInput(id, nativeId, onInput).getOrElse { failure ->
            when (failure) {
                is UnsupportedOperationException, is IllegalArgumentException -> null
                else -> throw failure
            }
        }
    }

    override fun close() = closeSession()
}

private class KffiAppKitNativeInputObservation(
    private val observation: GameControllerPhysicalInputObservation,
) : AppKitNativeInputObservation {
    override fun close() = observation.close()
}

private fun GameControllerPhysicalInput.toDetached(): AppKitNativeInput = when (this) {
    is GameControllerPhysicalInput.Button ->
        AppKitNativeInput.Button(nativeNames, value, pressed)

    is GameControllerPhysicalInput.Axis ->
        AppKitNativeInput.Axis(nativeNames, value)

    is GameControllerPhysicalInput.DirectionPad ->
        AppKitNativeInput.DirectionPad(nativeNames, x, y)

    is GameControllerPhysicalInput.Other ->
        AppKitNativeInput.Other(nativeNames, analog)
}

/**
 * Resolves the actual native element names from the kffi `GCInput*` constants.
 *
 * Called only after the monitor opened, so the GameController framework is loaded and the symbol
 * lookups succeed; the strings are copied inside the pool.
 */
internal object KffiAppKitGamepadNativeNames {
    fun resolve(): Map<AppKitNativeControlName, String> = autoreleasePool {
        mapOf(
            AppKitNativeControlName.BUTTON_A to ObjCRuntime.toJavaString(GCInputButtonA),
            AppKitNativeControlName.BUTTON_B to ObjCRuntime.toJavaString(GCInputButtonB),
            AppKitNativeControlName.BUTTON_X to ObjCRuntime.toJavaString(GCInputButtonX),
            AppKitNativeControlName.BUTTON_Y to ObjCRuntime.toJavaString(GCInputButtonY),
            AppKitNativeControlName.LEFT_SHOULDER to ObjCRuntime.toJavaString(GCInputLeftShoulder),
            AppKitNativeControlName.RIGHT_SHOULDER to ObjCRuntime.toJavaString(GCInputRightShoulder),
            AppKitNativeControlName.LEFT_TRIGGER to ObjCRuntime.toJavaString(GCInputLeftTrigger),
            AppKitNativeControlName.RIGHT_TRIGGER to ObjCRuntime.toJavaString(GCInputRightTrigger),
            AppKitNativeControlName.LEFT_THUMBSTICK to ObjCRuntime.toJavaString(GCInputLeftThumbstick),
            AppKitNativeControlName.RIGHT_THUMBSTICK to ObjCRuntime.toJavaString(GCInputRightThumbstick),
            AppKitNativeControlName.LEFT_THUMBSTICK_BUTTON to
                ObjCRuntime.toJavaString(GCInputLeftThumbstickButton),
            AppKitNativeControlName.RIGHT_THUMBSTICK_BUTTON to
                ObjCRuntime.toJavaString(GCInputRightThumbstickButton),
            AppKitNativeControlName.DIRECTION_PAD to ObjCRuntime.toJavaString(GCInputDirectionPad),
            AppKitNativeControlName.BUTTON_MENU to ObjCRuntime.toJavaString(GCInputButtonMenu),
            AppKitNativeControlName.BUTTON_OPTIONS to ObjCRuntime.toJavaString(GCInputButtonOptions),
            AppKitNativeControlName.BUTTON_HOME to ObjCRuntime.toJavaString(GCInputButtonHome),
        )
    }
}
