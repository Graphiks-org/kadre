package org.graphiks.kadre.win32

import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowEvent

/** Split logical layout, scale and drawable geometry into the portable window events. */
internal fun win32GeometryEvents(
    previousSizePx: PhysicalSize,
    previousScale: ScaleFactor,
    sizePx: PhysicalSize,
    scale: ScaleFactor,
): List<WindowEvent> {
    if (sizePx == previousSizePx && scale == previousScale) return emptyList()

    val events = ArrayList<WindowEvent>(3)
    if (scale != previousScale) {
        events += WindowEvent.ScaleFactorChanged(scale, sizePx)
    }
    val sizeLogical = sizePx.toLogical(scale)
    if (sizeLogical != previousSizePx.toLogical(previousScale)) {
        events += WindowEvent.Resized(sizeLogical, scale)
    }
    if (sizePx != previousSizePx) {
        events += WindowEvent.Surface(SurfaceEvent.Resized(sizePx, scale))
    }
    return events
}

/** Apply chrome intents without disturbing unrelated native style bits. */
internal fun win32WindowStyle(currentStyle: Int, resizable: Boolean, decorations: Boolean): Int {
    var style = currentStyle
    style = if (resizable) {
        style or WS_THICKFRAME
    } else {
        style and WS_THICKFRAME.inv()
    }
    if (decorations) {
        style = style or WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX
        style = if (resizable) {
            style or WS_MAXIMIZEBOX
        } else {
            style and WS_MAXIMIZEBOX.inv()
        }
    } else {
        style = style and (WS_CAPTION or WS_SYSMENU or WS_MINIMIZEBOX or WS_MAXIMIZEBOX).inv()
    }
    return style
}

internal const val WS_THICKFRAME: Int = 0x00040000
internal const val WS_CAPTION: Int = 0x00C00000
internal const val WS_SYSMENU: Int = 0x00080000
internal const val WS_MINIMIZEBOX: Int = 0x00020000
internal const val WS_MAXIMIZEBOX: Int = 0x00010000
