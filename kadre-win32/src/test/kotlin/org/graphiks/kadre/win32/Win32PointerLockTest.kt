package org.graphiks.kadre.win32

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32RawInputException
import org.graphiks.kffi.win32.managed.Win32RawMotion

class Win32PointerLockTest {
    @Test
    fun lockCoalescesRawMotionAndRetainedRouteSupportsRelock() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)

        assertSuccess(lock.setLocked(true))
        assertTrue(lock.isLocked)
        assertEquals(listOf(11L), native.rawRequests)
        assertEquals(listOf(11L), native.confinementRequests)
        assertEquals(1, native.acquireCalls)

        native.motion(7, -3)
        native.motion(-2, 5)
        lock.onRawInput(1L)
        lock.onRawInput(2L)
        native.motion(0, 0)
        lock.onRawInput(3L)

        assertEquals(
            listOf<DeviceEvent>(DeviceEvent.RawPointerMotion(5.0, 2.0)),
            manager.drain(),
        )
        assertTrue(manager.drain().isEmpty())

        assertSuccess(lock.setLocked(false))
        assertFalse(lock.isLocked)
        assertEquals(1, native.releaseCalls)
        val reads = native.readCalls
        native.motion(100, 100)
        lock.onRawInput(4L)
        assertEquals(reads, native.readCalls, "an unlocked owner must not read native payloads")
        assertTrue(manager.drain().isEmpty())

        assertSuccess(lock.setLocked(true))
        assertTrue(lock.isLocked)
        assertEquals(listOf(11L), native.rawRequests, "relock retains the raw route")
        assertEquals(2, native.acquireCalls)
        manager.close()
        assertEquals(1, native.rawCloseCalls)
        assertEquals(2, native.releaseCalls)
    }

    @Test
    fun secondWindowCannotStealAndFocusHandoffRetargetsTheRoute() {
        val native = FakePointerNative()
        val manager = native.manager()
        val first = manager.forWindow(WindowId(1L), 11L)
        val second = manager.forWindow(WindowId(2L), 22L)
        assertSuccess(first.setLocked(true))

        assertInvalid(second.setLocked(true))
        assertTrue(first.isLocked)
        assertFalse(second.isLocked)
        assertSuccess(second.setLocked(false))
        assertEquals(0, native.releaseCalls)

        first.onFocus(false)
        assertFalse(first.isLocked)
        first.onFocus(true)
        assertFalse(first.isLocked, "focus gain must not automatically relock")

        assertSuccess(second.setLocked(true))
        assertTrue(second.isLocked)
        assertEquals(listOf(22L), native.retargets)
        assertEquals(listOf(11L), native.rawRequests)
        second.onFocus(false)
        assertFalse(second.isLocked)
        manager.close()
    }

    @Test
    fun closedWindowReleasesLockDropsMotionAndRefusesRequests() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))
        native.motion(4, 6)
        lock.onRawInput(1L)

        lock.markClosed()

        assertFalse(lock.isLocked)
        assertEquals(1, native.releaseCalls)
        assertTrue(manager.drain().isEmpty())
        assertInvalid(lock.setLocked(true))
        assertInvalid(lock.setLocked(false))
        assertNotSame(lock, manager.forWindow(WindowId(1L), 11L))
        manager.close()
    }

    @Test
    fun wrongThreadIsRejectedBeforeNativeCalls() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        val result = AtomicReference<RequestResult<Unit>>()

        val worker = Thread { result.set(lock.setLocked(true)) }
        worker.start()
        worker.join(5_000L)

        assertFalse(worker.isAlive)
        assertInvalid(result.get())
        assertTrue(native.rawRequests.isEmpty())
        assertTrue(native.confinementRequests.isEmpty())
        manager.close()
    }

    @Test
    fun confinementRefusalReleasesLeaseAndAllowsRetry() {
        val native = FakePointerNative().apply { acquireResult = false }
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)

        assertPlatform(lock.setLocked(true), 0L)
        assertFalse(lock.isLocked)
        assertEquals(1, native.releaseCalls)

        native.acquireResult = true
        assertSuccess(lock.setLocked(true))
        assertTrue(lock.isLocked)
        assertEquals(listOf(11L), native.rawRequests)
        manager.close()
    }

    @Test
    fun confinementReadbackFailureDoesNotClaimOwnership() {
        val native = FakePointerNative().apply { activeResult = false }
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)

        assertPlatform(lock.setLocked(true), 0L)

        assertFalse(lock.isLocked)
        assertEquals(1, native.releaseCalls)
        manager.close()
    }

    @Test
    fun rawAcquisitionFailurePrecedesConfinementAndReportsNativeCode() {
        val native = FakePointerNative().apply {
            rawAcquireFailure = Win32RawInputException(5)
        }
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)

        assertPlatform(lock.setLocked(true), 5L)

        assertFalse(lock.isLocked)
        assertTrue(native.confinementRequests.isEmpty())
        manager.close()
    }

    @Test
    fun retargetFailureDropsRouteBeforeConfinementAndAllowsFreshAcquire() {
        val native = FakePointerNative()
        val manager = native.manager()
        val first = manager.forWindow(WindowId(1L), 11L)
        val second = manager.forWindow(WindowId(2L), 22L)
        assertSuccess(first.setLocked(true))
        assertSuccess(first.setLocked(false))
        native.retargetFailure = Win32RawInputException(87)

        assertPlatform(second.setLocked(true), 87L)

        assertFalse(second.isLocked)
        assertEquals(1, native.rawCloseCalls)
        assertEquals(listOf(11L), native.confinementRequests)
        native.retargetFailure = null
        assertSuccess(second.setLocked(true))
        assertEquals(listOf(11L, 22L), native.rawRequests)
        manager.close()
    }

    @Test
    fun unlockFailureKeepsOwnerAndCloseCanRetryRelease() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))
        native.releaseFailure = IllegalStateException("boom")

        assertPlatform(lock.setLocked(false), 0L)
        assertTrue(lock.isLocked)
        assertEquals(0, native.rawCloseCalls)

        native.releaseFailure = null
        manager.close()
        assertFalse(lock.isLocked)
        assertEquals(2, native.releaseCalls)
        assertEquals(1, native.rawCloseCalls)
        assertInvalid(lock.setLocked(true))
    }

    @Test
    fun closeFailureLeavesManagerRetryable() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))
        native.releaseFailure = IllegalStateException("boom")

        assertFailsWith<IllegalStateException> { manager.close() }
        assertTrue(lock.isLocked)
        assertEquals(0, native.rawCloseCalls)

        native.releaseFailure = null
        manager.close()
        manager.close()
        assertFalse(lock.isLocked)
        assertEquals(1, native.rawCloseCalls)
    }

    @Test
    fun geometryLossReleasesOwnerAndReportsOnNextDrain() {
        val native = FakePointerNative().apply { updateResult = false }
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))

        lock.onGeometryChanged()

        assertFalse(lock.isLocked)
        val failure = assertFailsWith<IllegalStateException> { manager.drain() }
        assertTrue(failure.message.orEmpty().contains("confinement"))
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    @Test
    fun nativeReadFailureIsContainedUntilTheLoopDrain() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))
        val expected = IllegalStateException("read")
        native.readFailure = expected

        lock.onRawInput(1L)

        assertSame(expected, assertFailsWith<IllegalStateException> { manager.drain() })
        manager.close()
    }

    @Test
    fun hideReleasesAndShowDoesNotRelock() {
        val native = FakePointerNative()
        val manager = native.manager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))

        lock.onVisibilityChanged(false)
        assertFalse(lock.isLocked)
        lock.onVisibilityChanged(true)

        assertFalse(lock.isLocked)
        assertEquals(1, native.releaseCalls)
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

