package org.graphiks.kadre

import kotlin.time.Duration

/** Backend selection hint. [AUTO] is the default and the only portable value. */
public enum class Backend {
    AUTO,
    X11,
    WAYLAND,
    WIN32,
    APPKIT,
    ANDROID,
    IOS,
    HEADLESS,
}

/**
 * How the event loop should wait when there is nothing to dispatch.
 *
 * This is not a per-application setting: a game wants [Poll], a desktop application wants [Wait],
 * and both may switch at runtime. The facade that a consumer picks only sets the initial value.
 */
public sealed interface ControlFlow {
    /** Block until a platform event, a [EventLoopProxy] wakeup or [ApplicationHost.exit]. */
    public data object Wait : ControlFlow

    /** Never block: return to the caller immediately so it can render and poll again. */
    public data object Poll : ControlFlow

    /**
     * Block until [deadline], an absolute instant in the same monotonic scale as
     * [ApplicationHost.now], not a duration relative to it. A deadline at or before the current
     * [ApplicationHost.now] yields a non-blocking catch-up turn rather than a wait.
     *
     * Frame pacing is a consumer scheduling policy: derive every target from one origin, for
     * example `origin + frameIndex * frameBudget`, instead of `now() + budget` each frame, so late
     * frames do not accumulate drift. kadre owns waiting and event delivery only; vsync,
     * presentation and drawable acquisition remain renderer-owned. [Poll] remains intentionally
     * non-blocking and busy, and identical absolute-deadline semantics are not claimed on headless
     * or other backends.
     */
    public data class WaitUntil(public val deadline: Duration) : ControlFlow
}

/** Configuration of an event loop. All fields have a portable default. */
public data class EventLoopConfig(
    public val backend: Backend = Backend.AUTO,
    /**
     * Allow creation off the main thread.
     *
     * Defaults to `false` because the platforms that matter require the main thread and because the
     * memory model of the FFI layer enforces thread affinity anyway. Setting it to `true` is only
     * meaningful on X11 and Wayland, where it exists to support embedding and tests.
     */
    public val anyThread: Boolean = false,
)

/**
 * Entry point of the library: what a backend offers, and what this process actually got.
 *
 * A toolkit is obtained from a platform factory, never constructed by the consumer. The consumer
 * must not branch on [platform]: it asks for a capability and reacts to its absence.
 */
public interface Toolkit {
    /** The backend resolved at runtime. Diagnostic only; never dispatch behaviour on it. */
    public val platform: PlatformName

    /** Whether [capability] is provided by this toolkit instance. */
    public fun supports(capability: Capability): Boolean
}

/**
 * Toolkits that own their event loop, i.e. the desktop ones.
 *
 * Mobile and web toolkits deliberately do not implement this: on iOS the host owns the run loop and
 * `runBlocking` never returns, on Android and the web the host drives the loop entirely. Modeling
 * that difference in the type system is cheaper than documenting it.
 */
public interface DesktopToolkit : Toolkit {
    public fun createEventLoop(config: EventLoopConfig = EventLoopConfig()): EventLoop
}

/** A running event source. Owns the windows created through its [ApplicationHost]. */
public interface EventLoop : AutoCloseable {
    /**
     * Run until [ApplicationHost.exit] is called.
     *
     * Blocks the calling thread, which must be the platform's main thread unless the loop was
     * created with [EventLoopConfig.anyThread].
     */
    public fun runBlocking(application: Application)

    /**
     * Wake a blocked loop from any thread so it dispatches [Application.onAboutToWait].
     * On AppKit, a wake that arrives after the loop has been closed or has begun exiting dispatches
     * nothing.
     */
    public fun wakeUp()

    override fun close()
}
