@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.win32

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.graphiks.kadre.application.KadreApplication
import org.graphiks.kadre.application.KadreRunOptions
import org.graphiks.kadre.application.SessionOutcome
import org.graphiks.kadre.capture.CaptureSources
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.input.DeviceInventory
import org.graphiks.kadre.platform.desktop.DesktopBackend
import org.graphiks.kadre.platform.desktop.runKadreApplication
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.window.Window
import org.graphiks.kadre.window.WindowRequest
import org.graphiks.kadre.window.WindowRequestOutcome
import org.graphiks.kadre.window.WindowSpec
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Sur une vraie session Win32, ouverte par l'entrée publique, les domaines expérimentaux
 * répondent `Unsupported` : jamais un faux succès, jamais une capability annoncée.
 */
class Win32ExperimentalDomainsUnsupportedTest {

    @Test
    fun experimentalDomainsAreUnsupportedOnARealSession() {
        if (!Win32BackendProvider.isWindows()) return
        val failure = AtomicReference<Throwable?>()
        val result = runBlocking {
            withTimeout(30.seconds) {
                runKadreApplication(
                    backend = DesktopBackend.Win32,
                    options = KadreRunOptions(),
                    application = KadreApplication {
                        val scope = this
                        var opened: Window? = null
                        try {
                            val request = assertIs<KadreResult.Success<WindowRequest>>(
                                scope.windows.requestWindow(WindowSpec(contentSize = LogicalSize(240.0, 135.0))),
                            ).value
                            val window = assertIs<WindowRequestOutcome.OpenedHere>(
                                withTimeout(10.seconds) { request.await() },
                            ).window
                            opened = window

                            val unsupportedUpdate = Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.UpdateSurface))
                            val surfaceCapabilities = window.surface.capabilities.value
                            assertEquals(unsupportedUpdate, surfaceCapabilities.cursor)
                            assertEquals(unsupportedUpdate, surfaceCapabilities.customCursor)
                            assertEquals(unsupportedUpdate, surfaceCapabilities.pointerCapture)
                            assertEquals(unsupportedUpdate, surfaceCapabilities.hitTesting)
                            assertEquals(unsupportedUpdate, surfaceCapabilities.inputDefaultBehavior)
                            assertIs<Capability.Unsupported>(surfaceCapabilities.handlerInteractions)
                            assertIs<Capability.Unsupported>(surfaceCapabilities.armedInteractions)

                            val input = window.surface.input.state.value.capabilities
                            assertEquals(Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.TextInput)), input.textInput)
                            assertEquals(Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.RawInputAccess)), input.rawInput)
                            assertIs<Capability.Unsupported>(input.gestures)
                            assertEquals(FeatureAvailability.Unsupported, input.dragAndDrop)

                            assertEquals(
                                CaptureSources.Unavailable(KadreFailure.Unsupported(KadreOperation.CaptureRefreshSources)),
                                scope.capture.state.value.sources,
                            )
                            assertIs<DeviceInventory.Unsupported>(scope.devices.state.value.inventory)
                        } catch (problem: Throwable) {
                            failure.set(problem)
                        } finally {
                            val window = opened ?: scope.windows.state.value.windows.firstOrNull()
                            if (window != null) {
                                runCatching { window.close() }
                            } else {
                                scope.requestStop()
                            }
                        }
                    },
                )
            }
        }
        failure.get()?.let { throw AssertionError("experimental domains are not Unsupported on Win32", it) }
        assertIs<KadreResult.Success<SessionOutcome>>(result)
    }
}
