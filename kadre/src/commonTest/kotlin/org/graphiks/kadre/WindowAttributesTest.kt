package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals

class WindowAttributesTest {

    @Test
    fun applicationIdentityIsOptIn() {
        assertEquals("", WindowAttributes().appId)
    }
}
