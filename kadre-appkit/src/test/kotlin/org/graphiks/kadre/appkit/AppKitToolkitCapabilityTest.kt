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

    @Test
    fun gamepadCapabilityFollowsMacOs13Gate() {
        assertFalse(
            AppKitToolkit(isMacOs26OrLater = { true }, isMacOs13OrLater = { false })
                .supports(Capability.GAMEPAD),
        )
        assertTrue(
            AppKitToolkit(isMacOs26OrLater = { false }, isMacOs13OrLater = { true })
                .supports(Capability.GAMEPAD),
        )
    }

    @Test
    fun gamepadCapabilityIsIndependentOfTheExclusiveFullscreenGate() {
        val toolkit = AppKitToolkit(isMacOs26OrLater = { false }, isMacOs13OrLater = { true })
        assertTrue(toolkit.supports(Capability.GAMEPAD))
        assertFalse(toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN))
    }
}
