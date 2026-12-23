package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.graphiks.kffi.win32.generated.DefWindowProcW
import org.graphiks.kffi.win32.managed.Win32DisplayFlags
import org.graphiks.kffi.win32.managed.Win32DisplaySettings
import org.graphiks.kffi.win32.managed.Win32Displays
import org.graphiks.kffi.win32.managed.Win32DpiAwareness
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.junit.jupiter.api.Assumptions.assumeTrue

class Win32WindowNativeTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun placementAndDpiContextRoundTripThroughTargetModule() {
        Win32ManagedWindow.open("kadre-target") { hwnd, message, wParam, lParam ->
            DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
        }.use { window ->
            val initial = Win32WindowNative.readPlacement(window.hwnd)
            val hidden = initial.copy(showCmd = 0)
            val readback = Win32WindowNative.writePlacement(window.hwnd, hidden)
            // showCmd is the last shown state, not current visibility; SW_HIDE is not read back.
            assertEquals(hidden.copy(showCmd = readback.showCmd), readback)
            assertFalse(Win32WindowProperties.read(window.hwnd).visible)
        }

        val original = Win32WindowNative.currentDpiContext()
        try {
            val previous = Win32WindowNative.setDpiContext(Win32DpiAwareness.PER_MONITOR_AWARE_V2)
            assertTrue(Win32WindowNative.dpiContextsEqual(original, previous))
            assertTrue(
                Win32WindowNative.dpiContextsEqual(
                    Win32DpiAwareness.PER_MONITOR_AWARE_V2,
                    Win32WindowNative.currentDpiContext(),
                ),
            )
        } finally {
            Win32WindowNative.setDpiContext(original)
        }
        assertTrue(Win32WindowNative.dpiContextsEqual(original, Win32WindowNative.currentDpiContext()))
    }

    @Test
    fun displayModeProbeRunsThroughTargetModule() {
        val display = Win32Displays.snapshot().first()
        val result = Win32WindowNative.probeDisplayMode(
            display,
            Win32DisplayFlags.ENUM_CURRENT_SETTINGS,
        )
        assertEquals(Win32DisplaySettings.DISP_CHANGE_SUCCESSFUL, result)
    }
}
