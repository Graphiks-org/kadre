package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.ControlFlow

class AppKitPumpWaitTest {
    @Test
    fun pollNeverWaitsEvenWithRecoveryPending() {
        assertEquals(
            0.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Poll,
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = 1.seconds,
            ),
        )
    }

    @Test
    fun waitWithoutRecoveryBlocksIndefinitely() {
        assertEquals(
            -1.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Wait,
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = null,
            ),
        )
    }

    @Test
    fun waitWithRecoveryUsesOneSecondRemaining() {
        assertEquals(
            1.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Wait,
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = 1.seconds,
            ),
        )
    }

    @Test
    fun waitWithRecoveryUsesRemainingRetryDelay() {
        assertEquals(
            0.25,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Wait,
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = 0.25.seconds,
            ),
        )
    }

    @Test
    fun waitWithDueRecoveryDoesNotBlock() {
        assertEquals(
            0.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Wait,
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = Duration.ZERO,
            ),
        )
    }

    @Test
    fun wakeRequestWinsOverRecoveryBound() {
        assertEquals(
            0.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.Wait,
                wakeUpRequested = true,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = 1.seconds,
            ),
        )
    }

    @Test
    fun waitUntilWithoutRecoveryUsesRemainingDeadline() {
        assertEquals(
            8.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.WaitUntil(8.seconds),
                wakeUpRequested = false,
                remainingUntilDeadline = 8.seconds,
                recoveryRemaining = null,
            ),
        )
    }

    @Test
    fun waitUntilWithRecoveryUsesEarlierRetryBound() {
        assertEquals(
            1.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.WaitUntil(8.seconds),
                wakeUpRequested = false,
                remainingUntilDeadline = 8.seconds,
                recoveryRemaining = 1.seconds,
            ),
        )
    }

    @Test
    fun waitUntilWithRecoveryUsesRemainingRetryDelay() {
        assertEquals(
            0.25,
            appKitPumpWaitSeconds(
                flow = ControlFlow.WaitUntil(8.seconds),
                wakeUpRequested = false,
                remainingUntilDeadline = 8.seconds,
                recoveryRemaining = 0.25.seconds,
            ),
        )
    }

    @Test
    fun waitUntilWithRecoveryKeepsEarlierApplicationDeadline() {
        assertEquals(
            0.25,
            appKitPumpWaitSeconds(
                flow = ControlFlow.WaitUntil(0.25.seconds),
                wakeUpRequested = false,
                remainingUntilDeadline = 0.25.seconds,
                recoveryRemaining = 1.seconds,
            ),
        )
    }

    @Test
    fun waitUntilWithPastDeadlineDoesNotWait() {
        assertEquals(
            0.0,
            appKitPumpWaitSeconds(
                flow = ControlFlow.WaitUntil(Duration.ZERO),
                wakeUpRequested = false,
                remainingUntilDeadline = Duration.ZERO,
                recoveryRemaining = 1.seconds,
            ),
        )
    }
}
