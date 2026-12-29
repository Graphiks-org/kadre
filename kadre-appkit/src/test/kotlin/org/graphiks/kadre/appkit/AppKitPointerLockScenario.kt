@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.util.Collections
import kotlin.math.abs
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGEventCreateMouseEvent
import org.graphiks.kffi.objc.CGEventField
import org.graphiks.kffi.objc.CGEventPost
import org.graphiks.kffi.objc.CGEventTapLocation
import org.graphiks.kffi.objc.CGEventType
import org.graphiks.kffi.objc.CGMouseButton
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.CGEventSetIntegerValueField
import org.graphiks.kffi.objc.CGEventSourceCreate
import org.graphiks.kffi.objc.CGEventSourceStateID
import org.graphiks.kffi.objc.appkit.CGListenOnlyEventTap
import org.graphiks.kffi.objc.appkit.EventTapPermissionState

private const val POINTER_SCENARIO_MARKER: Long = 0x4B4152414445L
private const val PHASE_TIMEOUT_NANOS: Long = 5_000_000_000L
private const val INJECT_DELAY_NANOS: Long = 32_000_000L
private const val POST_UNLOCK_SETTLE_NANOS: Long = 100_000_000L
private const val MEASURE_SETTLE_NANOS: Long = 100_000_000L
private val FRAME_PACE = 16.milliseconds
private val POINTER_SCENARIO_TYPES: Set<CGEventType> = setOf(
    CGEventType.kCGEventMouseMoved,
    CGEventType.kCGEventLeftMouseDragged,
    CGEventType.kCGEventRightMouseDragged,
    CGEventType.kCGEventOtherMouseDragged,
)
private val POINTER_SCENARIO_MASK: Long = POINTER_SCENARIO_TYPES.fold(0L) { mask, type ->
    mask or (1L shl type.value.toInt())
}

/** Exercises pointer lock and raw motion on AppKit's required process first thread. */
fun main() {
    val log = PointerScenarioLog()
    val native = ScenarioPointerNative(POINTER_SCENARIO_MARKER)
    val toolkit = AppKitToolkit(native)
    log.verify("toolkit claims pointer lock", toolkit.supports(Capability.POINTER_LOCK))
    log.verify("toolkit refuses cursor positioning", !toolkit.supports(Capability.CURSOR_POSITION))

    val application = PointerScenarioApplication(log, native)
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify("pointer scenario does not throw", false, error.toString())
        error.printStackTrace()
    } finally {
        loop.close()
    }

    val lock = application.window?.pointerLock
    log.verify("close releases pointer lock", lock?.isLocked == false, lock?.isLocked.toString())
    if (lock != null) {
        val closed = lock.setLocked(true)
        log.verify(
            "a closed window refuses pointer requests",
            closed is RequestResult.Failure && closed.error is RequestError.Invalid,
            closed.toString(),
        )
    }
    log.finish()
}

private class PointerScenarioLog {
    private var failures = 0

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures++
        val status = if (ok) "PASS" else "FAIL"
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("$status  $label$suffix")
    }

    fun finish(): Nothing {
        println(if (failures == 0) "RESULT ok" else "RESULT fail ($failures assertion(s))")
        System.out.flush()
        exitProcess(if (failures == 0) 0 else 1)
    }
}

private enum class PointerPhase {
    INJECT,
    WAIT_MOTION,
    UNLOCK,
    WAIT_AFTER_UNLOCK,
    RELOCK,
    WAIT_RELOCK_MOTION,
    MEASURE_PRESET,
    MEASURE_LOCATION_ONLY,
    DONE,
}

