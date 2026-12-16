@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode

/**
 * The displays AppKit reports, derived from `NSScreen`.
 *
 * `+[NSScreen screens]` hands back an autoreleased array and `-localizedName` an autoreleased
 * string. This backend never calls `-[NSApplication run]`, so nothing would drain them: every read
 * happens inside a pool, and everything that escapes is a Kotlin value rather than a native pointer.
 */
internal object AppKitDisplays : DisplayTopology {
    override fun monitors(): List<Monitor> = autoreleasePool {
        screens().map { screen ->
            val scale = ScaleFactor(screen.backingScaleFactor().coerceAtLeast(1.0))
            AppKitMonitor(readName(screen), scale, physicalSizeOf(screen, scale))
        }
    }

    override val primary: Monitor? get() = monitors().firstOrNull()

    private fun screens(): List<NSScreen> {
        val array = NSArray(NSScreen.screens())
        val count = array.count()
        return (0 until count).map { NSScreen(array.objectAtIndex(it)) }
    }

    private fun physicalSizeOf(screen: NSScreen, scale: ScaleFactor): PhysicalSize =
        screen.frame().size.let { size ->
            PhysicalSize(
                (size.width * scale.value).roundToInt(),
                (size.height * scale.value).roundToInt(),
            )
        }

    private fun readName(screen: NSScreen): String? {
        val localized = screen.localizedName()
        return if (localized == MemorySegment.NULL) null else ObjCRuntime.toJavaString(localized)
    }
}

private class AppKitMonitor(
    override val name: String?,
    override val scale: ScaleFactor,
    override val sizePx: PhysicalSize,
) : Monitor {
    override fun videoModes(): List<VideoMode> = emptyList()

    /**
     * AppKit exposes no refresh rate for a display, and inventing one would make a consumer's frame
     * pacing look calibrated when it is not. Use `CGDisplayCopyDisplayMode` from CoreGraphics before
     * reporting a mode.
     */
    override fun currentVideoMode(): VideoMode? = null
}
