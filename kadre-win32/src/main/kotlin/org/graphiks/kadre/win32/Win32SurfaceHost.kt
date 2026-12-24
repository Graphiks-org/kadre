package org.graphiks.kadre.win32

import org.graphiks.kadre.Insets
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceHost

/** Handle and geometry of one owned Win32 surface. */
internal class Win32SurfaceHost(
    surface: NativeSurface.Win32,
    override val sizePx: PhysicalSize,
    override val scale: ScaleFactor,
) : SurfaceHost {
    override var current: NativeSurface? = surface
        private set

    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)

    override val insets: Insets = Insets.ZERO

    /** Invalidate the handle before the HWND is destroyed or its route is revoked. */
    fun invalidate() {
        current = null
    }
}
