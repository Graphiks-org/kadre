package org.graphiks.kadre.internal.appkit

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.graphiks.kadre.diagnostics.FeatureAvailability
import org.graphiks.kadre.input.SurfaceInput
import org.graphiks.kadre.input.SurfaceInputState
import kotlin.time.Duration.Companion.seconds

/** Attend que le backend ait publié l'installation du clavier et du pointeur. */
internal suspend fun awaitPhase4InputReadiness(input: SurfaceInput): SurfaceInputState = withTimeout(5.seconds) {
    input.state.first {
        it.capabilities.keyboard == FeatureAvailability.Available &&
            it.capabilities.pointer == FeatureAvailability.Available
    }
}
