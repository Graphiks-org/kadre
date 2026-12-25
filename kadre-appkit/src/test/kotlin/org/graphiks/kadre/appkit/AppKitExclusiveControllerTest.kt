@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.VideoMode
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.appkit.CGDisplayBoundsSnapshot
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLease
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLeaseOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeFailure
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeOperation
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReadback
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReleaseResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayTerminal
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationCloseResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationFailure
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationLease
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationOperation
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadback
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadbackResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationRestoreResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationTerminalRestoration

/**
 * The composition of the kffi window-presentation and exclusive-display leases behind one
 * [AppKitExclusiveController].
 *
 * Every lease, factory, resolver and clock is a deterministic fake that records an event list, so
 * none of this needs AppKit or CoreGraphics: what is checked is the ordering contract — guards
 * refuse before any factory call, entry opens the window lease, then the display lease, then
 * presents; a repeated identical request is a no-op only after both readbacks certify the state;
 * and every failure after mutation rolls back in window-then-display order without ever discarding
 * a recovery lease.
 */
class AppKitExclusiveControllerTest {

    @Test
    fun enterBeforeMacOs26IsUnsupportedWithoutTouchingAnything() {
        val harness = ControllerHarness(macOs26OrLater = false)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertUnsupported(result)
        assertEquals(emptyList(), harness.events)
        assertEquals(emptyList(), harness.resolver.requests)
    }

    @Test
    fun enterChecksThePlatformGateBeforeVisibility() {
        val harness = ControllerHarness(macOs26OrLater = false)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = false)

        assertUnsupported(result)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun enterWithAnInvisibleWindowIsInvalidWithoutTouchingAnything() {
        val harness = ControllerHarness()

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = false)

