package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.win32.managed.Win32WindowRect

class Win32CursorControlTest {
    @Test
    fun physicalPositionIsWrittenAndReadBackWithoutClipChange() {
        val native = FakeCursorNative(
            clip = Win32WindowRect(-100, -50, 800, 600),
        )
        val control = native.control()
        val target = PhysicalPosition(-20, 30)

        assertSuccess(control.setPosition(target))

        assertEquals(listOf(target), native.writes)
        assertEquals(target, native.position)
        assertEquals(2, native.clipReads)
    }

    @Test
    fun positionsOutsideTheClipAreInvalidBeforeAnyWrite() {
        val native = FakeCursorNative(clip = Win32WindowRect(0, 0, 100, 100))
        val control = native.control()
        val targets = listOf(
            PhysicalPosition(-1, 0),
            PhysicalPosition(100, 50),
            PhysicalPosition(50, 100),
        )

        for (target in targets) {
            assertInvalid(control.setPosition(target))
        }

        assertTrue(native.writes.isEmpty())
        assertEquals(targets.size, native.clipReads)
    }

    @Test
    fun positionReadbackMismatchIsAPlatformFailure() {
        val native = FakeCursorNative(
            clip = Win32WindowRect(0, 0, 100, 100),
            readback = PhysicalPosition(1, 1),
        )
        val control = native.control()
        val target = PhysicalPosition(10, 10)

        assertPlatform(control.setPosition(target))

        assertEquals(listOf(target), native.writes)
        assertEquals(2, native.clipReads)
    }

    @Test
    fun clipReplacementDuringPositioningIsAPlatformFailure() {
        val native = FakeCursorNative(clip = Win32WindowRect(0, 0, 100, 100)).apply {
            clipAfterWrite = Win32WindowRect(0, 0, 50, 50)
        }
        val control = native.control()

        val result = control.setPosition(PhysicalPosition(10, 10))

        val failure = assertPlatform(result)
        assertTrue(failure.error.message.orEmpty().contains("confinement"))
    }

    @Test
    fun nativeWriteFailureIsContainedAsAPlatformFailure() {
        val native = FakeCursorNative(clip = Win32WindowRect(0, 0, 100, 100)).apply {
            writeFailure = IllegalStateException("write failed")
        }
        val control = native.control()

        assertPlatform(control.setPosition(PhysicalPosition(10, 10)))

        assertEquals(1, native.clipReads)
        assertEquals(PhysicalPosition(0, 0), native.position)
    }

    @Test
    fun positioningPreservesPointerLockOwnershipAndConfinement() {
        val native = FakeCursorNative(clip = DESKTOP_CLIP)
        val manager = native.pointerLockManager()
        val lock = manager.forWindow(WindowId(1L), 11L)
        assertSuccess(lock.setLocked(true))
        val control = native.control()

        assertSuccess(control.setPosition(PhysicalPosition(50, 50)))
        assertTrue(lock.isLocked)
        assertInvalid(control.setPosition(PhysicalPosition(150, 50)))

        assertTrue(lock.isLocked)
        assertEquals(LOCK_CLIP, native.clip)
        assertEquals(0, native.releaseCalls)
        manager.close()
        assertFalse(lock.isLocked)
    }

    @Test
    fun closedWindowIsInvalidBeforeNativeReads() {
        val native = FakeCursorNative().apply { closed = true }
        val control = native.control()

        assertInvalid(control.setPosition(PhysicalPosition(10, 10)))

        assertEquals(0, native.clipReads)
        assertTrue(native.writes.isEmpty())
    }
}

private class FakeCursorNative(
    var clip: Win32WindowRect = DESKTOP_CLIP,
    private val readback: PhysicalPosition? = null,
) {
    val writes = mutableListOf<PhysicalPosition>()
    var position = PhysicalPosition(0, 0)
    var clipAfterWrite: Win32WindowRect? = null
    var writeFailure: Throwable? = null
    var closed: Boolean = false
    var clipReads: Int = 0
        private set
    var releaseCalls: Int = 0
        private set

    fun control(): Win32CursorControl = Win32CursorControl(
        hwnd = 11L,
        ownerThread = Thread.currentThread(),
        isWindowClosed = { closed },
        readPosition = { readback ?: position },
        writePosition = { target ->
            writes += target
            writeFailure?.let { throw it }
            position = target
            clipAfterWrite?.let { clip = it }
        },
        readClip = {
            clipReads++
            clip
        },
    )

    fun pointerLockManager(): Win32PointerLockManager = Win32PointerLockManager(
        acquireRawInput = {
            Win32RawInputLease(
                retarget = {},
                read = { _, _ -> null },
                close = {},
            )
        },
        acquireConfinement = {
            Win32PointerConfinementLease(
                acquire = {
                    clip = LOCK_CLIP
                    true
                },
                isActive = { clip == LOCK_CLIP },
                update = { clip == LOCK_CLIP },
                release = {
                    releaseCalls++
                    clip = DESKTOP_CLIP
                },
            )
        },
    )
}

private val DESKTOP_CLIP = Win32WindowRect(-1_000, -1_000, 4_000, 3_000)
private val LOCK_CLIP = Win32WindowRect(0, 0, 100, 100)

private fun assertSuccess(result: RequestResult<Unit>) {
    assertTrue(result is RequestResult.Success, result.toString())
}

private fun assertInvalid(result: RequestResult<Unit>) {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Invalid, result.toString())
}

private fun assertPlatform(result: RequestResult<Unit>): RequestResult.Failure {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Platform, result.toString())
    return result
}
