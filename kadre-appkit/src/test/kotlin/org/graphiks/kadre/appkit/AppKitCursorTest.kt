package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult

class AppKitCursorTest {
    @Test
    fun supportedShapesHaveAPublicMapping() {
        listOf(
            CursorIcon.DEFAULT,
            CursorIcon.CROSSHAIR,
            CursorIcon.POINTER,
            CursorIcon.TEXT,
            CursorIcon.NOT_ALLOWED,
            CursorIcon.RESIZE_VERTICAL,
            CursorIcon.RESIZE_HORIZONTAL,
            CursorIcon.RESIZE_DIAGONAL_NWSE,
            CursorIcon.RESIZE_DIAGONAL_NESW,
        ).forEach { icon -> assertNotNull(appKitCursorSpec(icon), "missing mapping for $icon") }
    }

    @Test
    fun unavailableShapesAreNotSilentlySubstituted() {
        assertNull(appKitCursorSpec(CursorIcon.MOVE))
        assertNull(appKitCursorSpec(CursorIcon.WAIT))
        assertNull(appKitCursorSpec(CursorIcon.HELP))
        assertNull(appKitCursorSpec(CursorIcon.NONE))
    }

    @Test
    fun cursorRectsFollowIconAndVisibilityChanges() {
        val view = FakeCursorView()
        val invisible = FakeInvisibleCursor(0x7770L)
        val pointers = mapOf(
            "arrowCursor" to MemorySegment.ofAddress(0x1000L),
            "crosshairCursor" to MemorySegment.ofAddress(0x2000L),
        )
        val cursor = AppKitCursor(
            cursorFactory = { spec, _ -> pointers.getValue(spec.selector) },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = invisible,
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(view)
        cursor.setIcon(CursorIcon.CROSSHAIR)

        cursor.resetCursorRects()
        assertEquals(0x2000L, view.added.last().address())

        cursor.setVisible(false)
        cursor.resetCursorRects()
        assertEquals(0x7770L, view.added.last().address())

        cursor.setVisible(true)
        cursor.resetCursorRects()
        assertEquals(0x2000L, view.added.last().address())
        assertTrue(view.invalidations >= 3)
    }

    @Test
    fun focusRegainInvalidatesCurrentCursorRects() {
        val view = FakeCursorView()
        val cursor = attachedCursor(view)
        cursor.setIcon(CursorIcon.CROSSHAIR)
        cursor.setVisible(false)
        val beforeFocus = view.invalidations

        cursor.onFocus(true)

        assertEquals(beforeFocus + 1, view.invalidations)
        cursor.resetCursorRects()
        assertEquals(0x7770L, view.added.last().address())
    }

    @Test
    fun focusResignAndClosedCursorAreNoOps() {
        val view = FakeCursorView()
        val cursor = attachedCursor(view)
        val beforeFocus = view.invalidations

        cursor.onFocus(false)
        assertEquals(beforeFocus, view.invalidations)

        cursor.markClosed()
        cursor.onFocus(true)
        assertEquals(beforeFocus, view.invalidations)

        cursor.close()
        cursor.onFocus(true)
        assertEquals(beforeFocus, view.invalidations)
    }

    @Test
    fun focusInvalidationFailureIsDeferredAndDrainedExactlyOnce() {
        val view = FakeCursorView()
        val cursor = attachedCursor(view)
        val failure = IllegalStateException("simulated focus invalidation failure")
        view.failNextInvalidation(failure)

        cursor.onFocus(true)

        val thrown = assertFailsWith<IllegalStateException> {
            cursor.rethrowFocusInvalidationFailure()
        }
        assertTrue(thrown === failure)
        cursor.rethrowFocusInvalidationFailure()
    }

    @Test
    fun focusInvalidationFailuresKeepFirstPrimaryAndLaterOnesSuppressed() {
        val view = FakeCursorView()
        val cursor = attachedCursor(view)
        val first = IllegalStateException("first focus invalidation failure")
        val second = IllegalArgumentException("second focus invalidation failure")
        view.failNextInvalidation(first)
        cursor.onFocus(true)
        view.failNextInvalidation(second)
        cursor.onFocus(true)
        view.failNextInvalidation(first)
        cursor.onFocus(true)

        val thrown = assertFailsWith<IllegalStateException> {
            cursor.rethrowFocusInvalidationFailure()
        }

        assertTrue(thrown === first)
        assertEquals(listOf<Throwable>(second), thrown.suppressedExceptions.toList())
        cursor.rethrowFocusInvalidationFailure()
    }

    @Test
    fun closeDrainsDeferredFocusInvalidationFailureExactlyOnce() {
        val view = FakeCursorView()
        val owner = FakeCursorOwner(MemorySegment.ofAddress(0x1000L))
        val invisible = FakeInvisibleCursor(0x7770L)
        val cursor = AppKitCursor(
            cursorFactory = { _, _ -> MemorySegment.ofAddress(0x1000L) },
            ownerFactory = { owner },
            invisibleCursor = invisible,
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(view)
        val failure = IllegalStateException("focus invalidation before close")
        view.failNextInvalidation(failure)
        cursor.onFocus(true)

        val thrown = assertFailsWith<IllegalStateException> { cursor.close() }

        assertTrue(thrown === failure)
        assertEquals(1, owner.closeCalls)
        assertTrue(invisible.closed)

        cursor.close()

        assertEquals(1, owner.closeCalls)
    }

    @Test
    fun visibilityIsIndependentForEachWindow() {
        val firstView = FakeCursorView()
        val secondView = FakeCursorView()
        val pointers = mapOf("arrowCursor" to MemorySegment.ofAddress(0x1000L))
        val first = AppKitCursor(
            cursorFactory = { spec, _ -> pointers.getValue(spec.selector) },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = FakeInvisibleCursor(0x7770L),
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        val second = AppKitCursor(
            cursorFactory = { spec, _ -> pointers.getValue(spec.selector) },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = FakeInvisibleCursor(0x7771L),
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        first.attachView(firstView)
        second.attachView(secondView)

        first.setVisible(false)
        first.resetCursorRects()
        second.resetCursorRects()

        assertEquals(0x7770L, firstView.added.last().address())
        assertEquals(0x1000L, secondView.added.last().address())
    }

    @Test
    fun modernResizeGateRefusesBeforeCallingTheFactory() {
        val view = FakeCursorView()
        var calls = 0
        val cursor = AppKitCursor(
            cursorFactory = { _, _ ->
                calls++
                MemorySegment.ofAddress(0x1000L)
            },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = FakeInvisibleCursor(0x7770L),
            isMainThread = { true },
            isMacOs15OrLater = { false },
        )
        cursor.attachView(view)
        calls = 0

        val result = cursor.setIcon(CursorIcon.RESIZE_DIAGONAL_NWSE)

        assertTrue(result is RequestResult.Failure && result.error is RequestError.Unsupported)
        assertEquals(0, calls)
    }

    @Test
    fun closedCursorReleasesInvisibleCursorAndRefusesRequests() {
        val view = FakeCursorView()
        val invisible = FakeInvisibleCursor(0x7770L)
        val cursor = AppKitCursor(
            cursorFactory = { _, _ -> MemorySegment.ofAddress(0x1000L) },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = invisible,
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(view)
        cursor.setVisible(false)

        cursor.markClosed()
        cursor.close()

        assertTrue(invisible.closed)
        assertTrue(cursor.setIcon(CursorIcon.DEFAULT) is RequestResult.Failure)
        assertTrue(cursor.setVisible(true) is RequestResult.Failure)
        assertTrue(cursor.setPosition(PhysicalPosition(0, 0)) is RequestResult.Failure)
    }

    @Test
    fun replacedIconOwnersAreReleasedAndTheCurrentOwnerIsClosed() {
        val owners = mutableListOf<FakeCursorOwner>()
        val cursor = AppKitCursor(
            cursorFactory = { spec, _ ->
                MemorySegment.ofAddress(if (spec.selector == "arrowCursor") 0x1000L else 0x2000L)
            },
            ownerFactory = { pointer -> FakeCursorOwner(pointer).also(owners::add) },
            invisibleCursor = FakeInvisibleCursor(0x7770L),
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(FakeCursorView())

        assertTrue(cursor.setIcon(CursorIcon.CROSSHAIR) is RequestResult.Success)

        assertEquals(2, owners.size)
        assertEquals(1, owners[0].closeCalls)
        assertEquals(0, owners[1].closeCalls)
        cursor.close()
        assertEquals(1, owners[1].closeCalls)
    }

    @Test
    fun failedIconChangeReleasesTheNewOwnerAndKeepsThePreviousOne() {
        val owners = mutableListOf<FakeCursorOwner>()
        val view = FakeCursorView()
        val cursor = AppKitCursor(
            cursorFactory = { spec, _ ->
                MemorySegment.ofAddress(if (spec.selector == "arrowCursor") 0x1000L else 0x2000L)
            },
            ownerFactory = { pointer -> FakeCursorOwner(pointer).also(owners::add) },
            invisibleCursor = FakeInvisibleCursor(0x7770L),
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(view)
        view.failNextInvalidation()

        val result = cursor.setIcon(CursorIcon.CROSSHAIR)

        assertTrue(result is RequestResult.Failure)
        assertEquals(2, owners.size)
        assertEquals(0, owners[0].closeCalls)
        assertEquals(1, owners[1].closeCalls)
        cursor.resetCursorRects()
        assertEquals(0x1000L, view.added.last().address())
    }

    @Test
    fun positioningIsExplicitlyUnsupported() {
        val cursor = AppKitCursor(
            cursorFactory = { _, _ -> MemorySegment.ofAddress(0x1000L) },
            ownerFactory = { pointer -> FakeCursorOwner(pointer) },
            invisibleCursor = FakeInvisibleCursor(0x7770L),
            isMainThread = { true },
            isMacOs15OrLater = { true },
        )
        cursor.attachView(FakeCursorView())

        val result = cursor.setPosition(PhysicalPosition(10, 20))

        assertTrue(result is RequestResult.Failure && result.error is RequestError.Unsupported)
    }
}

private fun attachedCursor(view: FakeCursorView): AppKitCursor {
    val pointers = mapOf(
        "arrowCursor" to MemorySegment.ofAddress(0x1000L),
        "crosshairCursor" to MemorySegment.ofAddress(0x2000L),
    )
    return AppKitCursor(
        cursorFactory = { spec, _ -> pointers.getValue(spec.selector) },
        ownerFactory = { pointer -> FakeCursorOwner(pointer) },
        invisibleCursor = FakeInvisibleCursor(0x7770L),
        isMainThread = { true },
        isMacOs15OrLater = { true },
    ).also { it.attachView(view) }
}

private class FakeCursorView : AppKitCursorView {
    val added = mutableListOf<MemorySegment>()
    var invalidations = 0
    private var invalidationFailure: Throwable? = null

    fun failNextInvalidation(
        failure: Throwable = IllegalStateException("simulated invalidation failure"),
    ) {
        invalidationFailure = failure
    }

    override fun invalidate() {
        invalidations++
        val failure = invalidationFailure
        if (failure != null) {
            invalidationFailure = null
            throw failure
        }
    }

    override fun addCursorRect(cursor: MemorySegment) {
        added += cursor
    }
}

private class FakeCursorOwner(
    private val address: MemorySegment,
) : AppKitCursorOwner {
    var closeCalls = 0

    override fun pointer(): MemorySegment = address

    override fun close() {
        closeCalls++
    }
}

private class FakeInvisibleCursor(
    private val pointer: Long,
) : AppKitInvisibleCursor {
    var closed = false

    override fun pointer(): MemorySegment = MemorySegment.ofAddress(pointer)

    override fun close() {
        closed = true
    }
}
