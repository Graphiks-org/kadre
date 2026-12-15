@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kadre.DisplayTopology
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.VideoMode

/** The displays AppKit reports, derived from `NSScreen`. */
internal object AppKitDisplays : DisplayTopology {
    override fun monitors(): List<Monitor> = screens().map(::AppKitMonitor)

    override val primary: Monitor? get() = screens().firstOrNull()?.let(::AppKitMonitor)

    private fun screens(): List<NSScreen> {
        val array = NSArray(NSScreen.screens())
        val count = array.count()
        return (0 until count).map { NSScreen(array.objectAtIndex(it)) }
    }
}

private class AppKitMonitor(private val screen: NSScreen) : Monitor {
    override val name: String? = readName()

    override val scale: ScaleFactor = ScaleFactor(screen.backingScaleFactor())

    override val sizePx: PhysicalSize = screen.frame().size.let { size ->
        PhysicalSize(
            (size.width * scale.value).roundToInt(),
            (size.height * scale.value).roundToInt(),
        )
    }

    override fun videoModes(): List<VideoMode> = emptyList()

    /**
     * AppKit exposes no refresh rate for a display, and inventing one would make a consumer's frame
     * pacing look calibrated when it is not. Use `CGDisplayCopyDisplayMode` from CoreGraphics before
     * reporting a mode.
     */
    override fun currentVideoMode(): VideoMode? = null

    private fun readName(): String? {
        val localized = screen.localizedName()
        return if (localized == MemorySegment.NULL) null else ObjCRuntime.toJavaString(localized)
    }
}
