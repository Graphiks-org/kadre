@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalBounds
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceRequirements
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowStyleMask

class AppKitChromeCorrectnessTest {
    @Test
    fun standardCreationOnWrongThreadIsInvalidBeforeAllocation() {
        val harness = ChromeHarness()
        val pointerLocks = AppKitPointerLockManager()
        var allocations = 0
        try {
            val result = AppKitWindow.create(
                id = WindowId(0x7777L),
                attributes = WindowAttributes(),
                pointerLocks = pointerLocks,
                exclusiveServices = harness.services,
                isMainThread = { false },
                allocateWindow = {
                    allocations++
                    MemorySegment.NULL
                },
            )

            assertInvalid(result)
            assertEquals(0, allocations)
        } finally {
            pointerLocks.close()
        }
    }

    @Test
    fun creationWithLayerBackedFalseIsUnsupportedBeforeAllocation() {
        val harness = ChromeHarness()
        val pointerLocks = AppKitPointerLockManager()
        var allocations = 0
        try {
            val result = AppKitWindow.create(
                id = WindowId(0x7777L),
                attributes = WindowAttributes(
                    surfaceRequirements = SurfaceRequirements(layerBacked = false),
                ),
                pointerLocks = pointerLocks,
                exclusiveServices = harness.services,
                isMainThread = { true },
                allocateWindow = {
                    allocations++
                    // A NULL segment keeps this fake bounded: no real NSWindow is ever allocated.
                    // Messaging a NULL receiver is a no-op in Objective-C, so creation reaches the
                    // init call and reports its result without performing any native window work.
                    MemorySegment.NULL
                },
            )

            assertEquals(
                0,
                allocations,
                "layerBacked=false must be refused before allocation; result=$result",
            )
            assertTrue(result is RequestResult.Failure, result.toString())
            assertTrue(result.error is RequestError.Unsupported, result.toString())
        } finally {
            pointerLocks.close()
        }
    }

    @Test
    fun creationWithLayerBackedFalseOnWrongThreadIsInvalidBeforeAllocation() {
        val harness = ChromeHarness()
        val pointerLocks = AppKitPointerLockManager()
        var allocations = 0
        try {
            val result = AppKitWindow.create(
                id = WindowId(0x7777L),
                attributes = WindowAttributes(
                    surfaceRequirements = SurfaceRequirements(layerBacked = false),
                ),
                pointerLocks = pointerLocks,
                exclusiveServices = harness.services,
                isMainThread = { false },
                allocateWindow = {
                    allocations++
                    // Same bounded NULL-segment fake as the main-thread test: the
                    // wrong-thread refusal must win before any allocation is attempted.
                    MemorySegment.NULL
                },
            )

            assertInvalid(result)
            assertEquals(0, allocations)
        } finally {
            pointerLocks.close()
        }
    }

    @Test
    fun creationWithNonEmptyAppIdIsUnsupportedBeforeAllocation() {
        val harness = ChromeHarness()
        val pointerLocks = AppKitPointerLockManager()
        var allocations = 0
        try {
            val result = AppKitWindow.create(
                id = WindowId(0x7777L),
                attributes = WindowAttributes(appId = "org.graphiks.kadre.unsupported"),
                pointerLocks = pointerLocks,
                exclusiveServices = harness.services,
                isMainThread = { true },
                allocateWindow = {
                    allocations++
                    // Bounded NULL-segment fake: the appId refusal must win before any
                    // allocation is attempted, so this lambda is never reached.
                    MemorySegment.NULL
                },
            )

            assertEquals(
                0,
                allocations,
                "a non-empty appId must be refused before allocation; result=$result",
            )
            assertTrue(result is RequestResult.Failure, result.toString())
            assertTrue(result.error is RequestError.Unsupported, result.toString())
            assertEquals(APP_ID_UNSUPPORTED, result.error.message)
        } finally {
            pointerLocks.close()
        }
    }

    @Test
    fun nonEmptyAppIdFailsAppKitCreationValidation() {
        val error = validateCreationAttributes(
            WindowAttributes(appId = "org.graphiks.kadre.unsupported"),
        )
        assertTrue(error is RequestError.Unsupported, "expected Unsupported, got $error")
        assertEquals(APP_ID_UNSUPPORTED, error.message)
    }

