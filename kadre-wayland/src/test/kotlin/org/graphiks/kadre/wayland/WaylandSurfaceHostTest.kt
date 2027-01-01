package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize

class WaylandSurfaceHostTest {
    @Test
    fun currentDisappearsAsSoonAsLifecycleIsNotOpen() {
        var open = true
        val host = WaylandSurfaceHost(PhysicalSize(10, 20)) { open }
        val surface = NativeSurface.Wayland(NativeAddress(1), NativeAddress(2))
        host.expose(surface)
        assertEquals(surface, host.current)
        open = false
        assertNull(host.current)
    }
}
