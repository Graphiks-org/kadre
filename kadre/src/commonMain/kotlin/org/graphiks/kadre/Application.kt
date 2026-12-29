package org.graphiks.kadre

import kotlin.time.Duration

/**
 * What an application may do while the library owns the loop.
 *
 * Passed to every callback rather than captured, so that the object graph stays acyclic and so that
 * a backend can hand out a scoped view of its state instead of a long-lived one.
 *
 * All members must be called from the thread running the event loop.
 */
public interface ApplicationHost {
    /** Current waiting strategy. A game sets [ControlFlow.Poll] in [Application.onStart]. */
    public var controlFlow: ControlFlow

    /** Monotonic time since an unspecified origin, in the same scale as [ControlFlow.WaitUntil]. */
    public fun now(): Duration

    /** Create an owned window; equivalent to [createWindow] with an own-target attribute set. */
    public fun createWindow(
        attributes: WindowAttributes = WindowAttributes(),
    ): RequestResult<Window>

    /** Host a surface that the host application already owns (embedding, plugin, custom view). */
    public fun createWindow(
        target: ExternalSurface,
        attributes: WindowAttributes = WindowAttributes(),
    ): RequestResult<Window>

    public fun windows(): List<Window>

    public fun window(id: WindowId): Window?

    /** `null` when the platform has no display topology to report. */
    public fun displays(): DisplayTopology?

    /** `null` when no gamepad backend is available. */
    public fun gamepads(): GamepadSource?

    /** Wake a blocked loop so [Application.onAboutToWait] runs on the loop thread. */
    public fun wakeUp()

    /** Ask the loop to return from [EventLoop.runBlocking] once the current event is dispatched. */
    public fun exit()
}

/**
 * The callbacks a consumer implements.
 *
 * Deliberately small and game-first: no IME, no clipboard, no menus, no accessibility. Those are
 * separate capabilities which will be added as optional host interfaces, so that an application
 * that renders a frame and reads input never has to implement or even see them.
 */
public interface Application {
    /** Called once, before the first event, on the loop thread. Create windows here. */
    public fun onStart(host: ApplicationHost) {}

    /** Window-specific events, including surface creation, loss and resize. */
    public fun onWindowEvent(window: WindowId, event: WindowEvent) {}

    /** Events that are not tied to a window: raw pointer motion, gamepads. */
    public fun onDeviceEvent(event: DeviceEvent) {}

    /**
     * Called after the queue is drained, before the loop waits again.
     *
     * With [ControlFlow.Poll] this is the frame callback: render here, then return. With
     * [ControlFlow.Wait] it runs once per batch of events, which is where a desktop application
     * schedules a repaint.
     */
    public fun onAboutToWait(host: ApplicationHost) {}

    /** The host suspended the application; release GPU resources and pause. */
    public fun onSuspended(host: ApplicationHost) {}

    /** The host resumed the application; recreate what [onSuspended] released. */
    public fun onResumed(host: ApplicationHost) {}

    /**
     * Last callback. The loop is about to return; do not create windows here.
     *
     * On AppKit, windows still open at exit are closed first, and their final window and surface
     * callbacks — including [SurfaceEvent.Lost] — are delivered before this runs; no callback is
     * dispatched once [EventLoop.runBlocking] returns.
     */
    public fun onExit(host: ApplicationHost) {}
}
