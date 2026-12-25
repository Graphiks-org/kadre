package org.graphiks.kadre.win32

import org.graphiks.kadre.CursorIcon

internal const val WIN32_WM_SETCURSOR: Int = 0x0020
internal const val WIN32_HTCLIENT: Int = 0x0001

/** Returns the shared system cursor resource, or null when visibility is the portable operation. */
internal fun win32CursorResource(icon: CursorIcon): Int? = when (icon) {
    CursorIcon.DEFAULT -> IDC_ARROW
    CursorIcon.CROSSHAIR -> IDC_CROSS
    CursorIcon.POINTER -> IDC_HAND
    CursorIcon.TEXT -> IDC_IBEAM
    CursorIcon.MOVE -> IDC_SIZEALL
    CursorIcon.NOT_ALLOWED -> IDC_NO
    CursorIcon.WAIT -> IDC_WAIT
    CursorIcon.HELP -> IDC_HELP
    CursorIcon.RESIZE_VERTICAL -> IDC_SIZENS
    CursorIcon.RESIZE_HORIZONTAL -> IDC_SIZEWE
    CursorIcon.RESIZE_DIAGONAL_NWSE -> IDC_SIZENWSE
    CursorIcon.RESIZE_DIAGONAL_NESW -> IDC_SIZENESW
    CursorIcon.NONE -> null
}

private const val IDC_ARROW: Int = 32512
private const val IDC_IBEAM: Int = 32513
private const val IDC_WAIT: Int = 32514
private const val IDC_CROSS: Int = 32515
private const val IDC_SIZENWSE: Int = 32642
private const val IDC_SIZENESW: Int = 32643
private const val IDC_SIZEWE: Int = 32644
private const val IDC_SIZENS: Int = 32645
private const val IDC_SIZEALL: Int = 32646
private const val IDC_NO: Int = 32648
private const val IDC_HAND: Int = 32649
private const val IDC_HELP: Int = 32651
