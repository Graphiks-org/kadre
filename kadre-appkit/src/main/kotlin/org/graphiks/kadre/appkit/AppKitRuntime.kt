@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSDate_dateWithTimeIntervalSinceNow
import org.graphiks.kffi.objc.NSDefaultRunLoopMode
import org.graphiks.kffi.objc.NSRunLoop
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.allocate
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kffi.objc.runMode_beforeDate
import org.graphiks.kadre.PhysicalSize

/**
 * Sets a window title without retaining temporary UTF-8 bytes or an autoreleased NSString.
 *
 * NSWindow copies the title. The confined arena releases the bytes on exit and the pool drains the
 * temporary string returned by `stringWithUTF8String:`; no manual Objective-C retain is needed.
 */
internal fun NSWindow.setTitleConfined(
    value: String,
    newNSString: (Arena, String) -> MemorySegment = ObjCRuntime::newNSString,
) {
    autoreleasePool {
        Arena.ofConfined().use { arena ->
            setTitle(newNSString(arena, value))
        }
    }
}

/** Balances one owned layer retain on every exit from [block]. */
internal fun withLayerRelease(
    layer: MemorySegment,
    release: (MemorySegment) -> Unit,
    block: () -> MemorySegment,
): MemorySegment {
    try {
        return block()
    } finally {
        release(layer)
    }
}

/**
 * The AppKit facts this backend has to respect, in one place.
 *
 * None of them are expressible in the portable contract, and all of them bite at runtime: AppKit
 * decides "main thread" with `pthread_main_np()`, which kffi exposes as
 * [org.graphiks.kffi.posix.DarwinProcess.isMainThread], and a window that is ordered front stays
 * off-screen until the run loop spins once.
 */
internal object AppKitRuntime {
    /** Commits pending AppKit transactions without waiting for another event. */
    fun turnRunLoop() {
        autoreleasePool {
            NSRunLoop(NSRunLoop.currentRunLoop()).runMode_beforeDate(
                NSDefaultRunLoopMode,
                NSDate_dateWithTimeIntervalSinceNow(0.0),
            )
        }
    }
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
    fun install(contentView: NSView, scaleFactor: Double, sizePx: PhysicalSize): MemorySegment {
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

        return withLayerRelease(layer, { ObjCRuntime.release(it) }) {
            contentView.setWantsLayer(true)
            contentView.setLayer(layer)
            CAMetalLayer(layer).setContentsScale(scaleFactor)
            syncDrawableSize(layer, sizePx)
            // `setLayer` retains independently; the helper balances only the +1 taken by `alloc`.
            layer
        }
    }

    fun syncDrawableSize(layer: MemorySegment, sizePx: PhysicalSize) {
        CAMetalLayer(layer).setDrawableSize(
            CGSize(sizePx.width.toDouble(), sizePx.height.toDouble()),
        )
    }
}