        assertInvalid(result)
        assertEquals(emptyList(), harness.events)
        assertEquals(emptyList(), harness.resolver.requests)
    }

    @Test
    fun chromeExclusiveEntryOnWrongThreadIsInvalidBeforeNativeOrControllerWork() {
        val harness = ControllerHarness(
            resolverResults = listOf(
                RequestResult.Failure(RequestError.Platform(0L, "resolver must not run")),
            ),
        )
        val window = FakeChromeWindow()
        val chrome = harness.chrome(window, isMainThread = { false })

        val outcome = runCatching { chrome.setFullscreen(FullscreenMode.Exclusive()) }

        assertNull(
            outcome.exceptionOrNull(),
            "wrong-thread entry threw; window=${window.calls} resolver=${harness.resolver.requests} " +
                "events=${harness.events}",
        )
        assertInvalid(outcome.getOrThrow())
        assertEquals(emptyList(), window.calls)
        assertEquals(emptyList(), harness.resolver.requests)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun chromeExclusiveExitOnWrongThreadIsInvalidBeforeCleanup() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        val windowLease = harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored()),
        )
        val displayLease = harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        val window = FakeChromeWindow()
        var mainThread = true
        val chrome = harness.chrome(window, isMainThread = { mainThread })
        assertTrue(chrome.setFullscreen(FullscreenMode.Exclusive()) is RequestResult.Success<*>)
        val eventsAfterEntry = harness.events.toList()
        val callsAfterEntry = window.calls.toList()
        mainThread = false

        val outcome = runCatching { chrome.setFullscreen(null) }

        assertNull(
            outcome.exceptionOrNull(),
            "wrong-thread exit threw; window=${window.calls} events=${harness.events}",
        )
        assertInvalid(outcome.getOrThrow())
        assertEquals(callsAfterEntry, window.calls)
        assertEquals(eventsAfterEntry, harness.events)
        assertEquals(0, windowLease.restoreCount)
        assertEquals(0, windowLease.closeCount)
        assertEquals(0, displayLease.releaseCount)
    }

    @Test
    fun chromeBorderlessOnMainThreadDefersContradictoryToggleUntilMaskEdge() {
        val harness = ControllerHarness()
        val window = FakeChromeWindow()
        val chrome = harness.chrome(window, isMainThread = { true })

        assertTrue(chrome.setFullscreen(FullscreenMode.Borderless) is RequestResult.Success<*>)
        assertTrue(chrome.setFullscreen(null) is RequestResult.Success<*>)
        assertEquals(listOf("visible", "toggle"), window.calls)

        chrome.observeFullscreen(reportedFullscreen = true)

        assertEquals(listOf("visible", "toggle", "toggle"), window.calls)
        assertEquals(emptyList(), harness.events)
        assertEquals(emptyList(), harness.resolver.requests)
    }

    @Test
    fun exclusiveCreationOnWrongThreadIsInvalidBeforeAllocationOrCapture() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        var allocations = 0

        val outcome = runCatching {
            createWindowForThreadTest(
                harness = harness,
                attributes = WindowAttributes(
                    visible = true,
                    fullscreen = FullscreenMode.Exclusive(),
                ),
                isMainThread = { false },
                allocateWindow = {
                    allocations++
                    throw IllegalStateException("unexpected native allocation")
                },
            )
        }

        assertNull(
            outcome.exceptionOrNull(),
            "wrong-thread creation threw; allocations=$allocations resolver=${harness.resolver.requests} " +
                "events=${harness.events}",
        )
        assertInvalid(outcome.getOrThrow())
        assertEquals(0, allocations)
        assertEquals(emptyList(), harness.resolver.requests)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun exclusiveCreationOnMainThreadKeepsPlatformBeforeVisibility() {
        val harness = ControllerHarness(macOs26OrLater = false)
        var allocations = 0

        val result = createWindowForThreadTest(
            harness = harness,
            attributes = WindowAttributes(
                visible = false,
                fullscreen = FullscreenMode.Exclusive(),
            ),
            isMainThread = { true },
            allocateWindow = {
                allocations++
                throw IllegalStateException("unexpected native allocation")
            },
        )

        assertTrue(
            result is RequestResult.Failure && result.error is RequestError.Unsupported,
            result.toString(),
        )
        assertEquals(0, allocations)
        assertEquals(emptyList(), harness.resolver.requests)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun exclusiveCreationOnMacOs26KeepsInvisibleInvalidBeforeAllocation() {
        val harness = ControllerHarness(macOs26OrLater = true)
        var allocations = 0

        val result = createWindowForThreadTest(
            harness = harness,
            attributes = WindowAttributes(
                visible = false,
                fullscreen = FullscreenMode.Exclusive(),
            ),
            isMainThread = { true },
            allocateWindow = {
                allocations++
                throw IllegalStateException("unexpected native allocation")
            },
        )

        assertInvalid(result)
        assertEquals(0, allocations)
        assertEquals(emptyList(), harness.resolver.requests)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun enterWhileBorderlessIsActiveIsInvalidAndAsksForNullFirst() {
        val harness = ControllerHarness(borderlessActive = true)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertInvalid(result)
        assertTrue(error.message.contains("setFullscreen(null)"), error.message)
        assertEquals(emptyList(), harness.events)
        assertEquals(emptyList(), harness.resolver.requests)
    }

    @Test
    fun enterWithAFailingResolutionStopsBeforeAnyFactoryCall() {
        val harness = ControllerHarness(
            resolverResults = listOf(
                RequestResult.Failure(RequestError.Invalid("no native mode matches the request")),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertInvalid(result)
        assertEquals("no native mode matches the request", error.message)
        assertEquals(emptyList(), harness.events)
        assertEquals(listOf(SCREEN_ADDRESS), harness.resolver.requests.map { it.first })
    }

    @Test
    fun enterOpensTheWindowLeaseThenTheDisplayLeaseThenPresents() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        val windowLease = harness.windowLease(presentResults = listOf(presented()))
        val displayLease = harness.displayLease(readbackResults = listOf(displayCaptured()))

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(listOf("openWindow", "openDisplay:42:7", "present:42"), harness.events)
        assertTrue(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
        assertEquals(1, displayLease.readbackCount)
        assertEquals(0, windowLease.readbackCount)
        assertEquals(listOf(DISPLAY_ID to MODE_IDENTITY), harness.displayFactory.requests)
    }

    @Test
    fun windowOpenUnavailablePlatformIsUnsupported() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowFactory.queue(ExclusiveWindowPresentationOpenResult.UnavailablePlatform)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertUnsupported(result)
        assertEquals(listOf("openWindow"), harness.events)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun windowOpenWrongThreadIsInvalid() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowFactory.queue(ExclusiveWindowPresentationOpenResult.WrongThread)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertInvalid(result)
        assertEquals(listOf("openWindow"), harness.events)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun windowOpenDuplicateLeaseIsPlatform() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowFactory.queue(ExclusiveWindowPresentationOpenResult.DuplicateWindowLease)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertPlatform(result)
        assertEquals(listOf("openWindow"), harness.events)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun windowOpenWindowGoneIsPlatform() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowFactory.queue(ExclusiveWindowPresentationOpenResult.WindowGone)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertPlatform(result)
        assertEquals(listOf("openWindow"), harness.events)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun windowOpenFailureReportsTheOperationAndMessage() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowFactory.queue(
            ExclusiveWindowPresentationOpenResult.Failed(
                windowFailure(ExclusiveWindowPresentationOperation.Snapshot, "snapshot failed"),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertEquals("Snapshot: snapshot failed", error.message)
        assertEquals(listOf("openWindow"), harness.events)
    }

    @Test
    fun displayFailureBeforeCaptureRollsBackTheWindowLease() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(restoreResults = listOf(restored()))
        harness.displayFactory.queue(
            ExclusiveDisplayLeaseOpenResult.FailedBeforeCapture(
                displayFailure(ExclusiveDisplayNativeOperation.CopyInitialMode, "no display"),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertEquals("CopyInitialMode: no display", error.message)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "restoreWindow", "closeWindow"),
            harness.events,
        )
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun displayFailureAfterCapturePreservesTheRecoveryLease() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(restoreResults = listOf(restored()))
        val recoveryLease = FakeDisplayLease(
            DISPLAY_ID,
            harness.events,
            releaseResults = listOf(capturedRelease()),
            readbackResults = emptyList(),
        )
        harness.displayFactory.queue(
            failedAfterCapture(
                terminal = ExclusiveDisplayTerminal.Captured(MODE_IDENTITY),
                cleanup = capturedRelease(),
                recovery = recoveryLease,
                failure = displayFailure(ExclusiveDisplayNativeOperation.SetTargetMode, "mode rejected"),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertTrue(error.message.contains("SetTargetMode: mode rejected"), error.message)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "restoreWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertTrue(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
        assertEquals(1, recoveryLease.releaseCount)
        assertEquals(0, harness.recoveries.pendingCount)
    }

    @Test
    fun displayFailureAfterCaptureWithConfirmedReleaseLeavesNoRecovery() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(restoreResults = listOf(restored()))
        val released = ExclusiveDisplayReleaseResult(ExclusiveDisplayTerminal.Released(MODE_IDENTITY), emptyList())
        harness.displayFactory.queue(
            failedAfterCapture(
                terminal = ExclusiveDisplayTerminal.Released(MODE_IDENTITY),
                cleanup = released,
                recovery = null,
                failure = displayFailure(ExclusiveDisplayNativeOperation.Readback, "uncertain readback"),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertPlatform(result)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "restoreWindow", "closeWindow"),
            harness.events,
        )
        assertFalse(harness.controller.isRecovery)
        assertEquals(0, harness.recoveries.pendingCount)
    }

    @Test
    fun presentFailureRestoresTheWindowBeforeReleasingTheDisplay() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(
                ExclusiveWindowPresentationResult.Failed(
                    windowFailure(ExclusiveWindowPresentationOperation.PresentFrame, "frame rejected"),
                ),
            ),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(releaseResults = listOf(released()))

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertEquals("PresentFrame: frame rejected", error.message)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun presentFailureWithAnUnconfirmedDisplayReleaseEntersRecovery() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(
                ExclusiveWindowPresentationResult.Failed(
                    windowFailure(ExclusiveWindowPresentationOperation.PresentBorderless, "style rejected"),
                ),
            ),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(
            releaseResults = listOf(
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "capture busy")),
            ),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertTrue(error.message.contains("PresentBorderless: style rejected"), error.message)
        assertTrue(error.message.contains("ReleaseCapture: capture busy"), error.message)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "present:42", "restoreWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertTrue(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun presentWithAMissingTargetScreenIsInvalidAndStillRollsBack() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(ExclusiveWindowPresentationResult.MissingTargetScreen(DISPLAY_ID)),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(releaseResults = listOf(released()))

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertInvalid(result)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun presentWithoutACertifiedDisplayCaptureRollsBack() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured(modeIdentity = 999L)),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertTrue(error.message.contains("did not certify"), error.message)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun identicalActiveRequestIsACertifiedNoOp() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget(), successTarget()))
        val windowLease = harness.windowLease(
            presentResults = listOf(presented()),
            readbackResults = listOf(
                ExclusiveWindowPresentationReadbackResult.Readback(presentedReadback()),
            ),
        )
        val displayLease = harness.displayLease(
            readbackResults = listOf(displayCaptured(), displayCaptured()),
        )
        val request = FullscreenMode.Exclusive()
        assertTrue(harness.controller.enter(request, visible = true) is RequestResult.Success<*>)
        val eventsAfterEntry = harness.events.toList()

        val result = harness.controller.enter(request, visible = true)

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(eventsAfterEntry, harness.events)
        assertEquals(2, harness.resolver.requests.size)
        assertEquals(1, windowLease.readbackCount)
        assertEquals(2, displayLease.readbackCount)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun identicalActiveRequestWithADivergentWindowReadbackIsPlatform() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget(), successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            readbackResults = listOf(
                ExclusiveWindowPresentationReadbackResult.Readback(presentedReadback().copy(level = 0L)),
            ),
        )
        harness.displayLease(readbackResults = listOf(displayCaptured(), displayCaptured()))
        val request = FullscreenMode.Exclusive()
        assertTrue(harness.controller.enter(request, visible = true) is RequestResult.Success<*>)
        val eventsAfterEntry = harness.events.toList()

        val result = harness.controller.enter(request, visible = true)

        assertPlatform(result)
        assertEquals(eventsAfterEntry, harness.events)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun identicalActiveRequestWithAnUncertifiedDisplayReadbackIsPlatform() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget(), successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            readbackResults = listOf(
                ExclusiveWindowPresentationReadbackResult.Readback(presentedReadback()),
            ),
        )
        harness.displayLease(
            readbackResults = listOf(
                displayCaptured(),
                ExclusiveDisplayReadback(ExclusiveDisplayTerminal.Unknown),
            ),
        )
        val request = FullscreenMode.Exclusive()
        assertTrue(harness.controller.enter(request, visible = true) is RequestResult.Success<*>)
        val eventsAfterEntry = harness.events.toList()

        val result = harness.controller.enter(request, visible = true)

        assertPlatform(result)
        assertEquals(eventsAfterEntry, harness.events)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun differentActiveRequestIsInvalidAndAsksForNullFirst() {
        val harness = ControllerHarness(
            resolverResults = listOf(successTarget(), successTarget(modeIdentity = 8L)),
        )
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(readbackResults = listOf(displayCaptured()))
        assertTrue(
            harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>,
        )
        val eventsAfterEntry = harness.events.toList()

        val result = harness.controller.enter(
            FullscreenMode.Exclusive(mode = VideoMode(PhysicalSize(1280, 720), 60_000)),
            visible = true,
        )

        val error = assertInvalid(result)
        assertTrue(error.message.contains("setFullscreen(null)"), error.message)
        assertEquals(eventsAfterEntry, harness.events)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun activeRequestWithAFailingResolutionReturnsThatFailure() {
        val harness = ControllerHarness(
            resolverResults = listOf(
                successTarget(),
                RequestResult.Failure(RequestError.Invalid("the monitor is not one of the current displays")),
            ),
        )
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(readbackResults = listOf(displayCaptured()))
        assertTrue(
            harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>,
        )
        val eventsAfterEntry = harness.events.toList()

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertInvalid(result)
        assertEquals("the monitor is not one of the current displays", error.message)
        assertEquals(eventsAfterEntry, harness.events)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun exitWhenIdleIsSuccessWithoutEvents() {
        val harness = ControllerHarness()

        val result = harness.controller.exit()

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(emptyList(), harness.events)
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun exitRestoresTheWindowThenReleasesTheDisplayThenClosesTheWindowLease() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val result = harness.controller.exit()

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun exitAttemptsDisplayReleaseEvenWhenWindowRestorationIsPartial() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        val windowLease = harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(
                ExclusiveWindowPresentationRestoreResult.PartiallyRestored(
                    readback = null,
                    failures = listOf(
                        windowFailure(ExclusiveWindowPresentationOperation.RestoreFrame, "frame stuck"),
                    ),
                ),
                restored(),
            ),
        )
        val displayLease = harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val result = harness.controller.exit()

        val error = assertPlatform(result)
        assertTrue(error.message.contains("RestoreFrame: frame stuck"), error.message)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "present:42", "restoreWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertEquals(1, displayLease.releaseCount)
        assertEquals(0, windowLease.closeCount)
        assertTrue(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun nextExitRetriesThePreservedWindowLease() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(
                ExclusiveWindowPresentationRestoreResult.PartiallyRestored(
                    readback = null,
                    failures = listOf(
                        windowFailure(ExclusiveWindowPresentationOperation.RestoreFrame, "frame stuck"),
                    ),
                ),
                restored(),
            ),
        )
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        assertTrue(harness.controller.exit() is RequestResult.Failure)
        assertTrue(harness.controller.isRecovery)

        val result = harness.controller.exit()

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "restoreWindow",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun exitPreservesAnUnreleasedDisplayLeaseForTheNextExit() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored(), restored()),
        )
        val displayLease = harness.displayLease(
            releaseResults = listOf(
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "capture busy")),
                released(),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val first = harness.controller.exit()

        val firstError = assertPlatform(first)
        assertTrue(firstError.message.contains("ReleaseCapture: capture busy"), firstError.message)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "present:42", "restoreWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertTrue(harness.controller.isRecovery)

        val second = harness.controller.exit()

        assertTrue(second is RequestResult.Success<*>, second.toString())
        assertEquals(2, displayLease.releaseCount)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun exitAggregatesWindowAndDisplayFailures() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(
                ExclusiveWindowPresentationRestoreResult.PartiallyRestored(
                    readback = null,
                    failures = listOf(
                        windowFailure(ExclusiveWindowPresentationOperation.RestoreStyle, "style stuck"),
                    ),
                ),
            ),
        )
        harness.displayLease(
            releaseResults = listOf(
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "capture busy")),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val result = harness.controller.exit()

        val error = assertPlatform(result)
        assertTrue(error.message.contains("RestoreStyle: style stuck"), error.message)
        assertTrue(error.message.contains("ReleaseCapture: capture busy"), error.message)
        assertTrue(harness.controller.isRecovery)
    }

    @Test
    fun enterDuringIncompleteRecoveryRetriesCleanupAndRefusesNewPresentation() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(
                restored(),
                ExclusiveWindowPresentationRestoreResult.PartiallyRestored(
                    readback = null,
                    failures = listOf(
                        windowFailure(ExclusiveWindowPresentationOperation.RestoreLevel, "level stuck"),
                    ),
                ),
            ),
        )
        harness.displayLease(
            releaseResults = listOf(
                capturedRelease(),
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "still busy")),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        assertTrue(harness.controller.exit() is RequestResult.Failure)
        assertTrue(harness.controller.isRecovery)
        val eventsAfterFailedExit = harness.events.toList()

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertPlatform(result)
        assertTrue(error.message.contains("RestoreLevel: level stuck"), error.message)
        assertTrue(error.message.contains("ReleaseCapture: still busy"), error.message)
        assertEquals(eventsAfterFailedExit + listOf("restoreWindow", "releaseDisplay:42"), harness.events)
        assertEquals(1, harness.resolver.requests.size)
        assertEquals(1, harness.events.count { it == "openWindow" })
        assertTrue(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun enterDuringRecoveryProceedsWhenCleanupCompletes() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget(), successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored(), restored()),
        )
        harness.displayLease(
            releaseResults = listOf(capturedRelease(), released()),
            readbackResults = listOf(displayCaptured()),
        )
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(readbackResults = listOf(displayCaptured()))
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        assertTrue(harness.controller.exit() is RequestResult.Failure)
        assertTrue(harness.controller.isRecovery)

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
                "openWindow",
                "openDisplay:42:7",
                "present:42",
            ),
            harness.events,
        )
        assertEquals(2, harness.resolver.requests.size)
        assertTrue(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun closeWhenIdleDoesNothingAndIsIdempotent() {
        val harness = ControllerHarness()

        val first = harness.controller.close()

        assertEquals(emptyList(), first)
        assertEquals(emptyList(), harness.events)

        val second = harness.controller.close()

        assertEquals(emptyList(), second)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun closeFromActiveClosesTheWindowLeaseAndReleasesTheDisplay() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val failures = harness.controller.close()

        assertEquals(emptyList(), failures)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "present:42", "closeWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertEquals(0, harness.recoveries.pendingCount)
        assertFalse(harness.controller.isActive)
        assertFalse(harness.controller.isRecovery)
    }

    @Test
    fun closeTransfersAnUnreleasedDisplayLeaseToTheRecoveryRegistry() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(presentResults = listOf(presented()))
        val displayLease = harness.displayLease(
            releaseResults = listOf(
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "capture busy")),
                released(),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val failures = harness.controller.close()

        assertEquals(listOf("ReleaseCapture: capture busy"), failures)
        assertEquals(1, harness.recoveries.pendingCount)
        assertEquals(1, displayLease.releaseCount)
        assertFalse(harness.controller.isActive)

        // The registry now owns the very same lease: its first attempt is immediate and releases it.
        val report = harness.recoveries.retry()

        assertEquals(2, displayLease.releaseCount)
        assertEquals(0, report.pendingCount)
        assertEquals(0, harness.recoveries.pendingCount)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "closeWindow",
                "releaseDisplay:42",
                "releaseDisplay:42",
            ),
            harness.events,
        )
    }

    @Test
    fun closeAggregatesTerminalWindowCleanupFailures() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            closeResult = terminatedClose(
                restoration = ExclusiveWindowPresentationTerminalRestoration.PartiallyRestored(
                    readback = null,
                    failures = listOf(
                        windowFailure(ExclusiveWindowPresentationOperation.VerifyRestorationLevel, "level stuck"),
                    ),
                ),
                cleanupFailures = listOf(
                    windowFailure(ExclusiveWindowPresentationOperation.ReleaseOwner, "owner leak"),
                ),
            ),
        )
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val failures = harness.controller.close()

        assertEquals(listOf("VerifyRestorationLevel: level stuck", "ReleaseOwner: owner leak"), failures)
        assertEquals(
            listOf("openWindow", "openDisplay:42:7", "present:42", "closeWindow", "releaseDisplay:42"),
            harness.events,
        )
        assertEquals(0, harness.recoveries.pendingCount)
    }

    @Test
    fun closeFromRecoveryClosesTheWindowAndTransfersTheDisplayLease() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(
            presentResults = listOf(presented()),
            restoreResults = listOf(restored()),
        )
        harness.displayLease(
            releaseResults = listOf(
                capturedRelease(),
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "still busy")),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        assertTrue(harness.controller.exit() is RequestResult.Failure)
        assertTrue(harness.controller.isRecovery)

        val failures = harness.controller.close()

        assertEquals(listOf("ReleaseCapture: still busy"), failures)
        assertEquals(1, harness.recoveries.pendingCount)
        assertEquals(
            listOf(
                "openWindow",
                "openDisplay:42:7",
                "present:42",
                "restoreWindow",
                "releaseDisplay:42",
                "closeWindow",
                "releaseDisplay:42",
            ),
            harness.events,
        )
        assertFalse(harness.controller.isRecovery)
        assertFalse(harness.controller.isActive)
    }

    @Test
    fun enterAfterCloseIsInvalidWithoutTouchingAnything() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        harness.controller.close()
        val eventsAfterClose = harness.events.toList()

        val result = harness.controller.enter(FullscreenMode.Exclusive(), visible = true)

        val error = assertInvalid(result)
        assertTrue(error.message.contains("closed"), error.message)
        assertEquals(eventsAfterClose, harness.events)
        assertEquals(1, harness.resolver.requests.size)
    }

    @Test
    fun exitAfterCloseIsSuccessWithoutTouchingAnything() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(
            releaseResults = listOf(released()),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)
        harness.controller.close()
        val eventsAfterClose = harness.events.toList()

        val result = harness.controller.exit()

        assertTrue(result is RequestResult.Success<*>, result.toString())
        assertEquals(eventsAfterClose, harness.events)
    }

    @Test
    fun closeIsIdempotentAndDoesNotTransferTwice() {
        val harness = ControllerHarness(resolverResults = listOf(successTarget()))
        harness.windowLease(presentResults = listOf(presented()))
        harness.displayLease(
            releaseResults = listOf(
                capturedRelease(displayFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, "capture busy")),
            ),
            readbackResults = listOf(displayCaptured()),
        )
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive(), visible = true) is RequestResult.Success<*>)

        val first = harness.controller.close()
        val eventsAfterFirst = harness.events.toList()

        assertEquals(listOf("ReleaseCapture: capture busy"), first)
        assertEquals(1, harness.recoveries.pendingCount)

        val second = harness.controller.close()

        assertEquals(emptyList(), second)
        assertEquals(eventsAfterFirst, harness.events)
        assertEquals(1, harness.recoveries.pendingCount)
    }
}

