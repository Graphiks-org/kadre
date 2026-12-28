package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.Capability

class WaylandToolkitTest {

    @Test
    fun missingRequiredGlobalsReportsEveryAbsentGlobal() {
        val globals = listOf(
            AdvertisedGlobal(name = 7, interfaceName = "wl_compositor", version = 4),
            AdvertisedGlobal(name = 8, interfaceName = "wl_output", version = 4),
        )

        assertEquals(listOf("wl_shm", "xdg_wm_base"), missingRequiredGlobals(globals))
        assertEquals(
            emptyList(),
            missingRequiredGlobals(
                globals + AdvertisedGlobal(name = 9, interfaceName = "wl_shm", version = 1) +
                    AdvertisedGlobal(name = 10, interfaceName = "xdg_wm_base", version = 1),
            ),
        )
    }

    @Test
    fun theSeatIsOptionalAndTheFirstAdvertisedOneWins() {
        assertNull(emptyList<AdvertisedGlobal>().seatGlobal())
        assertNull(listOf(AdvertisedGlobal(name = 7, interfaceName = "wl_output", version = 4)).seatGlobal())

        val first = AdvertisedGlobal(name = 3, interfaceName = "wl_seat", version = 7)
        val second = AdvertisedGlobal(name = 4, interfaceName = "wl_seat", version = 5)
        assertEquals(first, listOf(first, second).seatGlobal())
    }

    @Test
    fun theClaimedCapabilitiesAreExactlyWhatTheBackendEnforces() {
        assertTrue(Capability.DISPLAY_TOPOLOGY in WaylandToolkit.SUPPORTED_CAPABILITIES)
        assertTrue(Capability.DISPLAY_HOTPLUG in WaylandToolkit.SUPPORTED_CAPABILITIES)
        assertFalse(Capability.WINDOW_CHROME in WaylandToolkit.SUPPORTED_CAPABILITIES)
        assertFalse(Capability.DECORATIONS in WaylandToolkit.SUPPORTED_CAPABILITIES)
        assertFalse(Capability.WINDOW_POSITION in WaylandToolkit.SUPPORTED_CAPABILITIES)
    }
}
