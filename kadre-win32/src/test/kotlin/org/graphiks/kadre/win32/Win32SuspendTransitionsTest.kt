package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Win32SuspendTransitionsTest {
    @Test
    fun visibleWindowChangesEmitOnlyDerivedStateEdges() {
        val transitions = Win32SuspendTransitions(initialSuspended = false)

        assertFalse(transitions.currentSuspended())
        assertNull(transitions.visibleWindowChanged(hasVisibleUncloakedWindow = true))
        assertEquals(
            Win32SuspendTransition.SUSPENDED,
            transitions.visibleWindowChanged(hasVisibleUncloakedWindow = false),
        )
        assertTrue(transitions.currentSuspended())
        assertNull(transitions.visibleWindowChanged(hasVisibleUncloakedWindow = false))
        assertEquals(
            Win32SuspendTransition.RESUMED,
            transitions.visibleWindowChanged(hasVisibleUncloakedWindow = true),
        )
        assertFalse(transitions.currentSuspended())
        assertNull(transitions.visibleWindowChanged(hasVisibleUncloakedWindow = true))
    }

    @Test
    fun initialSuspensionDoesNotFabricateAnInitialResume() {
        val transitions = Win32SuspendTransitions(initialSuspended = true)

        assertTrue(transitions.currentSuspended())
        assertNull(transitions.visibleWindowChanged(hasVisibleUncloakedWindow = false))
        assertEquals(
            Win32SuspendTransition.RESUMED,
            transitions.visibleWindowChanged(hasVisibleUncloakedWindow = true),
        )
    }

    @Test
    fun aggregationRequiresOnlyOneVisibleUncloakedWindow() {
        assertTrue(
            win32HasVisibleUncloakedWindow(
                sequenceOf(
                    Win32SuspendWindowSample(visible = false, cloaked = false),
                    Win32SuspendWindowSample(visible = true, cloaked = true),
                    Win32SuspendWindowSample(visible = true, cloaked = false),
                ),
            ),
        )
        assertFalse(
            win32HasVisibleUncloakedWindow(
                sequenceOf(
                    Win32SuspendWindowSample(visible = false, cloaked = false),
                    Win32SuspendWindowSample(visible = false, cloaked = true),
                    Win32SuspendWindowSample(visible = true, cloaked = true),
                ),
            ),
        )
        assertFalse(win32HasVisibleUncloakedWindow(emptySequence()))
    }

    @Test
    fun aggregationShortCircuitsAfterTheFirstVisibleUncloakedWindow() {
        val samples = sequence {
            yield(Win32SuspendWindowSample(visible = true, cloaked = false))
            throw IllegalStateException("later samples must not be read")
        }

        assertTrue(win32HasVisibleUncloakedWindow(samples))
    }
}
