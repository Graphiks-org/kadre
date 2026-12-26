package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisplayTest {
    @Test
    fun monitorIdDefaultsToNullWhenBackendDoesNotOverride() {
        val monitor = object : Monitor {
            override val name: String? = "test"
            override val sizePx: PhysicalSize = PhysicalSize(1920, 1080)
            override val scale: ScaleFactor = ScaleFactor.ONE
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertNull(monitor.id)
    }

    @Test
    fun monitorIdEqualityIsByValue() {
        assertEquals(MonitorId("display-1"), MonitorId("display-1"))
        assertTrue(MonitorId("display-1") != MonitorId("display-2"))
        assertEquals(MonitorId("display-1").hashCode(), MonitorId("display-1").hashCode())
    }

    @Test
    fun monitorIdCanBeOverriddenWithNonNullValue() {
        val monitor = object : Monitor {
            override val id: MonitorId = MonitorId("display-1")
            override val name: String? = "test"
            override val sizePx: PhysicalSize = PhysicalSize(1920, 1080)
            override val scale: ScaleFactor = ScaleFactor.ONE
            override fun videoModes(): List<VideoMode> = emptyList()
            override fun currentVideoMode(): VideoMode? = null
        }

        assertEquals(MonitorId("display-1"), monitor.id)
    }
}