/** Wires the fakes into one controller; each test queues exactly the results it expects. */
private class ControllerHarness(
    resolverResults: List<RequestResult<AppKitExclusiveTarget>> = emptyList(),
    macOs26OrLater: Boolean = true,
    borderlessActive: Boolean = false,
) {
    val events = mutableListOf<String>()
    val clock = mutableListOf(0L)
    val recoveries = AppKitExclusiveRecoveryRegistry { clock.single() }
    val resolver = FakeTargetResolver(resolverResults)
    val windowFactory = FakeWindowLeaseFactory(events)
    val displayFactory = FakeDisplayLeaseFactory(events)
    val services = AppKitExclusiveServices(
        targets = resolver,
        windowLeases = windowFactory,
        displayLeases = displayFactory,
        recoveries = recoveries,
        isMacOs26OrLater = { macOs26OrLater },
    )
    val controller = AppKitExclusiveController(FakeWindow(), services) { borderlessActive }

    fun windowLease(
        presentResults: List<ExclusiveWindowPresentationResult> = emptyList(),
        restoreResults: List<ExclusiveWindowPresentationRestoreResult> = emptyList(),
        readbackResults: List<ExclusiveWindowPresentationReadbackResult> = emptyList(),
        closeResult: ExclusiveWindowPresentationCloseResult = terminatedClose(),
    ): FakeWindowLease {
        val lease = FakeWindowLease(events, presentResults, restoreResults, readbackResults, closeResult)
        windowFactory.queue(ExclusiveWindowPresentationOpenResult.Opened(lease))
        return lease
    }

    fun displayLease(
        displayId: Int = DISPLAY_ID,
        releaseResults: List<ExclusiveDisplayReleaseResult> = emptyList(),
        readbackResults: List<ExclusiveDisplayReadback> = emptyList(),
    ): FakeDisplayLease {
        val lease = FakeDisplayLease(displayId, events, releaseResults, readbackResults)
        displayFactory.queue(ExclusiveDisplayLeaseOpenResult.Opened(lease))
        return lease
    }

    fun chrome(
        window: FakeChromeWindow,
        isMainThread: () -> Boolean,
    ): AppKitChrome = AppKitChrome(
        native = window,
        initialTitle = "thread test",
        initialDecorations = true,
        initialResizable = true,
        initialVisible = true,
        initialFullscreen = false,
        exclusiveServices = services,
        isMainThread = isMainThread,
    )
}

