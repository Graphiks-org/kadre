@file:OptIn(ExperimentalKadreApi::class, DelicateKadreApi::class)
package org.graphiks.kadre.internal.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.graphiks.kadre.application.KadreApplication
import org.graphiks.kadre.application.KadreApplicationFactory
import org.graphiks.kadre.application.KadreScope
import org.graphiks.kadre.application.KadreSession
import org.graphiks.kadre.application.SessionInstant
import org.graphiks.kadre.application.SessionSequence
import org.graphiks.kadre.capture.CaptureSources
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.DelicateKadreApi
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadrePlatform
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.input.DeviceInventory
import org.graphiks.kadre.input.TextInputConfig
import org.graphiks.kadre.interaction.InteractionAction
import org.graphiks.kadre.interaction.InteractionArmOptions
import org.graphiks.kadre.interaction.InteractionHandler
import org.graphiks.kadre.policy.KadrePolicies
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import org.graphiks.kadre.application.EventStamp
import org.graphiks.kadre.policy.ResourceBudgetPolicy
import org.graphiks.kadre.surface.LogicalInsets
import org.graphiks.kadre.surface.LogicalSize
import org.graphiks.kadre.surface.PhysicalSize
import org.graphiks.kadre.surface.SurfaceAppearance
import org.graphiks.kadre.surface.SurfaceContrast
import org.graphiks.kadre.surface.SurfaceFocus
import org.graphiks.kadre.surface.SurfaceOcclusion
import org.graphiks.kadre.surface.SurfaceTheme
import org.graphiks.kadre.surface.SurfaceVisibility
import org.graphiks.kadre.surface.SurfaceId
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Les domaines expérimentaux restent des types publics mais répondent toujours
 * `Unsupported` dans un runtime sans port branché : jamais un faux succès.
 */
class ExperimentalDomainsAreUnsupportedTest {

    @Test
    fun sessionManagersOfExperimentalDomainsAreUnsupported() = runProcessTest {
        lateinit var scope: KadreScope
        val session = boot { scope = this; awaitCancellation() }
        testScheduler.runCurrent()

        assertEquals(
            CaptureSources.Unavailable(KadreFailure.Unsupported(KadreOperation.CaptureRefreshSources)),
            scope.capture.state.value.sources,
        )
        assertIs<DeviceInventory.Unsupported>(scope.devices.state.value.inventory)

        session.close()
        testScheduler.runCurrent()
    }

    @Test
    fun experimentalInputOperationsFailWithTheirExactUnsupportedFailure() = runProcessTest {
        val allocator = RuntimeEventCollectorAllocator(16)
        val input = RuntimeSurfaceInput(
            SurfaceId(1),
            KadrePolicies.Default.input,
            { EventStamp(SessionSequence(0), SessionInstant(0.nanoseconds), null) },
            allocator.newGate(8),
            UnsupportedTextInputPort,
            false,
            KadrePolicies.Default.resources,
            RuntimeDropTransferBudget(1),
            null,
            allocator.newGate(8),
            {},
            {},
        )
        val capabilities = input.state.value.capabilities

        assertEquals(Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.TextInput)), capabilities.textInput)
        assertEquals(Capability.Unsupported(KadreFailure.Unsupported(KadreOperation.RawInputAccess)), capabilities.rawInput)
        assertIs<Capability.Unsupported>(capabilities.gestures)
        assertEquals(FeatureAvailability.Unsupported, capabilities.dragAndDrop)
        assertEquals(
            KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.TextInput)),
            input.openTextInput(TextInputConfig()),
        )
        assertEquals(
            KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.RawInputAccess)),
            input.requestRawInput(),
        )
    }

    @Test
    fun interactionHandlerCannotBeInstalledOnASurfaceWithoutEnabledCapabilities() = runProcessTest {
        val surface = surface()

        assertIs<Capability.Unsupported>(surface.capabilities.value.handlerInteractions)
        assertEquals(
            KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.InstallInteractionHandler)),
            surface.installInteractionHandler(InteractionHandler { _, _ -> }),
        )
        assertEquals(
            KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.ArmInteraction)),
            surface.armInteraction(InteractionAction.BeginWindowMove, InteractionArmOptions(expiresAfter = 1.seconds)),
        )
    }

    private fun surface(): RuntimeWindowSurface {
        var sequence = 0L
        return RuntimeWindowSurface(
            SurfaceId(1),
            SurfaceInitialSnapshot(
                SurfaceMetrics(
                    LogicalSize(640.0, 360.0),
                    PhysicalSize(640, 360),
                    1.0,
                    LogicalInsets(0.0, 0.0, 0.0, 0.0),
                ),
                SurfaceFocus.Unfocused,
                SurfaceVisibility.Visible,
                SurfaceOcclusion.Unknown,
                SurfaceAppearance(SurfaceTheme.Unknown, SurfaceContrast.Unknown),
            ),
            UnsupportedSurfaceCommandPort,
            commandsEnabled = false,
            enabledCapabilities = unsupportedSurfaceCapabilities(),
            eventStampSource = {
                EventStamp(SessionSequence(sequence), SessionInstant((sequence++).nanoseconds), null)
            },
            resources = KadrePolicies.Default.resources,
        )
    }

    private suspend fun TestScope.boot(
        application: suspend KadreScope.() -> Unit,
    ): KadreSession = assertIs<KadreResult.Success<KadreSession>>(
        RuntimeProcessController.withComponents(
            platform = KadrePlatform.Fake,
            componentsFactory = UnsupportedRuntimeSessionComponentsFactory,
        ).boot(
            RuntimeBootRequest(
                platform = KadrePlatform.Fake,
                applicationFactory = KadreApplicationFactory { KadreApplication(application) },
            ),
        ),
    ).value

    /** Le scope racine du contrôleur vit sur `Dispatchers.Main.immediate` : le test y installe son ordonnanceur. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun runProcessTest(body: suspend TestScope.() -> Unit): Unit = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            body()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