    @Test
    fun emptyAppIdPassesAppKitCreationValidation() {
        assertNull(validateCreationAttributes(WindowAttributes()))
        assertNull(validateCreationAttributes(WindowAttributes(appId = "")))
        // activateOnShow stays honoured by AppKit and is not part of the appId gate.
        assertNull(
            validateCreationAttributes(WindowAttributes(activateOnShow = false)),
        )
    }

    @Test
    fun chromeRequestFunctionsOnWrongThreadAreInvalidBeforeNativeWork() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { false })

        val results = listOf(
            chrome.setPosition(LogicalPosition(10.0, 20.0)),
            chrome.setMinSize(LogicalSize(100.0, 100.0)),
            chrome.setMaxSize(LogicalSize(500.0, 500.0)),
        )

        assertTrue(results.all { it is RequestResult.Failure && it.error is RequestError.Invalid }, results.toString())
        assertEquals(emptyList(), window.calls)
    }

    @Test
    fun chromePropertySettersOnWrongThreadThrowBeforeNativeWork() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { false })

        val outcomes = listOf(
            runCatching { chrome.title = "off-thread" },
            runCatching { chrome.visible = false },
            runCatching { chrome.resizable = false },
            runCatching { chrome.decorations = false },
            runCatching { chrome.level = WindowLevel.ALWAYS_ON_TOP },
        )

        assertTrue(outcomes.all { it.exceptionOrNull() is IllegalStateException }, outcomes.toString())
        assertEquals(emptyList(), window.calls)
    }

    @Test
    fun chromeGettersOnWrongThreadThrowBeforeNativeWork() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { false })

        val outcomes = listOf(
            runCatching { chrome.title },
            runCatching { chrome.visible },
            runCatching { chrome.resizable },
            runCatching { chrome.decorations },
            runCatching { chrome.level },
        )

        assertTrue(outcomes.all { it.exceptionOrNull() is IllegalStateException }, outcomes.toString())
        assertEquals(emptyList(), window.calls)
    }

    @Test
    fun closedChromePreservesLastStateAndNoOpsBeforeThreadChecks() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { false })
        chrome.markClosed()

        val getterOutcomes = listOf(
            runCatching { chrome.title },
            runCatching { chrome.visible },
            runCatching { chrome.resizable },
            runCatching { chrome.decorations },
            runCatching { chrome.level },
        )
        assertTrue(getterOutcomes.all { it.isSuccess }, getterOutcomes.toString())

        val setterOutcomes = listOf(
            runCatching { chrome.title = "closed" },
            runCatching { chrome.visible = false },
            runCatching { chrome.resizable = false },
            runCatching { chrome.decorations = false },
            runCatching { chrome.level = WindowLevel.ALWAYS_ON_TOP },
        )
        assertTrue(setterOutcomes.all { it.isSuccess }, setterOutcomes.toString())

        val results = listOf(
            chrome.setPosition(LogicalPosition(10.0, 20.0)),
            chrome.setMinSize(LogicalSize(100.0, 100.0)),
            chrome.setMaxSize(LogicalSize(500.0, 500.0)),
            chrome.setFullscreen(FullscreenMode.Borderless),
        )
        assertTrue(
            results.all {
                it is RequestResult.Failure && it.error is RequestError.Invalid &&
                    it.error.message == "the window is closed"
            },
            results.toString(),
        )
        assertEquals(emptyList(), window.calls)
        assertEquals("initial", chrome.title)
        assertTrue(chrome.visible)
        assertTrue(chrome.resizable)
        assertTrue(chrome.decorations)
        assertEquals(WindowLevel.NORMAL, chrome.level)
    }

    @Test
    fun titleUsesTheSegmentOverloadAndKeepsDeduplication() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { true })

        chrome.title = "updated"
        chrome.title = "updated"

        assertEquals(0, window.stringTitleCalls)
        assertEquals(1, window.segmentTitleCalls)
        assertEquals("updated", chrome.title)
    }

    @Test
    fun titleHelperClosesItsConfinedArena() {
        val window = RecordingWindow()
        var capturedArena: Arena? = null

        window.setTitleConfined("arena title") { arena, value ->
            capturedArena = arena
            assertEquals("arena title", value)
            MemorySegment.ofAddress(0x9876L)
        }

        val arena = requireNotNull(capturedArena)
        assertFalse(arena.scope().isAlive())
        assertEquals(0, window.stringTitleCalls)
        assertEquals(1, window.segmentTitleCalls)
    }

    @Test
    fun aMidFlightMaskChangeDoesNotCauseAnExtraToggle() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { true })
        assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))
        assertSuccess(chrome.setFullscreen(null))
        window.mask = NSWindowStyleMask(NSWindowStyleMask.NSWindowStyleMaskFullScreen.rawValue)

        chrome.observeFullscreen(reportedFullscreen = true)
        assertSuccess(chrome.setFullscreen(null))

        assertEquals(2, window.toggleCount)
    }

    @Test
    fun aContradictoryRequestIsDeferredThenReconciledOnce() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { true })
        assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))
        assertSuccess(chrome.setFullscreen(null))
        assertEquals(1, window.toggleCount)

        window.mask = NSWindowStyleMask(NSWindowStyleMask.NSWindowStyleMaskFullScreen.rawValue)
        chrome.observeFullscreen(reportedFullscreen = true)

        assertEquals(2, window.toggleCount)
        assertSuccess(chrome.setFullscreen(null))
        assertEquals(2, window.toggleCount)
    }

    @Test
    fun deferredStyleWaitsForTheSingleFlightToSettle() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { true })
        assertSuccess(chrome.setFullscreen(FullscreenMode.Borderless))
        assertSuccess(chrome.setFullscreen(null))

        chrome.decorations = false
        assertEquals(0, window.styleMaskWriteCount)
        window.mask = NSWindowStyleMask(NSWindowStyleMask.NSWindowStyleMaskFullScreen.rawValue)
        chrome.observeFullscreen(reportedFullscreen = true)
        assertEquals(0, window.styleMaskWriteCount)
        assertEquals(2, window.toggleCount)

        window.mask = NSWindowStyleMask(NSWindowStyleMask.NSWindowStyleMaskBorderless.rawValue)
        chrome.observeFullscreen(reportedFullscreen = false)

        assertEquals(1, window.styleMaskWriteCount)
        assertEquals(2, window.toggleCount)
    }

    @Test
    fun showingAWindowActivatesItByDefault() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(window, isMainThread = { true })
        chrome.visible = false
        window.calls.clear()

        chrome.visible = true

        assertEquals(listOf("makeKeyAndOrderFront", "orderFrontRegardless"), window.calls)
    }

    @Test
    fun showingAWindowCanSkipActivation() {
        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(
            window,
            isMainThread = { true },
            initialActivateOnShow = false,
        )
        chrome.visible = false
        window.calls.clear()

        chrome.visible = true

        assertEquals(listOf("orderFrontRegardless"), window.calls)
    }

    @Test
    fun secondMonitorBoundsDriveSetPosition() {
        // Second monitor fixture (H = 1080): raw AppKit frame origin (1920, 300), size 1440x900
        // at scale 2, so its logical bounds start at (1920, 1080 - 300 - 900) = (1920, -120)
        // with the exact logical size 1440x900. The debug target sits 24/32 points inside.
        val secondMonitorBounds = LogicalBounds(
            origin = LogicalPosition(1920.0, -120.0),
            size = LogicalSize(1440.0, 900.0),
        )
        val target = LogicalPosition(
            secondMonitorBounds.origin.x + 24.0,
            secondMonitorBounds.origin.y + 32.0,
        )
        assertTrue(
            target.x >= secondMonitorBounds.origin.x &&
                target.x < secondMonitorBounds.origin.x + secondMonitorBounds.size.width &&
                target.y >= secondMonitorBounds.origin.y &&
                target.y < secondMonitorBounds.origin.y + secondMonitorBounds.size.height,
            "target $target must sit inside the second monitor bounds",
        )

        val window = RecordingWindow()
        val chrome = ChromeHarness().chrome(
            window,
            isMainThread = { true },
            mainDisplayHeight = { MAIN_HEIGHT },
        )

        val result = chrome.setPosition(target)

        assertSuccess(result)
        // Hand-computed expected AppKit point: top-left y = 1080 - (-88) = 1168.
        assertEquals(listOf(1944.0 to 1168.0), window.frameTopLeftPoints)
        // Independent raw-frame round-trip: a 200-point-high window lands with raw frame origin
        // y = 1168 - 200 = 968, and the inverse reads the target back: 1080 - 968 - 200 = -88.
        val simulatedRawFrameOriginY = 1168.0 - WINDOW_HEIGHT
        assertEquals(
            target,
            appKitFrameOriginToLogicalTopLeft(1944.0, simulatedRawFrameOriginY, WINDOW_HEIGHT, MAIN_HEIGHT),
        )
    }
}

