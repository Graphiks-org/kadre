package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Win32SuspendControllerTest {
    @Test
    fun baselineAndRefreshAreDeduplicated() {
        var wakes = 0
        val controller = Win32SuspendController { wakes++ }

        controller.refresh(hasVisibleUncloakedWindow = false)
        controller.start(hasVisibleUncloakedWindow = true)
        controller.start(hasVisibleUncloakedWindow = false)
        controller.refresh(hasVisibleUncloakedWindow = true)
        assertEquals(0, wakes)
        assertFalse(controller.currentSuspended())
        assertEquals(emptyList(), controller.drainEdges())

        controller.refresh(hasVisibleUncloakedWindow = false)
        controller.refresh(hasVisibleUncloakedWindow = false)
        assertEquals(1, wakes)
        assertTrue(controller.currentSuspended())
        assertEquals(listOf(Win32SuspendTransition.SUSPENDED), controller.drainEdges())

        controller.refresh(hasVisibleUncloakedWindow = true)
        controller.refresh(hasVisibleUncloakedWindow = true)
        assertEquals(2, wakes)
        assertFalse(controller.currentSuspended())
        assertEquals(listOf(Win32SuspendTransition.RESUMED), controller.drainEdges())
    }

    @Test
    fun initialHiddenBaselineQueuesExactlyOneSuspended() {
        var wakes = 0
        val controller = Win32SuspendController { wakes++ }

        controller.start(hasVisibleUncloakedWindow = false)

        assertEquals(1, wakes)
        assertTrue(controller.isStarted)
        assertTrue(controller.currentSuspended())
        assertEquals(listOf(Win32SuspendTransition.SUSPENDED), controller.drainEdges())
        assertEquals(emptyList(), controller.drainEdges())
        assertEquals(1, wakes)
    }

    @Test
    fun reentrantEdgesAreDeliveredInTheSameDrain() {
        val controller = Win32SuspendController {}
        controller.start(hasVisibleUncloakedWindow = true)
        controller.refresh(hasVisibleUncloakedWindow = false)
        val delivered = mutableListOf<Win32SuspendTransition>()

        controller.drain { edge ->
            delivered += edge
            if (edge == Win32SuspendTransition.SUSPENDED) {
                controller.refresh(hasVisibleUncloakedWindow = true)
            }
        }

        assertEquals(
            listOf(Win32SuspendTransition.SUSPENDED, Win32SuspendTransition.RESUMED),
            delivered,
        )
    }

    @Test
    fun throwingDeliveryLeavesLaterEdgesForTheFinalDrain() {
        val controller = Win32SuspendController {}
        controller.start(hasVisibleUncloakedWindow = true)
        controller.refresh(hasVisibleUncloakedWindow = false)
        controller.refresh(hasVisibleUncloakedWindow = true)

        assertFailsWith<IllegalStateException> {
            controller.drain { throw IllegalStateException("delivery failed") }
        }
        controller.close()
        controller.refresh(hasVisibleUncloakedWindow = false)

        assertEquals(listOf(Win32SuspendTransition.RESUMED), controller.drainEdges())
        controller.clear()
        assertEquals(emptyList(), controller.drainEdges())
    }

    @Test
    fun closePreservesPendingEdgesAndBlocksLateInput() {
        var wakes = 0
        val controller = Win32SuspendController { wakes++ }
        controller.start(hasVisibleUncloakedWindow = false)
        controller.close()
        controller.close()

        controller.refresh(hasVisibleUncloakedWindow = true)
        controller.recordFailureAndWake(IllegalStateException("late"))

        assertEquals(1, wakes)
        assertEquals(listOf(Win32SuspendTransition.SUSPENDED), controller.drainEdges())
        controller.clear()
        assertEquals(emptyList(), controller.drainEdges())
    }

    @Test
    fun samplingFailureIsPrimarySuppressedAndRethrownOnce() {
        var wakes = 0
        val controller = Win32SuspendController { wakes++ }
        val primary = IllegalStateException("primary")
        val later = IllegalArgumentException("later")
        controller.start(hasVisibleUncloakedWindow = true)

        controller.recordFailureAndWake(primary)
        controller.recordFailure(later)

        assertEquals(1, wakes)
        val thrown = assertFailsWith<IllegalStateException> { controller.drain {} }
        assertSame(primary, thrown)
        assertEquals(listOf<Throwable>(later), thrown.suppressed.toList())
        assertEquals(emptyList(), controller.drainEdges())
    }

    @Test
    fun wakeFailureIsRecordedWithoutRecursiveWake() {
        var wakes = 0
        val failure = IllegalStateException("wake failed")
        val controller = Win32SuspendController {
            wakes++
            throw failure
        }

        controller.start(hasVisibleUncloakedWindow = false)

        assertEquals(1, wakes)
        assertSame(failure, assertFailsWith<IllegalStateException> { controller.drain {} })
        assertEquals(listOf(Win32SuspendTransition.SUSPENDED), controller.drainEdges())
        assertEquals(1, wakes)
    }

    @Test
    fun cancellationLeavesCurrentAndLaterEdgesForTheFinalDrain() {
        val controller = Win32SuspendController {}
        controller.start(hasVisibleUncloakedWindow = true)
        controller.refresh(hasVisibleUncloakedWindow = false)
        controller.refresh(hasVisibleUncloakedWindow = true)
        val delivered = mutableListOf<Win32SuspendTransition>()

        controller.drain(
            deliver = { edge -> delivered += edge },
            isCancelled = { delivered.isNotEmpty() },
        )

        assertEquals(listOf(Win32SuspendTransition.SUSPENDED), delivered)
        controller.close()
        assertEquals(listOf(Win32SuspendTransition.RESUMED), controller.drainEdges())
    }

    private fun Win32SuspendController.drainEdges(): List<Win32SuspendTransition> {
        val delivered = mutableListOf<Win32SuspendTransition>()
        drain(deliver = delivered::add)
        return delivered
    }
}
