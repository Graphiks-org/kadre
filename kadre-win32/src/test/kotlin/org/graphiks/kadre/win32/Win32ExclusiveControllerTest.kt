package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeLease
import org.graphiks.kffi.win32.managed.Win32DisplayModeLeaseOpenResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeOperation
import org.graphiks.kffi.win32.managed.Win32DisplayModeReadback
import org.graphiks.kffi.win32.managed.Win32DisplayModeReleaseResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue
import org.graphiks.kffi.win32.managed.Win32ExclusiveWindowPresentationLease
import org.graphiks.kffi.win32.managed.Win32PointValue
import org.graphiks.kffi.win32.managed.Win32PlacementValue
import org.graphiks.kffi.win32.managed.Win32WindowPresentationCloseResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationFailure
import org.graphiks.kffi.win32.managed.Win32WindowPresentationOpenResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationOperation
import org.graphiks.kffi.win32.managed.Win32WindowPresentationReadback
import org.graphiks.kffi.win32.managed.Win32WindowPresentationReadbackResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationRestoreResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationSnapshot
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTarget
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTerminalRestoration
import org.graphiks.kffi.win32.managed.Win32WindowRect
import org.graphiks.kffi.win32.managed.Win32WindowSnapshot

class Win32ExclusiveControllerTest {
    @Test
    fun enterComposesWindowDisplayAndPresentationInOrder() {
        val harness = ControllerHarness()

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertTrue(result is RequestResult.Success, result.toString())
        assertEquals(
            listOf("openWindow", "resolve", "openDisplay", "readDisplay", "present", "readDisplay"),
            harness.events,
        )
        assertEquals(harness.target.bounds, harness.windowLease.lastTarget?.bounds)
        assertEquals(harness.target, harness.session.activeTarget)
        assertEquals(1, harness.resolverRequests.size)
        assertTrue(harness.controller.isActive)
        assertTrue(!harness.controller.isRecovery)
    }

    @Test
    fun presentationUsesTheActiveSessionTargetInsteadOfResolvingAgain() {
        val harness = ControllerHarness()
        val suppliedBounds = Win32WindowRect(9_000, 9_000, 640, 480)
        harness.windowBoundsOverride = suppliedBounds

        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)

