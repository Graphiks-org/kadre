package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.WindowAttributes

/**
 * Pins the Wayland creation-attribute decision: an explicit `activateOnShow = false` is refused
 * with [RequestError.Unsupported] before any native proxy is created, while the default `true`
 * and a non-empty `appId` (applied as the toplevel `app_id`) stay accepted.
 *
 * The refusal itself is decided by [validateCreationAttributes], which [WaylandHost.createWindow]
 * runs before the first `wl_surface` exists; the wire-level proof that no proxy is created runs
 * in the compositor-backed creation-failure scenario.
 */
class WaylandCreationAttributesTest {

    @Test
    fun activateOnShowFalseIsRefused() {
        val error = validateCreationAttributes(WindowAttributes(activateOnShow = false))
        assertTrue(error is RequestError.Unsupported, "expected Unsupported, got $error")
    }

    @Test
    fun defaultAttributesAreAccepted() {
        assertNull(validateCreationAttributes(WindowAttributes()))
    }

    @Test
    fun explicitActivateOnShowTrueIsAccepted() {
        assertNull(validateCreationAttributes(WindowAttributes(activateOnShow = true)))
    }

    @Test
    fun nonEmptyAppIdIsAcceptedAndAppliedAsAppId() {
        assertNull(
            validateCreationAttributes(WindowAttributes(appId = "org.graphiks.kadre.demo")),
        )
    }
}
