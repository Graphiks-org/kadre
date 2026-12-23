package org.graphiks.kadre.win32

import org.graphiks.kffi.win32.managed.Win32DisplaySettings
import org.graphiks.kffi.win32.managed.Win32DisplaySnapshotValue
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32DpiContext
import org.graphiks.kffi.win32.managed.Win32PlacementValue
import org.graphiks.kffi.win32.managed.Win32WindowPlacement

/** Native primitives used by the Win32 runtime; public capabilities are added separately. */
internal object Win32WindowNative {
    fun readPlacement(hwnd: Long): Win32PlacementValue = Win32WindowPlacement.read(hwnd)

    fun writePlacement(hwnd: Long, value: Win32PlacementValue): Win32PlacementValue =
        Win32WindowPlacement.write(hwnd, value)

    fun currentDpiContext(): Win32DpiContext = Win32DpiAwareness.currentThreadContext()

    fun setDpiContext(context: Win32DpiContext): Win32DpiContext =
        Win32DpiAwareness.setThreadContext(context)

    fun dpiContextsEqual(first: Win32DpiContext, second: Win32DpiContext): Boolean =
        Win32DpiAwareness.areEqual(first, second)

    fun probeDisplayMode(display: Win32DisplaySnapshotValue, modeIndex: Int): Int =
        Win32DisplaySettings.probe(display, modeIndex)
}
