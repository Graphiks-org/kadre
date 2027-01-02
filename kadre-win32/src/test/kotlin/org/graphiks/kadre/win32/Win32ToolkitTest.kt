package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.Application
import org.graphiks.kadre.Capability
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PlatformName
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes

class Win32ToolkitTest {
    @Test
    fun platformIsWindowsAndClaimsOnlyImplementedCapabilities() {
        val toolkit = Win32Toolkit()
        assertEquals(PlatformName.WINDOWS, toolkit.platform)
        val expected = setOf(
            Capability.WINDOW_CHROME,
            Capability.WINDOW_POSITION,
            Capability.DECORATIONS,
            Capability.DISPLAY_TOPOLOGY,
            Capability.DISPLAY_HOTPLUG,
            Capability.KEYBOARD,
            Capability.POINTER,
            Capability.CURSOR_ICON,
            Capability.CURSOR_POSITION,
            Capability.POINTER_LOCK,
            Capability.GAMEPAD,
            Capability.EXCLUSIVE_FULLSCREEN,
        )
        assertEquals(expected, Capability.entries.filter { toolkit.supports(it) }.toSet())
    }

    @Test
    fun anyThreadIsRejectedBeforeAnyNativeResourceIsCreated() {
        val toolkit = Win32Toolkit()
        assertFailsWith<IllegalArgumentException> {
            toolkit.createEventLoop(EventLoopConfig(anyThread = true))
        }
    }

    @Test
    fun closeBeforeRunIsIdempotentAndPreventsNativeStartup() {
        val loop = Win32Toolkit().createEventLoop(EventLoopConfig())
        loop.close()
        loop.close()
        assertFailsWith<IllegalStateException> {
            loop.runBlocking(object : Application {})
        }
    }

    @Test
    fun invalidCreationAttributesAreRejectedBeforeNativeCreation() {
        val host = Win32Host {}
        val result = host.createWindow(WindowAttributes(size = LogicalSize(0.0, 720.0)))
        assertTrue(result is RequestResult.Failure)
        assertTrue(result.error is RequestError.Invalid)
        assertTrue(host.windows().isEmpty())
    }

    @Test
    fun unsupportedCreationAttributesAreRejectedBeforeNativeCreation() {
        val host = Win32Host {}
        val result = host.createWindow(
            WindowAttributes(appId = "kadre.win32.unsupported"),
        )
        assertTrue(result is RequestResult.Failure)
        assertTrue(result.error is RequestError.Unsupported)
        assertTrue(host.windows().isEmpty())
    }

    @Test
    fun activateOnShowFalseIsRejectedBeforeNativeCreation() {
        val host = Win32Host {}
        val result = host.createWindow(
            WindowAttributes(activateOnShow = false),
        )
        assertTrue(result is RequestResult.Failure)
        assertTrue(result.error is RequestError.Unsupported)
        assertTrue(host.windows().isEmpty())
    }

    @Test
    fun defaultCreationAttributesPassWin32Validation() {
        assertNull(Win32Window.validateAttributes(WindowAttributes(), null))
        assertNull(
            Win32Window.validateAttributes(WindowAttributes(activateOnShow = true), null),
        )
    }

    @Test
    fun activateOnShowFalseFailsWin32Validation() {
        val error = Win32Window.validateAttributes(WindowAttributes(activateOnShow = false), null)
        assertTrue(error is RequestError.Unsupported, "expected Unsupported, got $error")
    }

    @Test
    fun nonEmptyAppIdStillFailsWin32Validation() {
        val error = Win32Window.validateAttributes(
            WindowAttributes(appId = "kadre.win32.unsupported"),
            null,
        )
        assertTrue(error is RequestError.Unsupported, "expected Unsupported, got $error")
    }
}
