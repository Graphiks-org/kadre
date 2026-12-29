package org.graphiks.kadre.appkit

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import org.graphiks.kadre.Capability
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventType

class AppKitPointerLockTest {
    @Test
    fun toolkitClaimsPointerLock() {
        assertTrue(AppKitToolkit().supports(Capability.POINTER_LOCK))
    }

    @Test
    fun lockInstallsTapAndDeliversCoalescedRawMotion() {
        val native = FakePointerNative()
        var wakes = 0
        val manager = AppKitPointerLockManager(
            native = native,
            isMainThread = { true },
            onQueue = { wakes++ },
        )
        val lock = manager.forWindow(WindowId(1L))

        assertSuccess(lock.setLocked(true))

        assertTrue(lock.isLocked)
        assertEquals(listOf(false), native.associations)
        val expectedMask = listOf(
            CGEventType.kCGEventMouseMoved,
            CGEventType.kCGEventLeftMouseDragged,
            CGEventType.kCGEventRightMouseDragged,
            CGEventType.kCGEventOtherMouseDragged,
        ).fold(0L) { mask, type -> mask or (1L shl type.value.toInt()) }
        assertEquals(listOf(expectedMask), native.masks)

        native.emit(CGEventType.kCGEventMouseMoved, 7L, -3L)
        native.emit(CGEventType.kCGEventLeftMouseDragged, -2L, 5L)

        assertEquals(
            listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(5.0, 2.0)),
            manager.drain(),
        )
        assertEquals(1, wakes)
        assertTrue(manager.drain().isEmpty())

