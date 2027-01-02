package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes

class Win32ExclusiveServicesFactoryTest {
    @Test
    fun defaultServicesWireRealExclusiveServicesBeforeNativeWork() {
        val host = Win32Host {}

        val result = host.createWindow(
            WindowAttributes(
                visible = false,
                fullscreen = FullscreenMode.Exclusive(),
            ),
        )

        // Wired services reach the visible-window guard, which refuses the request as Invalid
        // before any native lease work; unwired services reported Unsupported here.
        assertTrue(result is RequestResult.Failure, result.toString())
        assertTrue(result.error is RequestError.Invalid, result.toString())
        assertTrue(host.windows().isEmpty())
    }

    @Test
    fun nullServicesKeepInitialExclusiveUnsupportedBeforeNativeWork() {
        val host = Win32Host(
            exclusiveServicesFactory = Win32ExclusiveServicesFactory { _, _ -> null },
            onWakeUp = {},
        )

        val result = host.createWindow(
            WindowAttributes(
                visible = true,
                fullscreen = FullscreenMode.Exclusive(),
            ),
        )

        assertTrue(result is RequestResult.Failure, result.toString())
        assertTrue(result.error is RequestError.Unsupported, result.toString())
        assertTrue(host.windows().isEmpty())
    }

    @Test
    fun kffiServicesFactoryBuildsWiredServicesWithoutNativeReads() {
        val services = win32KffiExclusiveServices(
            Win32DisplayTracker(read = { emptyList() }),
            Win32ExclusiveRecoveryRegistry { 0L },
        )

        assertFalse(services.session.isActive)
        assertFalse(services.session.isRecovery)
        assertNull(services.session.activeTarget)
    }

    @Test
    fun fakeServicesRejectHiddenCreationBeforeResolverOrLeaseWork() {
        var factoryCalls = 0
        val host = Win32Host(
            displayTracker = Win32DisplayTracker(read = { emptyList() }),
            exclusiveServicesFactory = Win32ExclusiveServicesFactory { _, recoveries ->
                factoryCalls++
                Win32ExclusiveServices(
                    session = Win32ExclusiveSession(
                        resolver = Win32ExclusiveTargetResolver { _, _ ->
                            error("the resolver must not be called for hidden creation")
                        },
                        leases = Win32ExclusiveLeaseFactory { _ ->
                            error("the display lease must not be opened for hidden creation")
                        },
                        recoveries = recoveries,
                    ),
                    windowLeases = Win32ExclusivePresentationLeaseFactory { _ ->
                        error("the window lease must not be opened for hidden creation")
                    },
                )
            },
            onWakeUp = {},
        )

        val result = host.createWindow(
            WindowAttributes(
                visible = false,
                fullscreen = FullscreenMode.Exclusive(),
            ),
        )

        assertEquals(1, factoryCalls)
        assertTrue(result is RequestResult.Failure, result.toString())
        assertTrue(result.error is RequestError.Invalid, result.toString())
        assertTrue(host.windows().isEmpty())
    }
}
