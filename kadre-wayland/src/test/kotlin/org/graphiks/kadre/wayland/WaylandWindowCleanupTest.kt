package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFailsWith

class WaylandWindowCleanupTest {
    @Test
    fun everyStepRunsAndLaterFailuresAreSuppressed() {
        val calls = mutableListOf<String>()
        val first = IllegalStateException("decoration")
        val second = IllegalArgumentException("surface")
        val cleanup = WaylandWindowCleanup(listOf(
            { calls += "listeners" },
            { calls += "decoration"; throw first },
            { calls += "toplevel" },
            { calls += "xdg" },
            { calls += "surface"; throw second },
        ))

        val thrown = assertFailsWith<IllegalStateException> { cleanup.destroy() }
        assertSame(first, thrown)
        assertEquals(listOf("listeners", "decoration", "toplevel", "xdg", "surface"), calls)
        assertEquals(listOf<Throwable>(second), thrown.suppressed.toList())
    }
}
