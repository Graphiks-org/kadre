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
     *
     * On AppKit, a normal turn delivers window events and redraws first, then device events, then
     * suspend or resume edges, and finally this callback, so one turn can deliver
     * [WindowEvent.RedrawRequested] followed by [onSuspended] and then this call; see [onSuspended]
     * for the consumer's rendering responsibility in that turn. On AppKit, no
     * [WindowEvent.RedrawRequested] and no call to this callback occur during final teardown or
     * after [EventLoop.runBlocking] returns. On Win32, actual suspend/resume edges follow window
     * and device callbacks and precede this call. Close or exit requests cancel normal delivery
     * between edges and leave later edges queued for terminal delivery.
     */
    public fun onAboutToWait(host: ApplicationHost) {}

    /**
     * The host suspended the application; release GPU resources and pause.
     *
     * On AppKit this is delivered on the main thread when the application becomes hidden or occluded.
     * The two causes are combined with logical OR and overlapping causes are de-duplicated, so one
     * transition into the suspended state yields exactly one call even when hide and occlusion overlap.
     * Closing the last window can suspend the application, because a windowless application has no
     * visible window part and therefore reads as occluded. Intra-application focus changes alone never
     * suspend. The initial hidden state is sampled once after launch; occlusion is tracked from
     * notifications thereafter. On AppKit, an edge whose native notification races loop teardown may be
     * dropped: the suspended state is not guaranteed to be observed when the loop is already exiting.
     *
     * On Win32, this is delivered on the event-loop thread when no owned HWND is both visible and
     * uncloaked, using `WS_VISIBLE` and `DWMWA_CLOAKED`. Hiding, cloaking, or closing the last such
     * window can suspend. Power notifications and intra-application focus are not inputs: machine
     * suspend is not treated as window occlusion. The initial aggregate is sampled after [onStart];
     * exactly one initial call is queued when no owned HWND qualifies. Terminal teardown closes input
     * before destroying windows, so it does not fabricate a new edge.
     *
     * Rendering while suspended is consumer policy, not backend-suppressed. On AppKit, a consumer
     * must not render from the [onAboutToWait] that follows this call, or from later turns, until
     * [onResumed] arrives.
     */
    public fun onSuspended(host: ApplicationHost) {}

    /**
     * The host resumed the application; recreate what [onSuspended] released.
     *
     * On AppKit this is delivered on the main thread, in FIFO order with [onSuspended], when the
     * application is neither hidden nor occluded — for example when a visible window is mapped after
     * the application was windowless. No synthetic initial [onResumed] is delivered for an application
     * that launches visible. Actual pending edges are delivered, in FIFO order, before [onExit]; no
     * synthetic [onResumed] is delivered at exit. On AppKit, that delivery before [onExit] holds unless
     * delivery itself fails or the loop never started, and edges still queued after the final drain are
     * discarded.
     *
     * On Win32, this is delivered on the event-loop thread when at least one owned HWND becomes visible
     * and uncloaked after suspension. No synthetic initial call is queued for a visible launch, and no
     * synthetic call is queued at exit. Actual pending edges retain FIFO order before [onExit].
     */
    public fun onResumed(host: ApplicationHost) {}

    /**
     * Last callback. The loop is about to return; do not create windows here.
     *
     * On AppKit, windows still open at exit are closed first, and their final window and surface
     * callbacks — including [SurfaceEvent.Lost] — are delivered before this runs. Any actual pending
     * suspend/resume edges are likewise delivered, in FIFO order, before this runs (never a synthetic
     * [onResumed]); see [onSuspended] and [onResumed]. On AppKit, those final callbacks are delivered on
     * every unwind path where delivery itself does not throw; anything still queued after the final
     * drain is dropped rather than dispatched late.
     *
     * On Win32, final window and surface callbacks precede actual pending suspend/resume edges, and
     * those edges precede this call. Terminal teardown never synthesizes [onResumed]. This remains the
     * terminal callback: no callback is dispatched once [EventLoop.runBlocking] returns.
     */
    public fun onExit(host: ApplicationHost) {}
}
