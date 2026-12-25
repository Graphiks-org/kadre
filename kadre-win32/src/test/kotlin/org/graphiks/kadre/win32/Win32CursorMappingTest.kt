package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.CursorIcon

class Win32CursorMappingTest {
    @Test
    fun everyPortableShapeUsesItsExactSystemResource() {
        val expected = mapOf(
            CursorIcon.DEFAULT to 32512,
            CursorIcon.CROSSHAIR to 32515,
            CursorIcon.POINTER to 32649,
            CursorIcon.TEXT to 32513,
            CursorIcon.MOVE to 32646,
            CursorIcon.NOT_ALLOWED to 32648,
            CursorIcon.WAIT to 32514,
            CursorIcon.HELP to 32651,
            CursorIcon.RESIZE_VERTICAL to 32645,
            CursorIcon.RESIZE_HORIZONTAL to 32644,
            CursorIcon.RESIZE_DIAGONAL_NWSE to 32642,
            CursorIcon.RESIZE_DIAGONAL_NESW to 32643,
        )
        assertEquals(CursorIcon.entries.size - 1, expected.size)
        assertEquals(expected.size, expected.values.toSet().size)
        expected.forEach { (icon, resource) ->
            assertEquals(resource, win32CursorResource(icon), icon.name)
        }
    }

    @Test
    fun noImageIsVisibilityNotAnIconSubstitute() {
        assertNull(win32CursorResource(CursorIcon.NONE))
    }
}
