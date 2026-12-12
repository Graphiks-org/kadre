package org.graphiks.kadre.interaction

import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

@ExperimentalKadreApi
public enum class InteractionKind {
    EnterFullscreen,
    ExitFullscreen,
    LockPointer,
    UnlockPointer,
    BeginWindowMove,
    BeginWindowResize,
    AcceptDrop,
    OpenWindow,
}
