package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** JVM tests for the isolated internal suspend state machine; no native scenario is involved. */
class AppKitSuspendTransitionsTest {

    @Test
    fun initialVisibleStateIsNotSuspended() {
        val machine = AppKitSuspendTransitions(initialHidden = false, initialOccluded = false)
        assertFalse(machine.currentSuspended())
    }

    @Test
    fun initialHiddenStateIsSuspended() {
        val machine = AppKitSuspendTransitions(initialHidden = true, initialOccluded = false)
        assertTrue(machine.currentSuspended())
    }

    @Test
    fun initialOccludedStateIsSuspended() {
        val machine = AppKitSuspendTransitions(initialHidden = false, initialOccluded = true)
        assertTrue(machine.currentSuspended())
    }

    @Test
    fun initialHiddenAndOccludedStateIsSuspended() {
        val machine = AppKitSuspendTransitions(initialHidden = true, initialOccluded = true)
        assertTrue(machine.currentSuspended())
    }

    @Test
    fun initialSuspendedStateResumesOnFirstCauseRelease() {
        val hidden = AppKitSuspendTransitions(initialHidden = true, initialOccluded = false)
        assertEquals(AppKitSuspendTransition.RESUMED, hidden.hiddenChanged(false))
        assertFalse(hidden.currentSuspended())

        val occluded = AppKitSuspendTransitions(initialHidden = false, initialOccluded = true)
        assertEquals(AppKitSuspendTransition.RESUMED, occluded.occludedChanged(false))
        assertFalse(occluded.currentSuspended())
    }

    @Test
    fun hideThenUnhideEmitsExactlyOneSuspendAndOneResumeWithDuplicateSuppression() {
        val drive = SuspendDrive()
        drive.hidden(true)
        drive.hidden(true)
        drive.hidden(false)
        drive.hidden(false)
        assertEquals(
            listOf<AppKitSuspendTransition?>(
                AppKitSuspendTransition.SUSPENDED,
                null,
                AppKitSuspendTransition.RESUMED,
                null,
            ),
            drive.results,
        )
        assertFalse(drive.suspended())
    }

    @Test
    fun repeatedBalancedCyclesEmitOneTransitionPerEdge() {
        val drive = SuspendDrive()
        repeat(3) {
            drive.hidden(true)
            drive.hidden(false)
        }
        assertEquals(
            listOf<AppKitSuspendTransition?>(
                AppKitSuspendTransition.SUSPENDED,
                AppKitSuspendTransition.RESUMED,
                AppKitSuspendTransition.SUSPENDED,
                AppKitSuspendTransition.RESUMED,
                AppKitSuspendTransition.SUSPENDED,
                AppKitSuspendTransition.RESUMED,
            ),
            drive.results,
        )
        assertFalse(drive.suspended())
    }

    @Test
    fun hideThenOcclusionThenUnhideWhileOccludedDoesNotResumePrematurely() {
        val drive = SuspendDrive()
        drive.hidden(true)
        drive.occluded(true)
        assertTrue(drive.suspended())
        drive.hidden(false)
        assertTrue(drive.suspended())
        drive.occluded(false)
        assertEquals(
            listOf<AppKitSuspendTransition?>(
                AppKitSuspendTransition.SUSPENDED,
                null,
                null,
                AppKitSuspendTransition.RESUMED,
            ),
            drive.results,
        )
        assertFalse(drive.suspended())
    }

    @Test
    fun occlusionThenHideThenVisibleWhileHiddenDoesNotResumePrematurely() {
        val drive = SuspendDrive()
        drive.occluded(true)
        drive.hidden(true)
        assertTrue(drive.suspended())
        drive.occluded(false)
        assertTrue(drive.suspended())
        drive.hidden(false)
        assertEquals(
            listOf<AppKitSuspendTransition?>(
                AppKitSuspendTransition.SUSPENDED,
                null,
                null,
                AppKitSuspendTransition.RESUMED,
            ),
            drive.results,
        )
        assertFalse(drive.suspended())
    }

    @Test
    fun causeUpdatesThatDoNotChangeDerivedStateReturnNull() {
        val drive = SuspendDrive()
        drive.occluded(false)
        drive.hidden(false)
        drive.hidden(true)
        drive.occluded(true)
        drive.hidden(true)
        drive.occluded(false)
        drive.occluded(true)
        assertEquals(
            listOf<AppKitSuspendTransition?>(
                null,
                null,
                AppKitSuspendTransition.SUSPENDED,
                null,
                null,
                null,
                null,
            ),
            drive.results,
        )
        assertTrue(drive.suspended())
    }

    /** Drives the machine and records every returned transition, including nulls, in order. */
    private class SuspendDrive(
        initialHidden: Boolean = false,
        initialOccluded: Boolean = false,
    ) {
        private val machine = AppKitSuspendTransitions(
            initialHidden = initialHidden,
            initialOccluded = initialOccluded,
        )
        val results = mutableListOf<AppKitSuspendTransition?>()

        fun hidden(hidden: Boolean) {
            results += machine.hiddenChanged(hidden)
        }

        fun occluded(occluded: Boolean) {
            results += machine.occludedChanged(occluded)
        }

        fun suspended(): Boolean = machine.currentSuspended()
    }
}
