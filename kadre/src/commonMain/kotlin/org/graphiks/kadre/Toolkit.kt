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
     * Block until [deadline], expressed as a [Duration] since [ApplicationHost.now].
     * Used for animation and for frame pacing when the consumer owns the clock.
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

    /** Wake a blocked loop from any thread so it dispatches [Application.onAboutToWait]. */
    public fun wakeUp()

    override fun close()
}
