package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor

/**
 * The stability of the handles `DisplayTopology` hands out.
 *
 * The samples are injected, so none of this needs AppKit: what is checked is the contract promise
 * that a [org.graphiks.kadre.Monitor] stays the same object for as long as the topology keeps that
 * display, which is what lets a consumer key a map on it.
 */
class AppKitDisplaysTest {
    private var reading: List<ScreenReading> = emptyList()
    private val displays = AppKitDisplays { reading }

    @Test
    fun aHandleSurvivesRepeatedQueries() {
        reading = listOf(screen(address = 1), screen(address = 2))
        val first = displays.monitors()
        val second = displays.monitors()

        assertEquals(2, second.size)
        assertSame(first[0], second[0])
        assertSame(first[1], second[1])
    }

    @Test
    fun aModeChangeUpdatesTheHandleInsteadOfReplacingIt() {
        reading = listOf(screen(address = 1, width = 800, height = 600))
        val before = displays.monitors().single()

        reading = listOf(screen(address = 1, width = 1024, height = 768))
        val after = displays.monitors().single()

        assertSame(before, after)
        assertEquals(PhysicalSize(1024, 768), after.sizePx)
    }

    @Test
    fun anUnpluggedScreenLosesItsHandleAndTheOthersKeepTheirs() {
        reading = listOf(screen(address = 1), screen(address = 2))
        val first = displays.monitors()
        val kept = first[1]

        reading = listOf(screen(address = 2))
        val remaining = displays.monitors()

        assertEquals(1, remaining.size)
        assertSame(kept, remaining.single())
        assertTrue(remaining.none { it === first[0] })
    }

    @Test
    fun aRepluggedScreenGetsANewHandle() {
        reading = listOf(screen(address = 1))
        val before = displays.monitors().single()

        reading = emptyList()
        assertEquals(emptyList(), displays.monitors())

        reading = listOf(screen(address = 1))
        val after = displays.monitors().single()

        assertNotSame(before, after)
        assertEquals(before.sizePx, after.sizePx)
    }

    @Test
    fun thePrimaryMonitorIsTheFirstOfTheList() {
        reading = listOf(screen(address = 7), screen(address = 9))

        assertSame(displays.monitors().first(), displays.primary)
    }

    private fun screen(
        address: Long,
        width: Int = 800,
        height: Int = 500,
        name: String = "Screen $address",
    ) = ScreenReading(
        address = address,
        name = name,
        scale = ScaleFactor(1.0),
        sizePx = PhysicalSize(width, height),
    )
}