private fun createWindowForThreadTest(
    harness: ControllerHarness,
    attributes: WindowAttributes,
    isMainThread: () -> Boolean,
    allocateWindow: () -> MemorySegment,
): RequestResult<AppKitWindow> {
    val pointerLocks = AppKitPointerLockManager()
    try {
        return AppKitWindow.create(
            id = WindowId(0x7777L),
            attributes = attributes,
            pointerLocks = pointerLocks,
            exclusiveServices = harness.services,
            isMainThread = isMainThread,
            allocateWindow = allocateWindow,
        )
    } finally {
        pointerLocks.close()
    }
}

private fun assertInvalid(result: RequestResult<*>): RequestError.Invalid {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Invalid, result.toString())
    return error
}

private fun assertUnsupported(result: RequestResult<Unit>): RequestError.Unsupported {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Unsupported, result.toString())
    return error
}

private fun assertPlatform(result: RequestResult<Unit>): RequestError.Platform {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Platform, result.toString())
    assertEquals(0L, error.code)
    return error
}

private const val WINDOW_ADDRESS: Long = 0x1234L
private const val SCREEN_ADDRESS: Long = 0x5000L
private const val DISPLAY_ID: Int = 42
private const val MODE_IDENTITY: Long = 7L

private fun successTarget(
    displayId: Int = DISPLAY_ID,
    modeIdentity: Long = MODE_IDENTITY,
): RequestResult<AppKitExclusiveTarget> = RequestResult.Success(AppKitExclusiveTarget(displayId, modeIdentity))