        assertEquals(suppliedBounds, harness.resolverRequests.single().first)
        assertEquals(harness.target.bounds, harness.windowLease.lastTarget?.bounds)
        assertEquals(1, harness.resolverRequests.size)
        assertEquals(1, harness.displayRequests.size)
    }

    @Test
    fun invisibleEntryIsInvalidBeforeAnyFactoryCall() {
        val harness = ControllerHarness()
        harness.visibleNow = false

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertInvalidResult(result)
        assertEquals(emptyList(), harness.events)
        assertEquals(emptyList(), harness.resolverRequests)
    }

    @Test
    fun borderlessEntryIsInvalidBeforeAnyFactoryCall() {
        val harness = ControllerHarness()
        harness.borderlessNow = true

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        val error = assertInvalidResult(result)
        assertTrue(error.message.contains("setFullscreen(null)"), error.message)
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun resolverFailureRollsBackTheOpenedWindowWithoutOpeningDisplay() {
        val harness = ControllerHarness()
        harness.resolveResult = RequestResult.Failure(RequestError.Invalid("bad request"))

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertInvalidResult(result)
        assertEquals(listOf("openWindow", "resolve", "restoreWindow", "closeWindow"), harness.events)
        assertEquals(emptyList(), harness.displayRequests)
        assertEquals(1, harness.windowLease.restoreCount)
        assertEquals(1, harness.windowLease.closeCount)
        assertTrue(!harness.controller.isRecovery)
    }

    @Test
    fun unavailableWindowLeaseIsUnsupportedWithoutDisplayWork() {
        val harness = ControllerHarness()
        harness.windowOpenResult = Win32WindowPresentationOpenResult.UnavailablePlatform

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertUnsupportedResult(result)
        assertEquals(listOf("openWindow"), harness.events)
        assertEquals(emptyList(), harness.displayRequests)
    }

    @Test
    fun windowOpenFailureKeepsItsNativeCode() {
        val harness = ControllerHarness()
        harness.windowOpenResult = Win32WindowPresentationOpenResult.Failed(
            windowFailure(Win32WindowPresentationOperation.Snapshot, 87, "snapshot refused"),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        val error = assertPlatformResult(result, 87L)
        assertTrue(error.message.contains("Snapshot"), error.message)
        assertEquals(listOf("openWindow"), harness.events)
    }

    @Test
    fun displayFailureBeforeApplyRollsBackWindowLease() {
        val harness = ControllerHarness()
        harness.displayOpenResult = Win32DisplayModeLeaseOpenResult.FailedBeforeApply(
            exclusiveFailure(Win32DisplayModeOperation.ProbeTargetMode, 87, "probe refused"),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(result, 87L)
        assertEquals(
            listOf("openWindow", "resolve", "openDisplay", "restoreWindow", "closeWindow"),
            harness.events,
        )
        assertTrue(!harness.controller.isRecovery)
    }

    @Test
    fun presentFailureRestoresWindowThenReleasesDisplayThenClosesWindow() {
        val harness = ControllerHarness()
        harness.windowLease.presentResult = Win32WindowPresentationResult.Failed(
            windowFailure(Win32WindowPresentationOperation.PresentStyle, 5, "present refused"),
        )

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(result, 5L)
        assertEquals(
            listOf(
                "openWindow",
                "resolve",
                "openDisplay",
                "readDisplay",
                "present",
                "restoreWindow",
                "releaseDisplay",
                "closeWindow",
            ),
            harness.events,
        )
        assertTrue(!harness.controller.isRecovery)
    }

    @Test
    fun unconfirmedDisplayReleaseRetainsWindowAndDisplayForRetry() {
        val harness = ControllerHarness()
        harness.windowLease.presentResult = Win32WindowPresentationResult.Failed(
            windowFailure(Win32WindowPresentationOperation.PresentBounds, 5, "present refused"),
        )
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val failed = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(failed, 0L)
        assertTrue(harness.controller.isRecovery)
        assertTrue(harness.session.isRecovery)
        assertEquals(0, harness.windowLease.closeCount)
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.displayFake.initial.key),
            emptyList(),
        )

        val recovered = harness.controller.exit()

        assertTrue(recovered is RequestResult.Success, recovered.toString())
        assertEquals(1, harness.windowLease.closeCount)
        assertTrue(!harness.controller.isRecovery && !harness.session.isRecovery)
    }

    @Test
    fun partialWindowRestoreStillReleasesDisplayAndRetainsWindow() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.windowLease.restoreResult = Win32WindowPresentationRestoreResult.PartiallyRestored(
            null,
            listOf(windowFailure(Win32WindowPresentationOperation.RestoreStyle, 5, "still presented")),
        )
        harness.events.clear()

        val failed = harness.controller.exit()

        assertPlatformResult(failed, 0L)
        assertEquals(listOf("restoreWindow", "releaseDisplay"), harness.events)
        assertEquals(0, harness.windowLease.closeCount)
        assertTrue(harness.controller.isRecovery)
        assertEquals(1, harness.displayFake.releaseCalls)
        harness.windowLease.restoreResult = null

        val recovered = harness.controller.exit()

        assertTrue(recovered is RequestResult.Success, recovered.toString())
        assertEquals(1, harness.windowLease.closeCount)
        assertEquals(1, harness.displayFake.releaseCalls)
        assertTrue(!harness.controller.isRecovery)
    }

    @Test
    fun exitRestoresWindowThenReleasesDisplayThenClosesWindow() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.events.clear()

        val result = harness.controller.exit()

        assertTrue(result is RequestResult.Success, result.toString())
        assertEquals(listOf("restoreWindow", "releaseDisplay", "closeWindow"), harness.events)
        assertEquals(null, harness.session.activeTarget)
        assertTrue(!harness.controller.isActive)
    }

    @Test
    fun identicalActiveRequestIsCertifiedWithoutOpeningAnotherLease() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.events.clear()
        val readbacksBefore = harness.windowLease.readbackCount

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertTrue(result is RequestResult.Success, result.toString())
        assertEquals(listOf("resolve", "readDisplay"), harness.events)
        assertEquals(readbacksBefore + 1, harness.windowLease.readbackCount)
        assertEquals(1, harness.windowLease.presentCount)
        assertEquals(1, harness.displayRequests.size)
    }

    @Test
    fun divergentActiveWindowReadbackIsPlatformWithoutBlindCleanup() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.windowLease.readbackResult = Win32WindowPresentationReadbackResult.Readback(
            presentedReadback(harness.target, harness.windowLease.initial, xOffset = 1),
        )
        harness.events.clear()

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(result, 0L)
        assertEquals(listOf("resolve", "readDisplay"), harness.events)
        assertEquals(0, harness.windowLease.restoreCount)
        assertEquals(0, harness.displayFake.releaseCalls)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun differentActiveTargetIsInvalidWithoutAnotherPresentation() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.resolveResult = RequestResult.Success(controllerTarget(key = 8L, left = 2_000))
        harness.events.clear()

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertInvalidResult(result)
        assertEquals(listOf("resolve"), harness.events)
        assertEquals(1, harness.windowLease.presentCount)
        assertEquals(1, harness.displayRequests.size)
    }

    @Test
    fun divergentActiveDisplayReadbackIsPlatformWithoutCleanup() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.displayFake.readbackTerminal = Win32DisplayModeTerminal.Unknown
        harness.events.clear()

        val result = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(result, 0L)
        assertEquals(listOf("resolve", "readDisplay"), harness.events)
        assertEquals(0, harness.windowLease.restoreCount)
        assertEquals(0, harness.displayFake.releaseCalls)
    }

    @Test
    fun entryDuringRecoveryRetriesCleanupBeforeAnyNewPresentation() {
        val harness = ControllerHarness()
        harness.windowLease.presentResult = Win32WindowPresentationResult.Failed(
            windowFailure(Win32WindowPresentationOperation.PresentStyle, 5, "present refused"),
        )
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )
        assertPlatformResult(harness.controller.enter(FullscreenMode.Exclusive()), 0L)
        harness.events.clear()

        val blocked = harness.controller.enter(FullscreenMode.Exclusive())

        assertPlatformResult(blocked, 0L)
        assertEquals(listOf("restoreWindow", "releaseDisplay"), harness.events)
        assertEquals(1, harness.windowRequests.size)
        assertEquals(1, harness.displayRequests.size)
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.displayFake.initial.key),
            emptyList(),
        )
        val nextWindow = FakeWindowLease(harness.events)
        harness.windowLease = nextWindow
        harness.windowOpenResult = Win32WindowPresentationOpenResult.Opened(nextWindow)

        val recovered = harness.controller.enter(FullscreenMode.Exclusive())

        assertTrue(recovered is RequestResult.Success, recovered.toString())
        assertEquals(2, harness.windowRequests.size)
        assertEquals(2, harness.displayRequests.size)
        assertEquals(1, nextWindow.presentCount)
        assertTrue(harness.controller.isActive)
    }

    @Test
    fun closeFromActiveClosesWindowThenReleasesDisplayAndIsIdempotent() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.events.clear()

        val first = harness.controller.close()
        val eventsAfterFirst = harness.events.toList()

        assertEquals(emptyList(), first)
        assertEquals(listOf("closeWindow", "releaseDisplay"), eventsAfterFirst)
        assertEquals(0, harness.recoveries.pendingCount)
        assertEquals(emptyList(), harness.controller.close())
        assertEquals(eventsAfterFirst, harness.events)
    }

    @Test
    fun closeTransfersUnconfirmedDisplayLeaseOnlyOnce() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val first = harness.controller.close()

        assertEquals(1, first.size)
        assertTrue(first.single().contains("Unknown"), first.single())
        assertEquals(1, harness.recoveries.pendingCount)
        assertEquals(emptyList(), harness.controller.close())
        assertEquals(1, harness.recoveries.pendingCount)
        harness.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.displayFake.initial.key),
            emptyList(),
        )

        val report = harness.recoveries.retry()

        assertEquals(0, report.pendingCount)
        assertTrue(report.failures.isEmpty())
    }

    @Test
    fun closeAggregatesTerminalWindowFailures() {
        val harness = ControllerHarness()
        assertTrue(harness.controller.enter(FullscreenMode.Exclusive()) is RequestResult.Success)
        harness.windowLease.closeResult = Win32WindowPresentationCloseResult.Terminated(
            Win32WindowPresentationTerminalRestoration.PartiallyRestored(
                null,
                listOf(windowFailure(Win32WindowPresentationOperation.VerifyRestoration, 5, "restore")),
            ),
            listOf(windowFailure(Win32WindowPresentationOperation.ReleaseOwner, 6, "owner")),
        )

        val failures = harness.controller.close()

        assertEquals(2, failures.size)
        assertTrue(failures.any { it.contains("restore") }, failures.toString())
        assertTrue(failures.any { it.contains("owner") }, failures.toString())
        assertEquals(emptyList(), harness.controller.close())
    }

    @Test
    fun closedControllerRejectsEntryAndKeepsExitAndCloseIdempotent() {
        val harness = ControllerHarness()
        assertEquals(emptyList(), harness.controller.close())
        harness.events.clear()

        assertInvalidResult(harness.controller.enter(FullscreenMode.Exclusive()))
        assertTrue(harness.controller.exit() is RequestResult.Success)
        assertEquals(emptyList(), harness.controller.close())
        assertEquals(emptyList(), harness.events)
    }

    @Test
    fun presentationBoundsUseTheSelectedModeExtent() {
        val selected = exclusiveMode(key = 8L, width = 1280, height = 720)
        val current = exclusiveMode(key = -1L, width = 1920, height = 1080)
        val sample = exclusiveSample(modes = listOf(selected), current = current)
        val target = exclusiveTarget(sample, selected)

        val result = win32ExclusivePresentationTarget(target, testWindowInitial(), visible = true)

        assertEquals(sample.bounds(), target.bounds)
        assertEquals(Win32WindowRect(sample.left, sample.top, 1280, 720), result.bounds)
    }

    @Test
    fun presentationTargetUsesResolvedBoundsAndCertifiedPopupPolicy() {
        val target = controllerTarget(left = 2_000)
        val initial = testWindowInitial().copy(
            properties = testWindowSnapshot().copy(
                extendedStyle = WS_EX_TOPMOST or WS_EX_WINDOWEDGE,
            ),
            topmost = true,
        )

        val result = win32ExclusivePresentationTarget(target, initial, visible = true)

        assertEquals(target.presentationBounds, result.bounds)
        assertTrue(result.style and WS_POPUP != 0)
        assertTrue(result.style and (WS_CAPTION or WS_THICKFRAME) == 0)
        assertTrue(result.style and TEST_WS_VISIBLE != 0)
        assertTrue(result.extendedStyle and WS_EX_WINDOWEDGE == 0)
        assertTrue(result.topmost)
        assertTrue(result.visible)
    }
}

