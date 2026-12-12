@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.wayland

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.graphiks.kadre.application.KadreApplication
import org.graphiks.kadre.application.KadreApplicationFactory
import org.graphiks.kadre.application.SessionOutcome
import org.graphiks.kadre.capture.CaptureSources
import org.graphiks.kadre.contracts.driver.wayland.WaylandCompositorController
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.input.DeviceInventory
import org.graphiks.kadre.internal.runtime.desktop.DesktopRunRequest
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.window.Window
import org.graphiks.kadre.window.WindowDecorations
import org.graphiks.kadre.window.WindowRequest
import org.graphiks.kadre.window.WindowRequestOutcome
import org.graphiks.kadre.window.WindowSpec
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Sur une vraie session Wayland (sous sway), les domaines expérimentaux
 * répondent `Unsupported` : jamais un faux succès, jamais une capability annoncée.
 */
class WaylandExperimentalDomainsUnsupportedTest {

    @BeforeTest
    fun installProcessMainDispatcher() {
        Dispatchers.setMain(Dispatchers.Default)
    }

    @AfterTest
    fun resetProcessMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun experimentalDomainsAreUnsupportedOnARealSession() {
        if (!System.getProperty("os.name", "").contains("Linux", ignoreCase = true)) return
        val failure = AtomicReference<Throwable?>()
        WaylandCompositorController(socketName = "kadre-wayland-exp").also { it.start() }.use { controller ->
            val provider = WaylandBackendProvider.forTesting(
                availability = { true },
                environment = {
                    WaylandProbeEnvironment(
                        isLinux = true,
                        waylandSocket = null,
                        xdgRuntimeDir = "/run/user/0",
                        waylandDisplay = controller.socketAddress,
                        socketExists = { true },
                    )
                },
                bridgeFactory = { name -> KffiWaylandBridge.connect(name) },
            )
            val result = provider.run(
                DesktopRunRequest(
                    applicationFactory = KadreApplicationFactory {
                        KadreApplication {
                            val scope = this
                            var opened: Window? = null
                            try {
                                val request = assertIs<KadreResult.Success<WindowRequest>>(
                                    scope.windows.requestWindow(
                                        WindowSpec(
                                            contentSize = LogicalSize(240.0, 135.0),
                                            decorations = WindowDecorations.Borderless,
                                        ),
                                    ),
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
                        }
                    },
                    policy = KadrePolicies.Default,
                ),
            )
            failure.get()?.let { throw AssertionError("experimental domains are not Unsupported on Wayland", it) }
            assertIs<KadreResult.Success<SessionOutcome>>(result)
        }
    }
}
