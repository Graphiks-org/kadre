package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun platformIsWindowsAndNoOptionalCapabilityIsClaimed() {
        val toolkit = Win32Toolkit()
        assertEquals(PlatformName.WINDOWS, toolkit.platform)
        Capability.entries.forEach { capability ->
            assertFalse(toolkit.supports(capability), "unexpected capability: $capability")
        }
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
            WindowAttributes(minSize = LogicalSize(320.0, 240.0)),
        )
        assertTrue(result is RequestResult.Failure)
        assertTrue(result.error is RequestError.Unsupported)
        assertTrue(host.windows().isEmpty())
    }
}