private fun controllerTarget(
    key: Long = 7L,
    left: Int = 0,
): Win32ExclusiveTarget {
    val mode = exclusiveMode(key = key)
    val sample = exclusiveSample(left = left, modes = listOf(mode), current = mode)
    return exclusiveTarget(sample, mode)
}

private const val TEST_WS_VISIBLE: Int = 0x10000000

private fun testWindowSnapshot(): Win32WindowSnapshot = Win32WindowSnapshot(
    title = "controller",
    outer = Win32WindowRect(100, 100, 800, 600),
    clientWidth = 800,
    clientHeight = 600,
    style = WS_CAPTION or WS_THICKFRAME or TEST_WS_VISIBLE,
    extendedStyle = 0,
    dpi = 96,
    visible = true,
    minimized = false,
    maximized = false,
)

private fun testWindowInitial(): Win32WindowPresentationSnapshot {
    val properties = testWindowSnapshot()
    return Win32WindowPresentationSnapshot(
        properties = properties,
        placement = Win32PlacementValue(
            flags = 0,
            showCmd = 5,
            minPosition = Win32PointValue(0, 0),
            maxPosition = Win32PointValue(0, 0),
            normalPosition = properties.outer,
        ),
        topmost = false,
    )
}

private fun initialReadback(
    initial: Win32WindowPresentationSnapshot,
): Win32WindowPresentationReadback = Win32WindowPresentationReadback(
    properties = initial.properties,
    placement = initial.placement,
    topmost = initial.topmost,
)

