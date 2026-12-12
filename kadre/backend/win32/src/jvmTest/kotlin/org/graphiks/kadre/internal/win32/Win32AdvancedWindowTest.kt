@file:OptIn(ExperimentalKadreApi::class)
package org.graphiks.kadre.internal.win32

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.graphiks.kadre.diagnostics.*
import org.graphiks.kadre.input.PointerButton
import org.graphiks.kadre.interaction.*
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.surface.*
import org.graphiks.kadre.window.*
import kotlin.test.*
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

@OptIn(DelicateKadreApi::class)
class Win32AdvancedWindowTest {
    private suspend fun fixture(block: suspend (DeterministicWin32HostPort, Window, Long) -> Unit) {
        val port = DeterministicWin32HostPort()
        Win32WindowRuntimeDriverFactory.create(port, KadrePolicies.Default.resources).use { driver ->
            val window = assertIs<WindowRequestOutcome.OpenedHere>(assertIs<KadreResult.Success<WindowRequest>>(
                driver.manager.requestWindow()).value.await()).window
            block(port, window, port.lastTopLevelHwnd())
        }
    }
    private fun image() = BinaryImage(ByteArray(16) { 0x7f }, ImageFormat.Rgba8, PhysicalSize(2, 2))

    @Test fun nativePropertiesExposeOnlyExactLevelsAndRoundTripImagesAndAffinity() = runBlocking { fixture { _, window, _ ->
        assertEquals(setOf(WindowLevel.Normal, WindowLevel.Floating), assertIs<Capability.Supported<Set<WindowLevel>>>(window.capabilities.value.level).constraints)
        val icon = image()
        val applied = assertIs<WindowUpdateOutcome.Applied>(assertIs<KadreResult.Success<WindowUpdateOutcome>>(
            window.apply(WindowUpdate(level = PropertyChange.Set(WindowLevel.Floating), icon = PropertyChange.Set(icon), contentProtection = PropertyChange.Set(true)))).value)
        assertEquals(WindowLevel.Floating, applied.state.level); assertEquals(icon, applied.state.icon); assertTrue(applied.state.contentProtection)
        window.apply(WindowUpdate(icon = PropertyChange.Clear, level = PropertyChange.Set(WindowLevel.Normal), contentProtection = PropertyChange.Set(false)))
        assertNull(window.state.value.icon); assertEquals(WindowLevel.Normal, window.state.value.level); assertFalse(window.state.value.contentProtection)
    } }

    @Test fun phaseFiveUnsupportedVariantsAreQualifiedWithoutApproximation() = runBlocking { fixture { _, window, _ ->
        val mixed = assertIs<WindowUpdateOutcome.PartiallyApplied>(assertIs<KadreResult.Success<WindowUpdateOutcome>>(window.apply(WindowUpdate(
            title = PropertyChange.Set("kept"), level = PropertyChange.Set(WindowLevel.Modal), transparency = PropertyChange.Set(true), blurBehind = PropertyChange.Set(true)))).value)
        assertEquals(setOf(WindowProperty.Level, WindowProperty.Transparency, WindowProperty.Blur), mixed.rejected.map { it.field }.toSet())
        assertEquals("kept", mixed.state.title); assertEquals(WindowLevel.Normal, mixed.state.level)
        val surface = assertIs<SurfaceUpdateOutcome.PartiallyApplied>(assertIs<KadreResult.Success<SurfaceUpdateOutcome>>(window.surface.apply(SurfaceUpdate(
            cursor = PropertyChange.Set(CursorStyle.System(CursorIcon.Grab)), hitTesting = PropertyChange.Set(HitTestingMode.Disabled), pointerCapture = PropertyChange.Set(PointerCaptureMode.Locked)))).value)
        assertEquals(3, surface.rejected.size)
        assertIs<Capability.Unsupported>(window.surface.input.state.value.capabilities.rawInput)
    } }

    @Test fun attentionIsWindowOwnedAndStopsAtClose() = runBlocking { fixture { _, window, _ ->
        assertIs<KadreResult.Success<Unit>>(window.requestAttention(WindowAttention.Informational))
        assertIs<KadreResult.Success<Unit>>(window.requestAttention(WindowAttention.Critical))
        assertIs<KadreResult.Success<Unit>>(window.requestAttention(WindowAttention.None))
        window.close()
        assertIs<KadreResult.Failure>(window.requestAttention(WindowAttention.Critical))
    } }

    @Test fun levelChangesDuringBorderlessSurviveWindowedRestoration() = runBlocking { fixture { _, window, _ ->
        window.apply(WindowUpdate(fullscreen = PropertyChange.Set(FullscreenMode.Borderless)))
        window.apply(WindowUpdate(level = PropertyChange.Set(WindowLevel.Floating)))
        window.apply(WindowUpdate(fullscreen = PropertyChange.Set(FullscreenMode.Windowed)))
        assertEquals(WindowLevel.Floating, window.state.value.level)
        window.apply(WindowUpdate(fullscreen = PropertyChange.Set(FullscreenMode.Borderless)))
        window.apply(WindowUpdate(level = PropertyChange.Set(WindowLevel.Normal)))
        window.apply(WindowUpdate(fullscreen = PropertyChange.Set(FullscreenMode.Windowed)))
        assertEquals(WindowLevel.Normal, window.state.value.level)
    } }
}
