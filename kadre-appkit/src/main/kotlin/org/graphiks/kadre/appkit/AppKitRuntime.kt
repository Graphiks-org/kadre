@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.NSDate_dateWithTimeIntervalSinceNow
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSRunLoop
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.allocate
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kffi.objc.runMode_beforeDate

/**
 * The AppKit facts this backend has to respect, in one place.
 *
 * None of them are expressible in the portable contract, and all of them bite at runtime: AppKit
 * decides "main thread" with `pthread_main_np()`, which kffi exposes as
 * [org.graphiks.kffi.posix.DarwinProcess.isMainThread], and a window that is ordered front stays
 * off-screen until the run loop spins once.
 */
internal object AppKitRuntime {
    /**
     * Turns the current run loop for at most [seconds].
     *
     * This is both the wait and the commit point: ordering a window front only queues the
     * transaction that maps it, and a resize only reaches the Window Server on the next turn.
     *
     * `-[NSRunLoop runMode:beforeDate:]` returns as soon as it has nothing left to service, which is
     * the normal case here: this backend installs no run loop sources, so the mode has nothing to
     * block on. Turning the loop alone therefore costs almost nothing, and a `ControlFlow.Wait` that
     * trusted it would spin a core at 100%. The turn is timed and the remainder slept out, which is
     * also what makes `EventLoop.wakeUp` reachable within its bound: the sleep is bounded by the
     * caller.
     *
     * Each turn gets its own autorelease pool. `+[NSDate dateWithTimeIntervalSinceNow:]` returns an
     * autoreleased date every frame, and driving the run loop by hand does not give Foundation the
     * chance to wrap the turn in a pool the way `-[NSRunLoop run]` does.
     */
    fun pumpRunLoop(seconds: Double) {
        val started = System.nanoTime()
        autoreleasePool {
            val deadline = NSDate_dateWithTimeIntervalSinceNow(seconds)
            NSRunLoop(NSRunLoop.currentRunLoop()).runMode_beforeDate(NSDefaultRunLoopMode, deadline)
        }

        val remaining = seconds - (System.nanoTime() - started) / NANOS_PER_SECOND
        if (remaining > MIN_SLEEP_SECONDS) {
            try {
                Thread.sleep((remaining * MILLIS_PER_SECOND).toLong())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private const val NANOS_PER_SECOND: Double = 1_000_000_000.0
    private const val MILLIS_PER_SECOND: Double = 1_000.0
    private const val MIN_SLEEP_SECONDS: Double = 0.001
}

/**
 * Installs the `CAMetalLayer` a Metal, MoltenVK or Dawn consumer renders into.
 *
 * The layer is created with `+alloc`/`-init` instead of the `+layer` convenience: the generated
 * `CALayer.layer()` binding sends to the `CALayer` class, so it would hand back a plain layer.
 * QuartzCore defines `CAMetalLayer` and AppKit links QuartzCore, but the class only exists once the
 * framework has been loaded, which is why it is opened explicitly first.
 */
internal object AppKitLayers {
    fun install(contentView: NSView, scaleFactor: Double): MemorySegment {
        try {
            SymbolLookup.libraryLookup(
                "/System/Library/Frameworks/QuartzCore.framework/QuartzCore",
                Arena.global(),
            )
        } catch (_: IllegalArgumentException) {
            // Already loaded, or unavailable: the layer allocation below reports the real problem.
        }

        val layer = CAMetalLayer(ObjCRuntime.allocate("CAMetalLayer")).init()
        check(layer != MemorySegment.NULL) { "CAMetalLayer could not be allocated" }

        contentView.setWantsLayer(true)
        contentView.setLayer(layer)
        CAMetalLayer(layer).setContentsScale(scaleFactor)
        // `setLayer` retains the layer, so the +1 taken by `alloc` is given back here: the content
        // view owns it for as long as the window lives.
        ObjCRuntime.release(layer)
        return layer
    }
}