private class FakePointerNative {
    val rawRequests = mutableListOf<Long>()
    val confinementRequests = mutableListOf<Long>()
    val retargets = mutableListOf<Long>()
    private val motions = ArrayDeque<Win32RawMotion>()
    private var rawHwnd = 0L
    private var confinementActive = false

    var rawAcquireFailure: Throwable? = null
    var retargetFailure: Throwable? = null
    var readFailure: Throwable? = null
    var releaseFailure: Throwable? = null
    var acquireResult = true
    var activeResult = true
    var updateResult = true
    var acquireCalls = 0
    var releaseCalls = 0
    var rawCloseCalls = 0
    var readCalls = 0

    fun manager(): Win32PointerLockManager = Win32PointerLockManager(
        acquireRawInput = { hwnd ->
            rawRequests += hwnd
            rawAcquireFailure?.let { throw it }
            rawHwnd = hwnd
            Win32RawInputLease(
                retarget = { next ->
                    retargets += next
                    retargetFailure?.let { throw it }
                    rawHwnd = next
                },
                read = { hwnd, _ ->
                    readCalls++
                    readFailure?.let { throw it }
                    if (rawHwnd != hwnd) null else motions.removeFirstOrNull()
                },
                close = { rawCloseCalls++ },
            )
        },
        acquireConfinement = { hwnd ->
            confinementRequests += hwnd
            Win32PointerConfinementLease(
                acquire = {
                    acquireCalls++
                    confinementActive = acquireResult
                    acquireResult
                },
                isActive = { confinementActive && activeResult },
                update = { confinementActive && updateResult },
                release = {
                    releaseCalls++
                    releaseFailure?.let { throw it }
                    confinementActive = false
                },
            )
        },
    )

    fun motion(dx: Int, dy: Int) {
        motions.addLast(Win32RawMotion(dx, dy, device = 1L))
    }
}
