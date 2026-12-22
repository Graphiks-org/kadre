package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.WindowEvent

class AppKitWindowInputTest {
    @Test
    fun closeRequestsCoalesceOnlyUntilTheQueueIsDrained() {
        val input = AppKitWindowInput()

        input.requestClose()
        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())

        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())
        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun duplicateFocusNotificationsAreCoalesced() {
        val input = AppKitWindowInput()

        input.onFocus(true)
        input.onFocus(true)
        input.onFocus(false)
        input.onFocus(false)

        assertEquals(
            listOf(WindowEvent.Focused(true), WindowEvent.Focused(false)),
            input.drain(),
        )
    }

    @Test
    fun closeDropsPendingEventsAndIgnoresLaterCallbacks() {
        val input = AppKitWindowInput()
        input.requestClose()
        input.onFocus(true)

        input.close()
        input.requestClose()
        input.onFocus(false)

        assertTrue(input.drain().isEmpty())
    }
}
