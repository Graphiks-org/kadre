@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import org.graphiks.kffi.objc.NSDate_dateWithTimeIntervalSinceNow
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSRunLoop
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.runMode_beforeDate

/**
 * The AppKit facts this backend has to respect, in one place.
 *
 * None of them are expressible in the portable contract, and all of them bite at runtime: AppKit
 * decides "main thread" with `pthread_main_np()`, not with the JVM thread name, and a window that
 * is ordered front stays off-screen until the run loop spins once.
 */
internal object AppKitRuntime {
    private val linker: Linker = Linker.nativeLinker()

    private val pthreadMainNp: MethodHandle by lazy {
        linker.downcallHandle(
            linker
                .defaultLookup()
                .find("pthread_main_np")
                .orElseThrow { IllegalStateException("pthread_main_np is unavailable") },
            FunctionDescriptor.of(ValueLayout.JAVA_INT),
        )
    }

    /** Whether the current thread is the process first thread, the only one AppKit accepts. */
    fun isMainThread(): Boolean = pthreadMainNp.invoke() as Int == 1

    /**
     * Turns the current run loop for at most [seconds].
     *
     * This is both the wait and the commit point: ordering a window front only queues the
     * transaction that maps it, and a resize only reaches the Window Server on the next turn.
     *
     * Each turn gets its own autorelease pool. `+[NSDate dateWithTimeIntervalSinceNow:]` returns an
     * autoreleased date every frame, and driving the run loop by hand does not give Foundation the
     * chance to wrap the turn in a pool the way `-[NSRunLoop run]` does.
     */
    fun pumpRunLoop(seconds: Double) {
        ObjCRuntime.autoreleasePool {
            val deadline = NSDate_dateWithTimeIntervalSinceNow(seconds)
            NSRunLoop(NSRunLoop.currentRunLoop()).runMode_beforeDate(NSDefaultRunLoopMode, deadline)
        }
    }
}

/**
 * Installs the `CAMetalLayer` a Metal, MoltenVK or Dawn consumer renders into.
 *
 * `CAMetalLayer` is not among the kffi-objc bindings, so the class is resolved at runtime. QuartzCore
 * defines it and AppKit links QuartzCore, but the class only exists once something has loaded it,
 * which is why the framework is opened explicitly first.
 */
internal object AppKitLayers {
    fun install(contentView: NSView, scaleFactor: Double): MemorySegment {
        runCatching {
            SymbolLookup.libraryLookup(
                "/System/Library/Frameworks/QuartzCore.framework/QuartzCore",
                Arena.global(),
            )
        }

        val layerClass = ObjCRuntime.getClass("CAMetalLayer")
        check(layerClass != MemorySegment.NULL) {
            "CAMetalLayer is unavailable: QuartzCore did not load in this process"
        }

        val layer = ObjCRuntime.msgSend(
            ValueLayout.ADDRESS,
            layerClass,
            ObjCRuntime.sel("layer"),
        ) as MemorySegment
        check(layer != MemorySegment.NULL) { "CAMetalLayer could not be allocated" }

        contentView.setWantsLayer(true)
        contentView.setLayer(layer)
        ObjCRuntime.msgSend(null, layer, ObjCRuntime.sel("setContentsScale:"), scaleFactor)
        return layer
    }
}