private fun presentedReadback(
    target: Win32ExclusiveTarget,
    initial: Win32WindowPresentationSnapshot,
    xOffset: Int = 0,
): Win32WindowPresentationReadback {
    val presentation = win32ExclusivePresentationTarget(target, initial, visible = true)
    return Win32WindowPresentationReadback(
        properties = initial.properties.copy(
            outer = presentation.bounds.copy(x = presentation.bounds.x + xOffset),
            clientWidth = presentation.bounds.width,
            clientHeight = presentation.bounds.height,
            style = presentation.style,
            extendedStyle = presentation.extendedStyle,
            visible = presentation.visible,
        ),
        placement = initial.placement,
        topmost = presentation.topmost,
    )
}

private fun windowFailure(
    operation: Win32WindowPresentationOperation,
    code: Int = 5,
    message: String = "boom",
): Win32WindowPresentationFailure = Win32WindowPresentationFailure(operation, code, message)

private class FakeWindowLease(
    private val events: MutableList<String>,
    override val hwnd: Long = 0x1234L,
    override val initial: Win32WindowPresentationSnapshot = testWindowInitial(),
) : Win32ExclusiveWindowPresentationLease {
    var presentResult: Win32WindowPresentationResult? = null
    var readbackResult: Win32WindowPresentationReadbackResult? = null
    var restoreResult: Win32WindowPresentationRestoreResult? = null
    var closeResult: Win32WindowPresentationCloseResult? = null
    var lastTarget: Win32WindowPresentationTarget? = null
        private set
    var presentCount: Int = 0
        private set
    var readbackCount: Int = 0
        private set
    var restoreCount: Int = 0
        private set
    var closeCount: Int = 0
        private set
    private var current: Win32WindowPresentationReadback = initialReadback(initial)

    override fun present(target: Win32WindowPresentationTarget): Win32WindowPresentationResult {
        presentCount++
        lastTarget = target
        events += "present"
        val result = presentResult ?: Win32WindowPresentationResult.Presented(
            Win32WindowPresentationReadback(
                properties = initial.properties.copy(
                    outer = target.bounds,
                    clientWidth = target.bounds.width,
                    clientHeight = target.bounds.height,
                    style = target.style,
                    extendedStyle = target.extendedStyle,
                    visible = target.visible,
                ),
                placement = initial.placement,
                topmost = target.topmost,
            ),
        )
        if (result is Win32WindowPresentationResult.Presented) current = result.readback
        return result
    }

    override fun readback(): Win32WindowPresentationReadbackResult {
        readbackCount++
        return readbackResult ?: Win32WindowPresentationReadbackResult.Readback(current)
    }

    override fun restore(): Win32WindowPresentationRestoreResult {
        restoreCount++
        events += "restoreWindow"
        val result = restoreResult ?: Win32WindowPresentationRestoreResult.Restored(
            initialReadback(initial),
        )
        if (result is Win32WindowPresentationRestoreResult.Restored) current = result.readback
        return result
    }

    override fun close(): Win32WindowPresentationCloseResult {
        closeCount++
        events += "closeWindow"
        return closeResult ?: Win32WindowPresentationCloseResult.Terminated(
            Win32WindowPresentationTerminalRestoration.NotRequired,
            emptyList(),
        )
    }
}