private fun presentedReadback(displayId: Int = DISPLAY_ID): ExclusiveWindowPresentationReadback =
    ExclusiveWindowPresentationReadback(
        styleMask = 0L,
        frame = CGDisplayBoundsSnapshot(x = 0.0, y = 0.0, width = 1920.0, height = 1080.0),
        displayId = displayId,
        level = 2_147_483_645L,
    )

private fun restoredReadback(): ExclusiveWindowPresentationReadback = ExclusiveWindowPresentationReadback(
    styleMask = 15L,
    frame = CGDisplayBoundsSnapshot(x = 100.0, y = 100.0, width = 800.0, height = 600.0),
    displayId = DISPLAY_ID,
    level = 0L,
)

private fun presented(): ExclusiveWindowPresentationResult.Presented =
    ExclusiveWindowPresentationResult.Presented(presentedReadback())

private fun restored(): ExclusiveWindowPresentationRestoreResult.Restored =
    ExclusiveWindowPresentationRestoreResult.Restored(restoredReadback())

private fun displayCaptured(modeIdentity: Long = MODE_IDENTITY): ExclusiveDisplayReadback =
    ExclusiveDisplayReadback(ExclusiveDisplayTerminal.Captured(modeIdentity))

private fun released(): ExclusiveDisplayReleaseResult =
    ExclusiveDisplayReleaseResult(ExclusiveDisplayTerminal.Released(null), emptyList())

