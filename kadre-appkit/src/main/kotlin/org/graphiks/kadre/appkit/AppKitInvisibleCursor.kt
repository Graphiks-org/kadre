@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Base64
import org.graphiks.kffi.objc.NSCursor
import org.graphiks.kffi.objc.NSData_dataWithBytes_length
import org.graphiks.kffi.objc.NSImage
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.ObjCStrongRef
import org.graphiks.kffi.objc.managed.allocate
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kffi.objc.managed.takeOwnership

/** Owns the transparent cursor used by one window while its cursor is hidden. */
internal class AppKitNativeInvisibleCursor : AppKitInvisibleCursor {
    private var owner: ObjCStrongRef<NSCursor>? = null

    override fun pointer(): MemorySegment {
        val existing = owner
        if (existing != null) return existing.value.ptr
        val created = createInvisibleCursor()
        owner = created
        return created.value.ptr
    }

    override fun close() {
        owner?.close()
        owner = null
    }
}

private fun createInvisibleCursor(): ObjCStrongRef<NSCursor> = autoreleasePool {
    Arena.ofConfined().use { arena ->
        val bytes = arena.allocate(TRANSPARENT_GIF.size.toLong(), 1L)
        for (index in TRANSPARENT_GIF.indices) {
            bytes.set(ValueLayout.JAVA_BYTE, index.toLong(), TRANSPARENT_GIF[index])
        }
        val data = NSData_dataWithBytes_length(bytes, TRANSPARENT_GIF.size.toLong())
        check(data != MemorySegment.NULL) { "NSData could not copy the transparent cursor image" }

        val imageAllocated = ObjCRuntime.allocate("NSImage")
        var imageInitialized: MemorySegment? = null
        var imageOwner: ObjCStrongRef<NSImage>? = null
        var imageFailure: Throwable? = null
        try {
            val initialized = NSImage(imageAllocated).initWithData(data)
            imageInitialized = initialized
            check(initialized != MemorySegment.NULL) { "NSImage initWithData returned nil" }
            imageOwner = NSImage(initialized).takeOwnership()
        } catch (error: Throwable) {
            imageFailure = error
            if (imageInitialized == null) {
                try {
                    ObjCRuntime.release(imageAllocated)
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
            }
        }
        imageFailure?.let { throw it }
        val image = requireNotNull(imageOwner)

        var cursorAllocated: MemorySegment? = null
        var cursorInitialized: MemorySegment? = null
        var cursorOwner: ObjCStrongRef<NSCursor>? = null
        var cursorFailure: Throwable? = null
        try {
            val allocated = ObjCRuntime.allocate("NSCursor")
            cursorAllocated = allocated
            val initialized = NSCursor(allocated).initWithImage_hotSpot(
                image.value.ptr,
                NSPoint(0.0, 0.0),
            )
            cursorInitialized = initialized
            check(initialized != MemorySegment.NULL) { "NSCursor initWithImage returned nil" }
            cursorOwner = NSCursor(initialized).takeOwnership()
        } catch (error: Throwable) {
            cursorFailure = error
            if (cursorInitialized == null) {
                val allocated = cursorAllocated
                if (allocated != null) {
                    try {
                        ObjCRuntime.release(allocated)
                    } catch (cleanup: Throwable) {
                        error.addSuppressed(cleanup)
                    }
                }
            }
        } finally {
            try {
                image.close()
            } catch (cleanup: Throwable) {
                val failure = cursorFailure
                if (failure == null) cursorFailure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        cursorFailure?.let { throw it }
        return@use requireNotNull(cursorOwner)
    }
}

/* A 16x16 transparent GIF, also used by winit's AppKit backend. */
private val TRANSPARENT_GIF: ByteArray = Base64.getDecoder().decode(
    "R0lGODlhEAAQAPAAAAAAAAAAACH5BAEAAAAALAAAAAAQABAAAAIOhI+py+0Po5y02ouzPgUAOw==",
)
