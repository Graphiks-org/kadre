package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.graphiks.kffi.wayland.managed.WaylandWindowingException

class WaylandToolkitTest {

    @Test
    fun outputBindingClampsVersionsAndKeepsEveryOutput() {
        val globals = listOf(
            AdvertisedGlobal(name = 7, interfaceName = "wl_output", version = 3),
            AdvertisedGlobal(name = 8, interfaceName = "wl_seat", version = 9),
            AdvertisedGlobal(name = 9, interfaceName = "wl_output", version = 4),
            AdvertisedGlobal(name = 10, interfaceName = "wl_output", version = 2),
        )
        val bindings = mutableListOf<Pair<Int, Int>>()
        var roundtrips = 0

        val monitors = bindOutputs<Any>(
            globals = globals,
            bind = { name, version ->
                bindings += (name to version)
                Any()
            },
            createMonitor = { WaylandMonitor() },
            roundtrip = { roundtrips++; true },
        )

        assertEquals(listOf(7 to 3, 9 to 4, 10 to 2), bindings)
        assertEquals(3, monitors.size)
        assertEquals(1, roundtrips)
    }

    @Test
    fun outputRoundtripFailureIsNotIgnored() {
        val failure = assertFailsWith<WaylandWindowingException> {
            bindOutputs<Any>(
                globals = listOf(AdvertisedGlobal(name = 7, interfaceName = "wl_output", version = 4)),
                bind = { _, _ -> Any() },
                createMonitor = { WaylandMonitor() },
                roundtrip = { false },
            )
        }

        assertEquals("wl_display roundtrip failed while resolving 'wl_output'", failure.message)
    }

    @Test
    fun missingOutputBindingIsNotSilentlySkipped() {
        var roundtripCalled = false

        val failure = assertFailsWith<WaylandWindowingException> {
            bindOutputs<Any>(
                globals = listOf(AdvertisedGlobal(name = 7, interfaceName = "wl_output", version = 4)),
                bind = { _, _ -> null },
                createMonitor = { WaylandMonitor() },
                roundtrip = { roundtripCalled = true; true },
            )
        }

        assertEquals("failed to bind 'wl_output' global 7", failure.message)
        assertFalse(roundtripCalled)
    }
}