private fun capturedRelease(vararg failures: ExclusiveDisplayNativeFailure): ExclusiveDisplayReleaseResult =
    ExclusiveDisplayReleaseResult(ExclusiveDisplayTerminal.Captured(MODE_IDENTITY), failures.toList())

private fun terminatedClose(
    restoration: ExclusiveWindowPresentationTerminalRestoration = ExclusiveWindowPresentationTerminalRestoration.NotRequired,
    cleanupFailures: List<ExclusiveWindowPresentationFailure> = emptyList(),
): ExclusiveWindowPresentationCloseResult.Terminated =
    ExclusiveWindowPresentationCloseResult.Terminated(restoration, cleanupFailures)

private fun windowFailure(
    operation: ExclusiveWindowPresentationOperation,
    message: String,
): ExclusiveWindowPresentationFailure = ExclusiveWindowPresentationFailure(operation, message)

private fun displayFailure(
    operation: ExclusiveDisplayNativeOperation,
    message: String,
): ExclusiveDisplayNativeFailure = ExclusiveDisplayNativeFailure(operation, message)

/**
 * kffi keeps [ExclusiveDisplayLeaseOpenResult.FailedAfterCapture]'s constructor internal so only
 * its own factory can create one, but the bytecode constructor stays public, so the deterministic
 * fake factory reaches it through reflection. kffi's own init block still validates the
 * terminal/recovery invariant on every construction, so an inconsistent fake fails loudly here.
 */
