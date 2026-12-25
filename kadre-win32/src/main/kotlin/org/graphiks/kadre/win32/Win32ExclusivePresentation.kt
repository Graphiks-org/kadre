package org.graphiks.kadre.win32

import org.graphiks.kffi.win32.managed.Win32ExclusiveWindowPresentationServices
import org.graphiks.kffi.win32.managed.Win32WindowPresentationOpenResult

/** Opening seam for the exclusive controller; portable tests supply their own factory. */
internal fun interface Win32ExclusivePresentationLeaseFactory {
    fun open(hwnd: Long): Win32WindowPresentationOpenResult
}

/** Opens the managed KFFI presentation lease directly, without a window-native adapter. */
internal fun openWin32ExclusivePresentation(hwnd: Long): Win32WindowPresentationOpenResult =
    Win32ExclusiveWindowPresentationServices.open(hwnd)
