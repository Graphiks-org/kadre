package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.graphiks.kadre.Capability

class AppKitToolkitCapabilityTest {
    @Test
    fun exclusiveFullscreenCapabilityFollowsMacOs26Gate() {
        assertTrue(AppKitToolkit({ true }).supports(Capability.EXCLUSIVE_FULLSCREEN))
        assertFalse(AppKitToolkit({ false }).supports(Capability.EXCLUSIVE_FULLSCREEN))
    }
}
