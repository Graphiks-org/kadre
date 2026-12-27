@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.NSStringFromClass

/**
 * Test-only lookup of kadre's own native windows by their managed content-view class.
 *
 * Adopting `NSTextInputClient` makes AppKit order in its own auxiliary text-input window
 * (TUINSWindow) after the first loop turn, so `NSApplication.windows()` is no longer guaranteed to
 * list only kadre windows. Window identity is therefore the content view's native class: every
 * kadre content view is an `ObjCManagedClass` instance whose class name starts with
 * [MANAGED_CONTENT_VIEW_CLASS_PREFIX], while AppKit's auxiliary windows host plain `NSView`
 * content. Class names are copied into Kotlin strings inside the autorelease pool, so no borrowed
 * pointer escapes these helpers.
 */
internal object AppKitNativeWindowLookup {
    /** Native class-name prefix every kadre managed content view carries. */
    private const val MANAGED_CONTENT_VIEW_CLASS_PREFIX = "KFFIManaged_"

    /** All currently listed kadre windows, selected by managed content-view class prefix. */
    fun kadreWindows(): List<NSWindow> = autoreleasePool {
        val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
        (0L until windows.count())
            .map { index -> NSWindow(windows.objectAtIndex(index)) }
            .filter { window -> isKadreWindow(window) }
    }

    /**
     * The single kadre window, or null unless exactly one exists. Replaces lookups that assumed
     * `NSApplication.windows()` count == 1 or took index 0, so AppKit's auxiliary text-input window
     * can neither be mistaken for the kadre window nor make the lookup ambiguous.
     */
    fun onlyKadreWindow(): NSWindow? {
        val windows = kadreWindows()
        return if (windows.size == 1) windows.single() else null
    }

    private fun isKadreWindow(window: NSWindow): Boolean {
        val contentView = window.contentView()
        if (contentView == MemorySegment.NULL) return false
        val contentClass = ObjCRuntime.msgSend(
            ValueLayout.ADDRESS,
            contentView,
            ObjCRuntime.sel("class"),
        ) as MemorySegment
        if (contentClass == MemorySegment.NULL) return false
        // Copied to a Kotlin string inside the caller's autorelease pool.
        val className = ObjCRuntime.toJavaString(NSStringFromClass(contentClass))
        return className.startsWith(MANAGED_CONTENT_VIEW_CLASS_PREFIX)
    }
}