private class RecordingDisplayLease(
    val fake: FakeExclusiveLease,
    private val events: MutableList<String>,
) : Win32DisplayModeLease {
    override val deviceName: String get() = fake.deviceName
    override val initial: Win32DisplayModeValue get() = fake.initial
    override val target: Win32DisplayModeValue get() = fake.target

    override fun readback(): Win32DisplayModeReadback {
        events += "readDisplay"
        return fake.readback()
    }

    override fun release(): Win32DisplayModeReleaseResult {
        events += "releaseDisplay"
        return fake.release()
    }
}

private class ControllerHarness {
    val events = mutableListOf<String>()
    val target = controllerTarget()
    val displayFake = FakeExclusiveLease(target)
    val displayLease = RecordingDisplayLease(displayFake, events)
    var windowLease = FakeWindowLease(events)
    var resolveResult: RequestResult<Win32ExclusiveTarget> = RequestResult.Success(target)
    var displayOpenResult: Win32DisplayModeLeaseOpenResult =
        Win32DisplayModeLeaseOpenResult.Opened(displayLease)
    var windowOpenResult: Win32WindowPresentationOpenResult =
        Win32WindowPresentationOpenResult.Opened(windowLease)
    var visibleNow: Boolean = true
    var borderlessNow: Boolean = false
    var windowBoundsOverride: Win32WindowRect? = null
    val resolverRequests = mutableListOf<Pair<Win32WindowRect?, FullscreenMode.Exclusive>>()
    val displayRequests = mutableListOf<Win32ExclusiveTarget>()
    val windowRequests = mutableListOf<Long>()
    val recoveries = Win32ExclusiveRecoveryRegistry { 0L }
    val session = Win32ExclusiveSession(
        resolver = Win32ExclusiveTargetResolver { bounds, request ->
            events += "resolve"
            resolverRequests += bounds to request
            resolveResult
        },
        leases = Win32ExclusiveLeaseFactory { requested ->
            events += "openDisplay"
            displayRequests += requested
            displayOpenResult
        },
        recoveries = recoveries,
    )
    val services = Win32ExclusiveServices(
        session = session,
        windowLeases = Win32ExclusivePresentationLeaseFactory { hwnd ->
            events += "openWindow"
            windowRequests += hwnd
            windowOpenResult
        },
    )
    val controller = Win32ExclusiveController(
        hwnd = { 0x1234L },
        services = services,
        windowBounds = { windowBoundsOverride ?: target.bounds },
        visible = { visibleNow },
        borderlessActive = { borderlessNow },
    )
}