private class PointerScenarioApplication(
    private val log: PointerScenarioLog,
    private val native: ScenarioPointerNative,
) : Application {
    var window: Window? = null
        private set

    private var lock: PointerLock? = null
    private var phase = PointerPhase.INJECT
    private var phaseStartedAt = System.nanoTime()
    private var phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
    private var sentinelObservedAt: Long? = null
    private var stimulusSent = false
    private val rawEvents = mutableListOf<DeviceEvent.RawPointerMotion>()
    private val lockStates = mutableListOf<Boolean>()

    override fun onStart(host: ApplicationHost) {
        pace(host)
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre pointer lock scenario",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
            ),
        )
        window = created.getOrNull()
        log.verify("pointer window creation succeeds", window != null, created.toString())
        lock = window?.pointerLock
        log.verify("the window exposes pointer lock", lock != null)
        val currentLock = lock
        if (currentLock == null) {
            phase = PointerPhase.DONE
            host.exit()
            return
        }

        if (CGListenOnlyEventTap.preflight() == EventTapPermissionState.Denied) {
            val denied = currentLock.setLocked(true)
            log.verify(
                "permission denial is explicit",
                denied is RequestResult.Failure && denied.error is RequestError.Platform &&
                    !currentLock.isLocked,
                denied.toString(),
            )
            phase = PointerPhase.DONE
            host.exit()
            return
        }

        val locked = currentLock.setLocked(true)
        log.verify(
            "pointer lock succeeds with permission",
            locked is RequestResult.Success && currentLock.isLocked,
            locked.toString(),
        )
        if (locked is RequestResult.Failure) {
            phase = PointerPhase.DONE
            host.exit()
        } else {
            native.startObserving()
            beginPhase(PointerPhase.INJECT)
        }
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        if (event !is DeviceEvent.RawPointerMotion) return
        rawEvents += event
        lockStates += lock?.isLocked == true
    }

    override fun onExit(host: ApplicationHost) {
        native.closeObserving()
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == PointerPhase.DONE) return
        pace(host)
        when (phase) {
            PointerPhase.INJECT -> {
                if (System.nanoTime() - phaseStartedAt < INJECT_DELAY_NANOS) return
                postRawMotion(7L, -3L)
                postRawMotion(-2L, 5L)
                advance(PointerPhase.WAIT_MOTION)
            }

            PointerPhase.WAIT_MOTION -> {
                val dx = rawEvents.sumOf { it.dx }
                val dy = rawEvents.sumOf { it.dy }
                val detail =
                    "events=${rawEvents.size} dx=$dx dy=$dy lockStates=$lockStates raw=$rawEvents"
                if (abs(dx - 5.0) < 0.0001 && abs(dy - 2.0) < 0.0001 && lockStates.all { it }) {
                    log.verify("raw motion reaches application with summed deltas", true, detail)
                    advance(PointerPhase.UNLOCK)
                    return
                }
                // The two posts can be delivered on separate run-loop turns. Wait for both rather
                // than declaring failure after the first partial sum.
                if (System.nanoTime() < phaseDeadline) return
                log.verify("raw motion reaches application with summed deltas", false, "timeout $detail")
                phase = PointerPhase.DONE
                host.exit()
            }

            PointerPhase.UNLOCK -> {
                val unlocked = lock?.setLocked(false)
                log.verify(
                    "pointer unlock succeeds",
                    unlocked is RequestResult.Success && lock?.isLocked == false,
                    unlocked.toString(),
                )
                rawEvents.clear()
                lockStates.clear()
                postRawMotion(100L, 100L)
                advance(PointerPhase.WAIT_AFTER_UNLOCK)
            }

            PointerPhase.WAIT_AFTER_UNLOCK -> {
                if (!native.hasObserved(100L, 100L)) {
                    if (System.nanoTime() < phaseDeadline) return
                    log.verify("post-unlock sentinel reaches the tap", false, "timeout")
                    phase = PointerPhase.DONE
                    host.exit()
                    return
                }
                val observedAt = sentinelObservedAt
                if (observedAt == null) {
                    sentinelObservedAt = System.nanoTime()
                    log.verify("post-unlock sentinel reaches the tap", true)
                    return
                }
                // The independent observer proves the event round-tripped. Leave one more short
                // settling window for a broken manager to deliver it to the application.
                if (System.nanoTime() - observedAt < POST_UNLOCK_SETTLE_NANOS) return
                log.verify(
                    "no raw motion arrives after unlock",
                    rawEvents.isEmpty(),
                    rawEvents.toString(),
                )
                val relocked = lock?.setLocked(true)
                log.verify(
                    "pointer can be locked again",
                    relocked is RequestResult.Success && lock?.isLocked == true,
                    relocked.toString(),
                )
                advance(PointerPhase.RELOCK)
            }

            PointerPhase.RELOCK -> {
                // The relock installed a fresh tap/token; prove newly injected marked motion
                // arrives through it with new sums before measuring anything.
                rawEvents.clear()
                lockStates.clear()
                postRawMotion(6L, -8L)
                postRawMotion(-1L, 3L)
                advance(PointerPhase.WAIT_RELOCK_MOTION)
            }

            PointerPhase.WAIT_RELOCK_MOTION -> {
                val dx = rawEvents.sumOf { it.dx }
                val dy = rawEvents.sumOf { it.dy }
                val detail =
                    "events=${rawEvents.size} dx=$dx dy=$dy lockStates=$lockStates raw=$rawEvents"
                if (abs(dx - 5.0) < 0.0001 && abs(dy + 5.0) < 0.0001 && lockStates.all { it }) {
                    log.verify(
                        "post-relock marked motion reaches application with fresh sums",
                        true,
                        detail,
                    )
                    advance(PointerPhase.MEASURE_PRESET)
                    return
                }
                // As in WAIT_MOTION, the two posts can arrive on separate run-loop turns.
                if (System.nanoTime() < phaseDeadline) return
                log.verify(
                    "post-relock marked motion reaches application with fresh sums",
                    false,
                    "timeout $detail",
                )
                phase = PointerPhase.DONE
                host.exit()
            }

            PointerPhase.MEASURE_PRESET -> {
                if (!stimulusSent) {
                    stimulusSent = true
                    rawEvents.clear()
                    lockStates.clear()
                    native.clearObservations()
                    // Existing field-preset controls: the same marked injections as INJECT.
                    postRawMotion(7L, -3L)
                    postRawMotion(-2L, 5L)
                    return
                }
                if (!presetControlDelivered() && System.nanoTime() < phaseDeadline) return
                if (!settleElapsed()) return
                val observed = native.snapshotObservations()
                val marked = observed.filter { it.sourceUserData == POINTER_SCENARIO_MARKER }
                val dx = rawEvents.sumOf { it.dx }
                val dy = rawEvents.sumOf { it.dy }
                log.verify(
                    "measurement preset control reaches the independent observer with exact raw fields",
                    marked.map { it.dx to it.dy } == listOf(7L to -3L, -2L to 5L),
                    "observed=$observed",
                )
                log.verify(
                    "measurement preset control application delivery sums the preset fields",
                    rawEvents.isNotEmpty() && lockStates.all { it } &&
                        abs(dx - 5.0) < 0.0001 && abs(dy - 2.0) < 0.0001,
                    "raw=$rawEvents lockStates=$lockStates",
                )
                printMeasure("preset-control", observed)
                advance(PointerPhase.MEASURE_LOCATION_ONLY)
            }

            PointerPhase.MEASURE_LOCATION_ONLY -> {
                if (!stimulusSent) {
                    stimulusSent = true
                    rawEvents.clear()
                    lockStates.clear()
                    native.clearObservations()
                    postMarkedLocationOnlyMotion()
                    return
                }
                val markedCount = native.snapshotObservations().count {
                    it.sourceUserData == POINTER_SCENARIO_MARKER
                }
                if (markedCount < 1 && System.nanoTime() < phaseDeadline) return
                if (!settleElapsed()) return
                val observed = native.snapshotObservations()
                val marked = observed.filter { it.sourceUserData == POINTER_SCENARIO_MARKER }
                log.verify(
                    "measurement location-only post reaches the independent observer with zero raw deltas",
                    marked.size == 1 && marked[0].dx == 0L && marked[0].dy == 0L,
                    "observed=$observed",
                )
                log.verify(
                    "measurement location-only post produces no application raw motion",
                    rawEvents.isEmpty(),
                    "raw=$rawEvents",
                )
                printMeasure("location-only", observed)
                phase = PointerPhase.DONE
                host.exit()
            }

            PointerPhase.DONE -> Unit
        }
    }

    private fun advance(next: PointerPhase) {
        beginPhase(next)
    }

    private fun beginPhase(next: PointerPhase) {
        phase = next
        phaseStartedAt = System.nanoTime()
        phaseDeadline = phaseStartedAt + PHASE_TIMEOUT_NANOS
        sentinelObservedAt = null
        stimulusSent = false
    }

    private fun presetControlDelivered(): Boolean {
        val markedCount = native.snapshotObservations().count {
            it.sourceUserData == POINTER_SCENARIO_MARKER
        }
        val dx = rawEvents.sumOf { it.dx }
        val dy = rawEvents.sumOf { it.dy }
        return markedCount == 2 && rawEvents.isNotEmpty() &&
            abs(dx - 5.0) < 0.0001 && abs(dy - 2.0) < 0.0001 && lockStates.all { it }
    }

    /** Leaves one short settling window after the observer condition first holds. */
    private fun settleElapsed(): Boolean {
        val observedAt = sentinelObservedAt
        if (observedAt == null) {
            sentinelObservedAt = System.nanoTime()
            return false
        }
        return System.nanoTime() - observedAt >= MEASURE_SETTLE_NANOS
    }

    /** Prints the asserted marked characterization values for the direct-run evidence log. */
    private fun printMeasure(label: String, observed: List<AppKitPointerNativeEvent>) {
        val dx = rawEvents.sumOf { it.dx }
        val dy = rawEvents.sumOf { it.dy }
        println(
            "MEASURE $label app events=${rawEvents.size} dx=$dx dy=$dy " +
                "lockStates=$lockStates raw=$rawEvents",
        )
        println("MEASURE $label observer count=${observed.size} fields=$observed")
    }

    private fun pace(host: ApplicationHost) {
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_PACE)
    }
}

