package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WindowAttributesTest {

    @Test
    fun applicationIdentityIsOptIn() {
        assertEquals("", WindowAttributes().appId)
    }

    @Test
    fun activateOnShowDefaultsToTrue() {
        assertTrue(WindowAttributes().activateOnShow)
    }
}