        assertSuccess(lock.setLocked(false))
        assertFalse(lock.isLocked)
        assertEquals(listOf(false, true), native.associations)
        assertEquals(1, native.taps.single().closeCount)
        native.emit(CGEventType.kCGEventMouseMoved, 100L, 100L)
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    // Characterization: pins the existing focus-loss contract (expected GREEN, not an artificial RED).
    @Test
    fun characterizationFocusLossDropsPendingMotionAndRestoresAssociation() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))
        native.emit(CGEventType.kCGEventMouseMoved, 7L, -3L)
        native.emit(CGEventType.kCGEventLeftMouseDragged, -2L, 5L)

        lock.onFocus(false)

        assertFalse(lock.isLocked)
        assertEquals(listOf(false, true), native.associations)
        assertEquals(1, native.taps.single().closeCount)
        assertTrue(manager.drain().isEmpty())
        native.emit(CGEventType.kCGEventMouseMoved, 100L, 100L)
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    // Characterization: pins the existing fresh tap/token relock path (expected GREEN).
    @Test
    fun characterizationExplicitRelockDeliversNewlyInjectedMotionWithNewSums() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))
        native.emit(CGEventType.kCGEventMouseMoved, 7L, -3L)
        assertEquals(
            listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(7.0, -3.0)),
            manager.drain(),
        )

        assertSuccess(lock.setLocked(false))
        native.emit(CGEventType.kCGEventMouseMoved, 100L, 100L)
        assertTrue(manager.drain().isEmpty())

        assertSuccess(lock.setLocked(true))

        assertEquals(2, native.taps.size)
        assertEquals(listOf(false, true, false), native.associations)
        assertEquals(1, native.taps[0].closeCount)
        assertEquals(0, native.taps[1].closeCount)
        native.emit(CGEventType.kCGEventMouseMoved, 6L, -8L)
        native.emit(CGEventType.kCGEventLeftMouseDragged, -1L, 3L)
        assertEquals(
            listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(5.0, -5.0)),
            manager.drain(),
        )
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    // Characterization: pins the existing (0,0) suppression (expected GREEN).
    @Test
    fun characterizationZeroDeltaProducesNoEventAndNoWake() {
        val native = FakePointerNative()
        var wakes = 0
        val manager = AppKitPointerLockManager(
            native = native,
            isMainThread = { true },
            onQueue = { wakes++ },
        )
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        native.emit(CGEventType.kCGEventMouseMoved, 0L, 0L)

        assertTrue(manager.drain().isEmpty())
        assertEquals(0, wakes)

        native.emit(CGEventType.kCGEventMouseMoved, 0L, 4L)

        assertEquals(
            listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(0.0, 4.0)),
            manager.drain(),
        )
        assertEquals(1, wakes)
        manager.close()
    }

    @Test
    fun permissionDeniedDoesNotTouchNativeAssociation() {
        val native = FakePointerNative(permissionGranted = false)
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))

        val result = lock.setLocked(true)

        assertPlatform(result, 0L)
        assertFalse(lock.isLocked)
        assertEquals(0, native.installCount)
        assertTrue(native.associations.isEmpty())
        manager.close()
    }

    @Test
    fun secondWindowCannotStealLockAndFocusLossReleasesOwner() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val first = manager.forWindow(WindowId(1L))
        val second = manager.forWindow(WindowId(2L))
        assertSuccess(first.setLocked(true))

        assertInvalid(second.setLocked(true))
        assertTrue(first.isLocked)
        assertFalse(second.isLocked)
        assertSuccess(second.setLocked(false))
        assertTrue(first.isLocked)
        assertEquals(0, native.taps.single().closeCount)

        first.onFocus(false)

        assertFalse(first.isLocked)
        assertEquals(listOf(false, true), native.associations)
        assertEquals(1, native.taps.single().closeCount)
        assertSuccess(second.setLocked(true))
        assertTrue(second.isLocked)
        manager.close()
    }

    @Test
    fun closedWindowReleasesLockAndRefusesRequests() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))
        native.emit(CGEventType.kCGEventMouseMoved, 4L, 6L)

        lock.markClosed()

        assertFalse(lock.isLocked)
        assertEquals(listOf(false, true), native.associations)
        assertEquals(1, native.taps.single().closeCount)
        assertTrue(manager.drain().isEmpty())
        assertInvalid(lock.setLocked(true))
        assertInvalid(lock.setLocked(false))
        manager.close()
    }

    @Test
    fun wrongThreadIsRejectedBeforeNativeCalls() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { false })
        val lock = manager.forWindow(WindowId(1L))

        assertInvalid(lock.setLocked(true))

        assertEquals(0, native.installCount)
        assertTrue(native.associations.isEmpty())
        manager.close()
    }

    @Test
    fun associationFailureClosesNewTapAndReportsNativeCode() {
        val native = FakePointerNative(
            associationResults = arrayDequeOf(CGError.kCGErrorCannotComplete),
        )
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))

        val result = lock.setLocked(true)

        assertPlatform(result, CGError.kCGErrorCannotComplete.value)
        assertFalse(lock.isLocked)
        assertEquals(1, native.taps.single().closeCount)
        manager.close()
    }

    @Test
    fun unlockFailureKeepsLockAndTapActive() {
        val native = FakePointerNative(
            associationResults = arrayDequeOf(
                CGError.kCGErrorSuccess,
                CGError.kCGErrorFailure,
                CGError.kCGErrorSuccess,
            ),
        )
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        val result = lock.setLocked(false)

        assertPlatform(result, CGError.kCGErrorFailure.value)
        assertTrue(lock.isLocked)
        assertEquals(0, native.taps.single().closeCount)
        manager.close()
        assertFalse(lock.isLocked)
        assertEquals(1, native.taps.single().closeCount)
    }

    @Test
    fun disabledTapIsReenabledWithoutProducingMotion() {
        val native = FakePointerNative()
        var wakes = 0
        val manager = AppKitPointerLockManager(
            native = native,
            isMainThread = { true },
            onQueue = { wakes++ },
        )
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        native.emit(CGEventType.kCGEventTapDisabledByTimeout, 99L, 99L)

        assertEquals(1, native.taps.single().reenableCount)
        assertTrue(manager.drain().isEmpty())
        assertEquals(0, wakes)
        manager.close()
    }

    @Test
    fun closeRestoresAssociationAndDropsPendingMotion() {
        val native = FakePointerNative()
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))
        native.emit(CGEventType.kCGEventMouseMoved, 4L, 6L)

        manager.close()
        manager.close()

        assertEquals(listOf(false, true), native.associations)
        assertEquals(1, native.taps.single().closeCount)
        assertTrue(manager.drain().isEmpty())
        assertFalse(lock.isLocked)
        assertInvalid(lock.setLocked(true))
    }

    @Test
    fun closedWindowIsNotRetainedInManagerCache() {
        val manager = AppKitPointerLockManager(
            native = FakePointerNative(),
            isMainThread = { true },
        )
        val id = WindowId(1L)
        val lock = manager.forWindow(id)

        lock.markClosed()

        assertNotSame(lock, manager.forWindow(id))
        manager.close()
    }

    @Test
    fun focusFailureIsReportedOnTheNextLoopDrain() {
        val native = FakePointerNative(
            associationResults = arrayDequeOf(
                CGError.kCGErrorSuccess,
                CGError.kCGErrorFailure,
                CGError.kCGErrorSuccess,
            ),
        )
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        lock.onFocus(false)

        assertTrue(lock.isLocked)
        assertFailsWith<IllegalStateException> { manager.drain() }
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    @Test
    fun reenableFailureIsReportedOnTheNextLoopDrain() {
        val native = FakePointerNative().apply {
            reenableFailure = IllegalStateException("reenable failed")
        }
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        native.emit(CGEventType.kCGEventTapDisabledByTimeout, 0L, 0L)

        assertEquals(1, native.taps.single().reenableCount)
        assertFailsWith<IllegalStateException> { manager.drain() }
        manager.close()
    }

    @Test
    fun repeatedNativeFailureDoesNotThrowFromCallbackAndWakesLoop() {
        val native = FakePointerNative().apply {
            reenableFailure = IllegalStateException("shared failure")
        }
        var wakes = 0
        val manager = AppKitPointerLockManager(
            native = native,
            isMainThread = { true },
            onQueue = { wakes++ },
        )
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))

        native.emit(CGEventType.kCGEventTapDisabledByTimeout, 0L, 0L)
        native.emit(CGEventType.kCGEventTapDisabledByTimeout, 0L, 0L)

        assertEquals(2, native.taps.single().reenableCount)
        assertEquals(2, wakes)
        assertFailsWith<IllegalStateException> { manager.drain() }
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    @Test
    fun tapCloseDoesNotHoldManagerLockWhileCallbackIsInflight() {
        val native = FakePointerNative()
        val callbackStarted = CountDownLatch(1)
        val allowCallbackReturn = CountDownLatch(1)
        val callbackFinished = CountDownLatch(1)
        val closeStarted = CountDownLatch(1)
        native.beforeEmit = {
            callbackStarted.countDown()
            check(allowCallbackReturn.await(5L, TimeUnit.SECONDS))
        }
        native.afterEmit = { callbackFinished.countDown() }
        native.onTapClose = {
            closeStarted.countDown()
            check(callbackFinished.await(5L, TimeUnit.SECONDS))
        }
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))
        assertSuccess(lock.setLocked(true))
        val executor = Executors.newFixedThreadPool(2)
        try {
            val callback = executor.submit {
                native.emit(CGEventType.kCGEventMouseMoved, 4L, 6L)
            }
            assertTrue(callbackStarted.await(5L, TimeUnit.SECONDS))
            val unlock = executor.submit<RequestResult<Unit>> { lock.setLocked(false) }
            assertTrue(closeStarted.await(5L, TimeUnit.SECONDS))

            allowCallbackReturn.countDown()

            callback.get(5L, TimeUnit.SECONDS)
            assertSuccess(unlock.get(5L, TimeUnit.SECONDS))
        } finally {
            allowCallbackReturn.countDown()
            executor.shutdownNow()
        }
        assertEquals(1, native.taps.single().closeCount)
        manager.close()
    }

    @Test
    fun installFailureIsReportedWithoutChangingAssociation() {
        val native = FakePointerNative(installFailure = IllegalStateException("tap failed"))
        val manager = AppKitPointerLockManager(native = native, isMainThread = { true })
        val lock = manager.forWindow(WindowId(1L))

        val result = lock.setLocked(true)

        assertPlatform(result, 0L)
        assertFalse(lock.isLocked)
        assertTrue(native.associations.isEmpty())
        manager.close()
    }
}