private class ScenarioPointerNative(
    private val marker: Long,
) : AppKitPointerNative {
    private val observations = Collections.synchronizedList(mutableListOf<AppKitPointerNativeEvent>())
    private var observer: AppKitPointerTap? = null

    override fun permissionGranted(): Boolean = CoreGraphicsPointerNative.permissionGranted()

    override fun setAssociation(associated: Boolean) = CoreGraphicsPointerNative.setAssociation(associated)

    override fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap = CoreGraphicsPointerNative.install(mask) { event ->
        // Real hardware motion is irrelevant to this scenario. Keep the production adapter and
        // manager under test, but admit only the marked injections (and tap lifecycle notifications).
        if (event.sourceUserData == marker ||
            event.type == CGEventType.kCGEventTapDisabledByTimeout ||
            event.type == CGEventType.kCGEventTapDisabledByUserInput
        ) {
            handler(event)
        }
    }

    /** Keeps a second listen-only tap alive after the manager closes its own tap on unlock. */
    fun startObserving() {
        check(observer == null) { "the scenario observer is already installed" }
        observer = CoreGraphicsPointerNative.install(POINTER_SCENARIO_MASK) { event ->
            if (event.sourceUserData == marker) observations += event
        }
    }

    fun closeObserving() {
        val current = observer ?: return
        observer = null
        current.close()
    }

    fun hasObserved(dx: Long, dy: Long): Boolean = synchronized(observations) {
        observations.any { it.dx == dx && it.dy == dy }
    }

    fun clearObservations() = synchronized(observations) {
        observations.clear()
    }

    fun snapshotObservations(): List<AppKitPointerNativeEvent> = synchronized(observations) {
        observations.toList()
    }
}

