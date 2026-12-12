@file:OptIn(ExperimentalKadreApi::class)

package org.graphiks.kadre.surface

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.graphiks.kadre.application.EventStamp
import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.DelicateKadreApi
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.input.SurfaceInput
import org.graphiks.kadre.interaction.ArmedInteractionConstraints
import org.graphiks.kadre.interaction.ArmedInteraction
import org.graphiks.kadre.interaction.InteractionAction
import org.graphiks.kadre.interaction.InteractionArmOptions
import org.graphiks.kadre.interaction.InteractionHandler
import org.graphiks.kadre.interaction.InteractionKind
import org.graphiks.kadre.interaction.InteractionRegistration
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

public interface HostSurface {
    public val id: SurfaceId
    public val state: StateFlow<SurfaceState>
    public val capabilities: StateFlow<SurfaceCapabilities>
    public val events: Flow<SurfaceEvent>
    public val input: SurfaceInput

    public fun requestRedraw(): KadreResult<Unit>
    @ExperimentalKadreApi
    public suspend fun apply(update: SurfaceUpdate): KadreResult<SurfaceUpdateOutcome>

    @DelicateKadreApi
    @ExperimentalKadreApi
    public fun installInteractionHandler(
        handler: InteractionHandler,
    ): KadreResult<InteractionRegistration> =
        KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.InstallInteractionHandler))

    @ExperimentalKadreApi
    public suspend fun armInteraction(
        action: InteractionAction,
        options: InteractionArmOptions,
    ): KadreResult<ArmedInteraction> =
        KadreResult.Failure(KadreFailure.Unsupported(KadreOperation.ArmInteraction))
}

public data class SurfaceState(
    public val attachment: SurfaceAttachmentState,
    public val logicalSize: LogicalSize,
    public val physicalSize: PhysicalSize,
    public val scaleFactor: Double,
    public val safeAreaInsets: LogicalInsets,
    public val visibility: SurfaceVisibility,
    public val occlusion: SurfaceOcclusion,
    public val focus: SurfaceFocus,
    public val appearance: SurfaceAppearance,
    @ExperimentalKadreApi
    public val cursor: CursorStyle,
    @ExperimentalKadreApi
    public val pointerCapture: PointerCaptureMode,
    @ExperimentalKadreApi
    public val hitTesting: HitTestingMode,
    @ExperimentalKadreApi
    public val inputDefaultBehavior: InputDefaultBehavior,
    public val revision: SurfaceRevision,
) {
    init {
        require(scaleFactor.isFinite() && scaleFactor > 0.0) { "scaleFactor must be finite and positive" }
    }
}

/**
 * Rattachement d'une surface à son conteneur OS. `Attached` : l'OS fournit encore le
 * conteneur de la surface. `Detached` : état terminal, le conteneur ne fournit plus la
 * surface. Ici « hôte » désigne l'OS, jamais une application qui accueillerait Kadre.
 */
public enum class SurfaceAttachmentState { Attached, Detached }
public enum class SurfaceVisibility { Visible, Hidden }
public enum class SurfaceOcclusion { Visible, Occluded, Unknown }
public enum class SurfaceFocus { Focused, Unfocused }
public enum class SurfaceTheme { Light, Dark, Unknown }
public enum class SurfaceContrast { Normal, High, Unknown }

/** Effective visual environment supplied by the host for one surface. */
public data class SurfaceAppearance(
    public val theme: SurfaceTheme,
    public val contrast: SurfaceContrast,
)

public sealed interface SurfaceEvent {
    public val stamp: EventStamp
    public val stateRevision: SurfaceRevision

    public data class MetricsChanged(public val state: SurfaceState, override val stamp: EventStamp) : SurfaceEvent {
        override val stateRevision: SurfaceRevision get() = state.revision
    }

    public data class FocusChanged(public val state: SurfaceState, override val stamp: EventStamp) : SurfaceEvent {
        override val stateRevision: SurfaceRevision get() = state.revision
    }

    public data class VisibilityChanged(public val state: SurfaceState, override val stamp: EventStamp) : SurfaceEvent {
        override val stateRevision: SurfaceRevision get() = state.revision
    }

    public data class AppearanceChanged(public val state: SurfaceState, override val stamp: EventStamp) : SurfaceEvent {
        override val stateRevision: SurfaceRevision get() = state.revision
    }

    public data class RedrawRequested(
        override val stateRevision: SurfaceRevision,
        override val stamp: EventStamp,
    ) : SurfaceEvent
}

@ExperimentalKadreApi
public data class SurfaceUpdate(
    public val cursor: PropertyChange<CursorStyle> = PropertyChange.Unchanged,
    public val pointerCapture: PropertyChange<PointerCaptureMode> = PropertyChange.Unchanged,
    public val hitTesting: PropertyChange<HitTestingMode> = PropertyChange.Unchanged,
    public val inputDefaultBehavior: PropertyChange<InputDefaultBehavior> = PropertyChange.Unchanged,
    public val expectedRevision: SurfaceRevision? = null,
)

@ExperimentalKadreApi
public sealed interface SurfaceUpdateOutcome {
    public data class Applied(public val state: SurfaceState) : SurfaceUpdateOutcome

    public data class PartiallyApplied(
        public val state: SurfaceState,
        public val rejected: List<RejectedSurfaceField>,
    ) : SurfaceUpdateOutcome {
        init { require(rejected.isNotEmpty()) { "rejected must not be empty" } }
    }
}

@ExperimentalKadreApi
public data class RejectedSurfaceField(
    public val field: SurfaceProperty,
    public val failure: KadreFailure,
)

@ExperimentalKadreApi
public enum class SurfaceProperty { Cursor, PointerCapture, HitTesting, InputDefaultBehavior }

public data class SurfaceCapabilities(
    @ExperimentalKadreApi
    public val cursor: Capability<Set<CursorIcon>>,
    public val customCursor: Capability<ImageConstraints>,
    @ExperimentalKadreApi
    public val pointerCapture: Capability<Set<PointerCaptureMode>>,
    @ExperimentalKadreApi
    public val hitTesting: Capability<Set<HitTestingMode>>,
    @ExperimentalKadreApi
    public val inputDefaultBehavior: Capability<Set<InputDefaultBehavior>>,
    @ExperimentalKadreApi
    public val handlerInteractions: Capability<Set<InteractionKind>>,
    @ExperimentalKadreApi
    public val armedInteractions: Capability<ArmedInteractionConstraints>,
    public val platformAccess: Capability<Unit>,
)

@ExperimentalKadreApi
public sealed interface CursorStyle {
    public data object Hidden : CursorStyle
    public data class System(public val icon: CursorIcon) : CursorStyle
    public data class Custom(public val image: CursorImage) : CursorStyle
}

@ExperimentalKadreApi
public enum class CursorIcon {
    Default,
    Pointer,
    Text,
    Crosshair,
    Move,
    Grab,
    Grabbing,
    NotAllowed,
    Wait,
    Progress,
    Help,
    ResizeHorizontal,
    ResizeVertical,
    ResizeDiagonalNorthWestSouthEast,
    ResizeDiagonalNorthEastSouthWest,
    ResizeColumn,
    ResizeRow,
    ZoomIn,
    ZoomOut,
    ContextMenu,
    Copy,
    Alias,
    Cell,
}

@ExperimentalKadreApi
public enum class PointerCaptureMode { None, Confined, Locked }
@ExperimentalKadreApi
public enum class HitTestingMode { Enabled, Disabled }
@ExperimentalKadreApi
public enum class InputDefaultBehavior { HostDefault, SuppressWhenPossible }