private fun assertSuccess(result: RequestResult<Unit>) {
    assertTrue(result is RequestResult.Success, result.toString())
}

private fun assertInvalid(result: RequestResult<Unit>) {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Invalid, result.toString())
}

private fun assertPlatform(result: RequestResult<Unit>, code: Long) {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Platform, result.toString())
    assertEquals(code, error.code)
}

private fun <T> arrayDequeOf(vararg values: T): ArrayDeque<T> {
    val result = ArrayDeque<T>()
    values.forEach(result::addLast)
    return result
}

private class FakePointerNative(
    private val permissionGranted: Boolean = true,
    private val associationResults: ArrayDeque<CGError> = ArrayDeque(),
    private val installFailure: Throwable? = null,
) : AppKitPointerNative {
    val associations = mutableListOf<Boolean>()
    val masks = mutableListOf<Long>()
    val taps = mutableListOf<FakePointerTap>()
    var installCount = 0
        private set
    var beforeEmit: () -> Unit = {}
    var afterEmit: () -> Unit = {}
    var onTapClose: () -> Unit = {}
    var reenableFailure: Throwable? = null

    private var handler: ((AppKitPointerNativeEvent) -> Unit)? = null

    override fun permissionGranted(): Boolean = permissionGranted

    override fun setAssociation(associated: Boolean): CGError {
        associations += associated
        return if (associationResults.isEmpty()) {
            CGError.kCGErrorSuccess
        } else {
            associationResults.removeFirst()
        }
    }

    override fun install(
        mask: Long,
        handler: (AppKitPointerNativeEvent) -> Unit,
    ): AppKitPointerTap {
        installCount++
        installFailure?.let { throw it }
        masks += mask
        this.handler = handler
        return FakePointerTap(onTapClose, reenableFailure).also(taps::add)
    }

    fun emit(type: CGEventType, dx: Long, dy: Long) {
        try {
            beforeEmit()
            checkNotNull(handler) { "no event tap installed" }.invoke(AppKitPointerNativeEvent(type, dx, dy))
        } finally {
            afterEmit()
        }
    }
}

private class FakePointerTap(
    private val onClose: () -> Unit = {},
    private val reenableFailure: Throwable? = null,
) : AppKitPointerTap {
    var closeCount = 0
    var reenableCount = 0

    override fun reenable() {
        reenableCount++
        reenableFailure?.let { throw it }
    }

    override fun close() {
        closeCount++
        onClose()
    }
}