private class ChromeHarness {
    val services = AppKitExclusiveServices(
        targets = AppKitExclusiveTargetResolver { _, _ -> error("unused resolver") },
        windowLeases = AppKitWindowLeaseFactory { error("unused window lease") },
        displayLeases = AppKitDisplayLeaseFactory { _, _ -> error("unused display lease") },
        recoveries = AppKitExclusiveRecoveryRegistry { 0L },
        isMacOs26OrLater = { true },
    )

    fun chrome(
        window: NSWindow,
        isMainThread: () -> Boolean,
        initialActivateOnShow: Boolean = true,
        mainDisplayHeight: () -> Double = { MAIN_HEIGHT },
    ): AppKitChrome = AppKitChrome(
        native = window,
        initialTitle = "initial",
        initialDecorations = true,
        initialResizable = true,
        initialVisible = true,
        initialFullscreen = false,
        initialActivateOnShow = initialActivateOnShow,
        exclusiveServices = services,
        isMainThread = isMainThread,
        mainDisplayHeight = mainDisplayHeight,
    )
}

private class RecordingWindow : NSWindow(MemorySegment.ofAddress(0x1234L)) {
    val calls = mutableListOf<String>()
    var mask = NSWindowStyleMask(
        NSWindowStyleMask.NSWindowStyleMaskTitled.rawValue or
            NSWindowStyleMask.NSWindowStyleMaskResizable.rawValue,
    )
    private var collection = NSWindowCollectionBehavior(0L)
    private var visible = true
    private var windowLevel = 0L
    var stringTitleCalls = 0
    var segmentTitleCalls = 0
    val frameTopLeftPoints = mutableListOf<Pair<Double, Double>>()

