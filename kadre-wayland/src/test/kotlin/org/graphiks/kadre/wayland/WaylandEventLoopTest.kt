package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import org.graphiks.kadre.DisplayEvent
import org.graphiks.kadre.MonitorId
import org.graphiks.kadre.MonitorSnapshot
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

class WaylandEventLoopTest {

    private fun snapshot(id: String): MonitorSnapshot = MonitorSnapshot(
        id = MonitorId(id),
        name = "HEADLESS-1",
        sizePx = PhysicalSize(1280, 720),
        scale = ScaleFactor.ONE,
        modes = emptyList(),
        currentMode = null,
    )

    @Test
    fun displayEventsComeBeforeTheWindowEventsOfTheSameBatch() {
        val delivered = mutableListOf<String>()
        val displayEvents = listOf(
            DisplayEvent.Added(snapshot("wayland-output-1")),
            DisplayEvent.Changed(snapshot("wayland-output-1")),
        )

        val count = deliverBatch(
            displayEvents,
            deliverDisplay = { delivered += "display" },
            deliverWindows = { delivered += "window"; 2 },
        )

        assertEquals(listOf("display", "display", "window"), delivered)
        assertEquals(4, count)
    }

    @Test
    fun anEmptyDisplayBatchStillDeliversTheWindowEvents() {
        val delivered = mutableListOf<String>()

        val count = deliverBatch(
            emptyList(),
            deliverDisplay = { delivered += "display" },
            deliverWindows = { delivered += "window"; 1 },
        )

        assertEquals(listOf("window"), delivered)
        assertEquals(1, count)
    }
}
