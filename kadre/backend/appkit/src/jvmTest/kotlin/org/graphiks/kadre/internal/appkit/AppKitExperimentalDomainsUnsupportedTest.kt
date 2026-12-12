@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.appkit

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
 * Sur une vraie session AppKit, ouverte par l'entrée publique, les domaines expérimentaux
 * répondent `Unsupported` : jamais un faux succès, jamais une capability annoncée.
 *
 * La session se termine en fermant sa dernière fenêtre (règle du dernier conteneur) : la
 * fenêtre se ferme pendant que la boucle native tourne encore. La classe possède la boucle
 * AppKit, elle s'exécute donc dans une JVM isolée.
 */
class AppKitExperimentalDomainsUnsupportedTest {

    @Test
    fun experimentalDomainsAreUnsupportedOnARealSession() {
        if (!isMacOs()) return
        val failure = AtomicReference<Throwable?>()
        val result = runBlocking {
            withTimeout(30.seconds) {
                runKadreApplication(
                    backend = DesktopBackend.AppKit,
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

                            val surfaceCapabilities = window.surface.capabilities.value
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
        failure.get()?.let { throw AssertionError("experimental domains are not Unsupported on AppKit", it) }
        assertIs<KadreResult.Success<SessionOutcome>>(result)
    }

    private fun isMacOs(): Boolean =
        System.getProperty("os.name", "").let { it.contains("Mac", true) || it.contains("Darwin", true) }
}