private fun postRawMotion(dx: Long, dy: Long) {
    val mouse = NSEvent.mouseLocation()
    val location = CGPoint(mouse.x, readMainDisplayHeight() - mouse.y)
    val source = CGEventSourceCreate(CGEventSourceStateID.kCGEventSourceStatePrivate)
    check(source != MemorySegment.NULL) { "CGEventSourceCreate returned null" }
    val event = try {
        CGEventCreateMouseEvent(
            source,
            CGEventType.kCGEventMouseMoved,
            location,
            CGMouseButton.kCGMouseButtonLeft,
        )
    } finally {
        CFRelease(source)
    }
    check(event != MemorySegment.NULL) { "CGEventCreateMouseEvent returned null" }
    try {
        CGEventSetIntegerValueField(event, CGEventField.kCGEventSourceUserData, POINTER_SCENARIO_MARKER)
        CGEventSetIntegerValueField(event, CGEventField.kCGEventUnacceleratedPointerMovementX, dx)
        CGEventSetIntegerValueField(event, CGEventField.kCGEventUnacceleratedPointerMovementY, dy)
        CGEventPost(CGEventTapLocation.kCGHIDEventTap, event)
    } finally {
        CFRelease(event)
    }
}

/**
 * Posts a marked location-only HID mouse move at the current cursor location: the marker is set
 * but the unaccelerated delta fields are deliberately left unset, characterizing what
 * CoreGraphics populates for a synthetic location-only post.
 */
private fun postMarkedLocationOnlyMotion() {
    val mouse = NSEvent.mouseLocation()
    val location = CGPoint(mouse.x, readMainDisplayHeight() - mouse.y)
    val source = CGEventSourceCreate(CGEventSourceStateID.kCGEventSourceStatePrivate)
    check(source != MemorySegment.NULL) { "CGEventSourceCreate returned null" }
    val event = try {
        CGEventCreateMouseEvent(
            source,
            CGEventType.kCGEventMouseMoved,
            location,
            CGMouseButton.kCGMouseButtonLeft,
        )
    } finally {
        CFRelease(source)
    }
    check(event != MemorySegment.NULL) { "CGEventCreateMouseEvent returned null" }
    try {
        CGEventSetIntegerValueField(event, CGEventField.kCGEventSourceUserData, POINTER_SCENARIO_MARKER)
        CGEventPost(CGEventTapLocation.kCGHIDEventTap, event)
    } finally {
        CFRelease(event)
    }
}