private fun failedAfterCapture(
    terminal: ExclusiveDisplayTerminal,
    cleanup: ExclusiveDisplayReleaseResult,
    recovery: ExclusiveDisplayLease?,
    failure: ExclusiveDisplayNativeFailure,
): ExclusiveDisplayLeaseOpenResult.FailedAfterCapture =
    ExclusiveDisplayLeaseOpenResult.FailedAfterCapture::class.java
        .getDeclaredConstructor(
            ExclusiveDisplayTerminal::class.java,
            ExclusiveDisplayReleaseResult::class.java,
            ExclusiveDisplayLease::class.java,
            ExclusiveDisplayNativeFailure::class.java,
        )
        .newInstance(terminal, cleanup, recovery, failure) as ExclusiveDisplayLeaseOpenResult.FailedAfterCapture

private class FakeTargetResolver(
    results: List<RequestResult<AppKitExclusiveTarget>>,
) : AppKitExclusiveTargetResolver {
    private val results = ArrayDeque(results)
    val requests = mutableListOf<Pair<Long, FullscreenMode.Exclusive>>()

    override fun resolve(
        screen: MemorySegment,
        request: FullscreenMode.Exclusive,
    ): RequestResult<AppKitExclusiveTarget> {
        requests += screen.address() to request
        return results.removeFirstOrNull() ?: error("no queued resolve result for $request")
    }
}