    val toggleCount: Int get() = calls.count { it == "toggle" }
    val styleMaskWriteCount: Int get() = calls.count { it == "setStyleMask" }

    override fun isVisible(): Boolean {
        calls += "isVisible"
        return visible
    }

    override fun setTitle(value: String) {
        stringTitleCalls++
        calls += "setTitleString"
    }

    override fun setTitle(value: MemorySegment) {
        segmentTitleCalls++
        calls += "setTitleSegment"
    }

    override fun makeKeyAndOrderFront(sender: MemorySegment) {
        calls += "makeKeyAndOrderFront"
        visible = true
    }

    override fun orderFrontRegardless() {
        calls += "orderFrontRegardless"
        visible = true
    }

    override fun orderOut(sender: MemorySegment) {
        calls += "orderOut"
        visible = false
    }

    override fun styleMask(): NSWindowStyleMask {
        calls += "styleMask"
        return mask
    }

    override fun setStyleMask(value: NSWindowStyleMask) {
        calls += "setStyleMask"
        mask = value
    }

    override fun collectionBehavior(): NSWindowCollectionBehavior {
        calls += "collectionBehavior"
        return collection
    }

    override fun setCollectionBehavior(value: NSWindowCollectionBehavior) {
        calls += "setCollectionBehavior"
        collection = value
    }

    override fun level(): Long {
        calls += "level"
        return windowLevel
    }

    override fun setLevel(value: Long) {
        calls += "setLevel"
        windowLevel = value
    }

    override fun setFrameTopLeftPoint(point: NSPoint) {
        calls += "setFrameTopLeftPoint"
        frameTopLeftPoints += point.x to point.y
    }

    override fun setContentMinSize(value: NSSize) {
        calls += "setContentMinSize"
    }

    override fun setContentMaxSize(value: NSSize) {
        calls += "setContentMaxSize"
    }

    override fun toggleFullScreen(sender: MemorySegment) {
        calls += "toggle"
    }
}

private fun assertInvalid(result: RequestResult<*>) {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Invalid, result.toString())
}

private fun assertSuccess(result: RequestResult<*>) {
    assertTrue(result is RequestResult.Success<*>, result.toString())
}

private const val MAIN_HEIGHT = 1080.0
private const val WINDOW_HEIGHT = 200.0