private class FakeWindowLeaseFactory(
    private val events: MutableList<String>,
) : AppKitWindowLeaseFactory {
    private val results = ArrayDeque<ExclusiveWindowPresentationOpenResult>()

    fun queue(result: ExclusiveWindowPresentationOpenResult) {
        results += result
    }

    override fun openWindow(window: NSWindow): ExclusiveWindowPresentationOpenResult {
        events += "openWindow"
        return results.removeFirstOrNull() ?: error("no queued openWindow result")
    }
}

private class FakeDisplayLeaseFactory(
    private val events: MutableList<String>,
) : AppKitDisplayLeaseFactory {
    private val results = ArrayDeque<ExclusiveDisplayLeaseOpenResult>()
    val requests = mutableListOf<Pair<Int, Long>>()

    fun queue(result: ExclusiveDisplayLeaseOpenResult) {
        results += result
    }

    override fun openDisplay(displayId: Int, modeIdentity: Long): ExclusiveDisplayLeaseOpenResult {
        events += "openDisplay:$displayId:$modeIdentity"
        requests += displayId to modeIdentity
        return results.removeFirstOrNull() ?: error("no queued openDisplay result for $displayId:$modeIdentity")
    }
}

/**
 * A window lease whose calls return the queued results in order and record the mutation events. An
 * attempt beyond the queued results fails the test: the exact call sequence is the behavior under
 * test, so an unexpected extra call must be loud. Readbacks are counted, not recorded, so the
 * event list stays focused on mutation ordering.
 */
private class FakeWindowLease(
    private val events: MutableList<String>,
    presentResults: List<ExclusiveWindowPresentationResult>,
    restoreResults: List<ExclusiveWindowPresentationRestoreResult>,
    readbackResults: List<ExclusiveWindowPresentationReadbackResult>,
    private val closeResult: ExclusiveWindowPresentationCloseResult,
) : ExclusiveWindowPresentationLease {
    private val presentResults = ArrayDeque(presentResults)
    private val restoreResults = ArrayDeque(restoreResults)
    private val readbackResults = ArrayDeque(readbackResults)

    var presentCount: Int = 0
        private set

    var restoreCount: Int = 0
        private set

    var readbackCount: Int = 0
        private set

    var closeCount: Int = 0
        private set

    override fun present(displayId: Int): ExclusiveWindowPresentationResult {
        presentCount++
        events += "present:$displayId"
        return presentResults.removeFirstOrNull() ?: error("no queued present result for display $displayId")
    }

    override fun readback(): ExclusiveWindowPresentationReadbackResult {
        readbackCount++
        return readbackResults.removeFirstOrNull() ?: error("no queued window readback result")
    }

    override fun restore(): ExclusiveWindowPresentationRestoreResult {
        restoreCount++
        events += "restoreWindow"
        return restoreResults.removeFirstOrNull() ?: error("no queued restore result")
    }

    override val lastRestoreResult: ExclusiveWindowPresentationRestoreResult?
        get() = null

    override val lastCloseResult: ExclusiveWindowPresentationCloseResult.Terminated?
        get() = null

    override fun close(): ExclusiveWindowPresentationCloseResult {
        closeCount++
        events += "closeWindow"
        return closeResult
    }
}

private class FakeDisplayLease(
    override val displayId: Int,
    private val events: MutableList<String>,
    releaseResults: List<ExclusiveDisplayReleaseResult>,
    readbackResults: List<ExclusiveDisplayReadback>,
) : ExclusiveDisplayLease {
    private val releaseResults = ArrayDeque(releaseResults)
    private val readbackResults = ArrayDeque(readbackResults)

    var releaseCount: Int = 0
        private set

    var readbackCount: Int = 0
        private set

    override fun readback(): ExclusiveDisplayReadback {
        readbackCount++
        return readbackResults.removeFirstOrNull() ?: error("no queued display readback result for display $displayId")
    }

    override fun release(): ExclusiveDisplayReleaseResult {
        releaseCount++
        events += "releaseDisplay:$displayId"
        return releaseResults.removeFirstOrNull() ?: error("no queued release result for display $displayId")
    }
}

/** A pointer-free window whose only native answer is the screen address the resolver receives. */
private class FakeWindow : NSWindow(MemorySegment.ofAddress(WINDOW_ADDRESS)) {
    override fun screen(): MemorySegment = MemorySegment.ofAddress(SCREEN_ADDRESS)
}

/** A pointer-free chrome window that records every native entry point used by these tests. */
private class FakeChromeWindow : NSWindow(MemorySegment.ofAddress(WINDOW_ADDRESS)) {
    val calls = mutableListOf<String>()

    override fun isVisible(): Boolean {
        calls += "visible"
        return true
    }

    override fun screen(): MemorySegment {
        calls += "screen"
        return MemorySegment.ofAddress(SCREEN_ADDRESS)
    }

    override fun toggleFullScreen(sender: MemorySegment) {
        calls += "toggle"
    }
}
