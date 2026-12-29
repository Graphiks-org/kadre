@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventCreate
import org.graphiks.kffi.objc.CGEventGetLocationTyped
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGWarpMouseCursorPosition
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSCursor
import org.graphiks.kffi.objc.NSData
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSCursorFrameResizeDirections
import org.graphiks.kffi.objc.NSCursorFrameResizePosition
import org.graphiks.kffi.objc.NSImage
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSScreen
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.isEqualToData

/** Exercises cursor behavior on AppKit's process main thread, outside the Gradle test worker. */
fun main() {
    val log = CursorScenarioLog()
    val application = CursorApplication(log)
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(application)
    } catch (error: Throwable) {
        log.verify("cursor scenario does not throw", false, error.toString())
        error.printStackTrace()
    } finally {
        loop.close()
    }

    val closed = application.window?.cursor?.setIcon(CursorIcon.DEFAULT)
    log.verify(
        "a closed window refuses cursor requests",
        closed is RequestResult.Failure && closed.error is RequestError.Invalid,
        closed.toString(),
    )
    application.restoreCursor()
    application.close()
    log.finish()
}

private class CursorScenarioLog {
    private var failures = 0

    fun verify(label: String, ok: Boolean, detail: String = "") {
        if (!ok) failures++
        val status = if (ok) "PASS" else "FAIL"
        val suffix = if (detail.isEmpty()) "" else "  [$detail]"
        println("$status  $label$suffix")
    }

    fun finish(): Nothing {
        println(if (failures == 0) "RESULT ok" else "RESULT fail ($failures assertion(s))")
        System.out.flush()
        exitProcess(if (failures == 0) 0 else 1)
    }
}

private enum class CursorPhase {
    MAPPING,
    APPLY_ICON,
    READ_ICON,
    HIDE,
    READ_HIDDEN,
    CHANGE_HIDDEN_ICON,
    READ_CHANGED_HIDDEN,
    SHOW,
    READ_SHOWN,
    APPLY_DIAGONAL_NWSE,
    READ_DIAGONAL_NWSE,
    APPLY_DIAGONAL_NESW,
    READ_DIAGONAL_NESW,
    DONE,
}

private const val CURSOR_READ_TIMEOUT_NANOS = 5_000_000_000L
private const val CURSOR_SCENARIO_TIMEOUT_NANOS = 20_000_000_000L
private const val CURSOR_STABILITY_NANOS = 250_000_000L

private data class CursorProbe(
    val current: MemorySegment,
    val matches: Boolean,
    val detail: String,
    val keepInside: Boolean = false,
)

private class CursorApplication(
    private val log: CursorScenarioLog,
) : Application {
    var window: Window? = null
        private set

    private var nativeWindow: NSWindow? = null
    private var targets: CursorScenarioTargets? = null
    private var phase = CursorPhase.MAPPING
    private var phaseFrames = 0
    private var phaseDeadline = 0L
    private val scenarioDeadline = System.nanoTime() + CURSOR_SCENARIO_TIMEOUT_NANOS
    private val expectedInvisibleCursor = AppKitNativeInvisibleCursor()
    private var hiddenChangeStableSince = 0L
    private var focusGeneration = 0L
    private var measurementFocusGeneration: Long? = null
    private var preparedFocusGeneration: Long? = null
    private var originalPosition: CGPoint? = null
    private var originalCursor: MemorySegment? = null
    private var hiddenCursor: MemorySegment? = null
    private var diagonalRequestSucceeded = false

    override fun onStart(host: ApplicationHost) {
        phaseDeadline = minOf(System.nanoTime() + CURSOR_READ_TIMEOUT_NANOS, scenarioDeadline)
        host.controlFlow = ControlFlow.Poll
        originalPosition = currentCursorPosition()
        originalCursor = NSCursor.currentCursor()
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre cursor scenario",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
            ),
        )
        window = result.getOrNull()
        log.verify("cursor window creation succeeds", window != null, result.toString())
        val cursor = window?.cursor
        log.verify("the window exposes cursor control", cursor != null)
        if (cursor == null) {
            phase = CursorPhase.DONE
            host.exit()
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (event is WindowEvent.Focused) focusGeneration++
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == CursorPhase.DONE) return
        phaseFrames++
        when (phase) {
            CursorPhase.MAPPING -> advanceMapping(host)
            CursorPhase.APPLY_ICON -> {
                if (phaseFrames < 2) return
                if (!prepareForRequest(host)) return
                val result = window?.cursor?.setIcon(CursorIcon.CROSSHAIR)
                log.verify("the crosshair request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_ICON)
            }

            CursorPhase.READ_ICON -> {
                val result = pollCursor(
                    host,
                    "AppKit applies the requested icon",
                    { matchingCursorProbe(NSCursor.crosshairCursor()) },
                ) ?: return
                if (!result.matches) return
                advance(CursorPhase.HIDE)
            }

            CursorPhase.HIDE -> {
                if (!prepareForRequest(host)) return
                val result = window?.cursor?.setVisible(false)
                log.verify("the hide request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_HIDDEN)
            }

            CursorPhase.READ_HIDDEN -> {
                val result = pollCursor(
                    host,
                    "hiding replaces the visible icon",
                    {
                        val hidden = NSCursor.currentCursor()
                        val expected = expectedInvisibleCursor.pointer()
                        val sameAppearance = sameCursorAppearance(NSCursor(hidden), NSCursor(expected))
                        val hit = cursorHitWindowNumber()
                        val windowNumber = nativeWindow?.windowNumber()
                        CursorProbe(
                            current = hidden,
                            matches = sameAppearance && hit != 0L && hit == windowNumber,
                            detail = "current=${hidden.address()} expectedInvisible=${expected.address()} " +
                                "sameAppearance=$sameAppearance hit=$hit window=$windowNumber",
                        )
                    },
                ) ?: return
                if (!result.matches) return
                hiddenCursor = result.current
                advance(CursorPhase.CHANGE_HIDDEN_ICON)
            }

            CursorPhase.CHANGE_HIDDEN_ICON -> {
                if (!prepareForRequest(host)) return
                val changed = window?.cursor?.setIcon(CursorIcon.POINTER)
                log.verify(
                    "an icon change while hidden succeeds",
                    changed is RequestResult.Success,
                    changed.toString(),
                )
                pumpCursor()
                advance(CursorPhase.READ_CHANGED_HIDDEN)
            }

            CursorPhase.READ_CHANGED_HIDDEN -> {
                val before = hiddenCursor
                val result = pollCursor(
                    host,
                    "hiding survives an icon change",
                    {
                        val stillHidden = NSCursor.currentCursor()
                        val expected = expectedInvisibleCursor.pointer()
                        val sameAppearance = sameCursorAppearance(NSCursor(stillHidden), NSCursor(expected))
                        val hit = cursorHitWindowNumber()
                        val windowNumber = nativeWindow?.windowNumber()
                        val sameAsBefore = before != null && stillHidden.address() == before.address()
                        val overWindow = hit != 0L && hit == windowNumber
                        val basicMatches = sameAppearance && sameAsBefore && overWindow
                        val now = System.nanoTime()
                        if (!basicMatches) {
                            hiddenChangeStableSince = 0L
                        } else if (hiddenChangeStableSince == 0L) {
                            hiddenChangeStableSince = now
                        }
                        val stableFor = if (hiddenChangeStableSince == 0L) {
                            0L
                        } else {
                            now - hiddenChangeStableSince
                        }
                        CursorProbe(
                            current = stillHidden,
                            matches = basicMatches && stableFor >= CURSOR_STABILITY_NANOS,
                            detail = "before=${before?.address()} after=${stillHidden.address()} " +
                                "sameAppearance=$sameAppearance hit=$hit window=$windowNumber " +
                                "stableForMs=${stableFor / 1_000_000L}",
                            keepInside = basicMatches,
                        )
                    },
                ) ?: return
                if (!result.matches) return
                advance(CursorPhase.SHOW)
            }

            CursorPhase.SHOW -> {
                if (!prepareForRequest(host)) return
                val result = window?.cursor?.setVisible(true)
                log.verify("the show request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_SHOWN)
            }

            CursorPhase.READ_SHOWN -> {
                val result = pollCursor(
                    host,
                    "showing restores the requested icon",
                    { matchingCursorProbe(NSCursor.pointingHandCursor()) },
                ) ?: return
                if (!result.matches) return
                val unsupported = window?.cursor?.setIcon(CursorIcon.WAIT)
                log.verify(
                    "an unavailable icon reports Unsupported",
                    unsupported is RequestResult.Failure && unsupported.error is RequestError.Unsupported,
                    unsupported.toString(),
                )
                val position = window?.cursor?.setPosition(PhysicalPosition(10, 10))
                log.verify(
                    "cursor positioning remains explicitly Unsupported",
                    position is RequestResult.Failure && position.error is RequestError.Unsupported,
                    position.toString(),
                )
                advance(CursorPhase.APPLY_DIAGONAL_NWSE)
            }

            CursorPhase.APPLY_DIAGONAL_NWSE -> {
                if (!prepareForRequest(host)) return
                if (!appKitIsMacOs15OrLater()) {
                    val nwse = window?.cursor?.setIcon(CursorIcon.RESIZE_DIAGONAL_NWSE)
                    val nesw = window?.cursor?.setIcon(CursorIcon.RESIZE_DIAGONAL_NESW)
                    log.verify(
                        "diagonal resize icons are refused before macOS 15",
                        nwse is RequestResult.Failure && nwse.error is RequestError.Unsupported &&
                            nesw is RequestResult.Failure && nesw.error is RequestError.Unsupported,
                        "nwse=$nwse nesw=$nesw",
                    )
                    finishScenario(host)
                    return
                }
                applyDiagonalIcon(
                    CursorIcon.RESIZE_DIAGONAL_NWSE,
                    "NWSE",
                    CursorPhase.READ_DIAGONAL_NWSE,
                )
            }

            CursorPhase.READ_DIAGONAL_NWSE -> {
                if (diagonalRequestSucceeded) {
                    val result = pollCursor(
                        host,
                        "AppKit applies the NWSE diagonal resize icon",
                        {
                            probeDiagonalIcon(
                                NSCursorFrameResizePosition.NSCursorFrameResizePositionTopLeft,
                            )
                        },
                    ) ?: return
                    if (!result.matches) return
                }
                advance(CursorPhase.APPLY_DIAGONAL_NESW)
            }

            CursorPhase.APPLY_DIAGONAL_NESW -> {
                if (!prepareForRequest(host)) return
                applyDiagonalIcon(
                    CursorIcon.RESIZE_DIAGONAL_NESW,
                    "NESW",
                    CursorPhase.READ_DIAGONAL_NESW,
                )
            }

            CursorPhase.READ_DIAGONAL_NESW -> {
                if (diagonalRequestSucceeded) {
                    val result = pollCursor(
                        host,
                        "AppKit applies the NESW diagonal resize icon",
                        {
                            probeDiagonalIcon(
                                NSCursorFrameResizePosition.NSCursorFrameResizePositionTopRight,
                            )
                        },
                    ) ?: return
                    if (!result.matches) return
                }
                finishScenario(host)
            }

            CursorPhase.DONE -> Unit
        }
    }

    private fun finishScenario(host: ApplicationHost) {
        if (System.nanoTime() >= scenarioDeadline) {
            log.verify("cursor scenario completes within its deadline", false, "scenario timeout")
        }
        phase = CursorPhase.DONE
        host.exit()
    }

    private fun applyDiagonalIcon(icon: CursorIcon, label: String, next: CursorPhase) {
        val result = window?.cursor?.setIcon(icon)
        diagonalRequestSucceeded = result is RequestResult.Success
        log.verify("the $label diagonal resize request succeeds", diagonalRequestSucceeded, result.toString())
        pumpCursor()
        advance(next)
    }

    private fun probeDiagonalIcon(position: NSCursorFrameResizePosition): CursorProbe = autoreleasePool {
        val expected = NSCursor.frameResizeCursorFromPosition_inDirections(
            position,
            NSCursorFrameResizeDirections.NSCursorFrameResizeDirectionsAll,
        )
        val current = NSCursor.currentCursor()
        val matches = sameCursorAppearance(NSCursor(current), NSCursor(expected))
        CursorProbe(
            current = current,
            matches = matches,
            detail = "current=${current.address()} expected=${expected.address()} sameAppearance=$matches",
        )
    }

    private fun matchingCursorProbe(expected: MemorySegment): CursorProbe {
        val current = NSCursor.currentCursor()
        val sameAppearance = sameCursorAppearance(NSCursor(current), NSCursor(expected))
        return CursorProbe(
            current = current,
            matches = current.address() == expected.address(),
            detail = "current=${current.address()} expected=${expected.address()} " +
                "sameAppearance=$sameAppearance",
        )
    }

    private fun sameCursorAppearance(first: NSCursor, second: NSCursor): Boolean = autoreleasePool {
        val firstImage = NSImage(first.image())
        val secondImage = NSImage(second.image())
        val firstSize = firstImage.size()
        val secondSize = secondImage.size()
        val firstHotSpot = first.hotSpot()
        val secondHotSpot = second.hotSpot()
        val firstTiff = firstImage.TIFFRepresentation()
        val secondTiff = secondImage.TIFFRepresentation()
        firstSize.width == secondSize.width &&
            firstSize.height == secondSize.height &&
            firstHotSpot.x == secondHotSpot.x &&
            firstHotSpot.y == secondHotSpot.y &&
            firstTiff.address() != 0L &&
            secondTiff.address() != 0L &&
            NSData(firstTiff).isEqualToData(secondTiff)
    }

    fun close() {
        try {
            expectedInvisibleCursor.close()
        } catch (error: Throwable) {
            log.verify("cursor scenario releases its reference cursor", false, error.toString())
        }
    }

    fun restoreCursor() {
        val position = originalPosition ?: return
        originalPosition = null
        try {
            originalCursor?.let { NSCursor(it).`set`() }
            warpCursor(position)
        } catch (_: Throwable) {
            // Restoring the user's cursor is best-effort after the scenario result is fixed.
        }
    }

    private fun advanceMapping(host: ApplicationHost) {
        val native = AppKitNativeWindowLookup.onlyKadreWindow()
        if (System.nanoTime() < phaseDeadline && native != null && native.isVisible()) {
            nativeWindow = native
            frontScenarioWindow()
            targets = computeCursorTargets(native)
            pumpCursorInside()
            val hit = cursorHitWindowNumber()
            if (hit == native.windowNumber() && native.isKeyWindow()) {
                advance(CursorPhase.APPLY_ICON)
                return
            }
        }
        if (System.nanoTime() >= phaseDeadline) {
            val hit = cursorHitWindowNumber()
            log.verify(
                "the cursor window maps and hit-tests",
                false,
                "native=$native visible=${native?.isVisible()} hit=$hit " +
                    "window=${native?.windowNumber()} key=${native?.isKeyWindow()} " +
                    "main=${native?.isMainWindow()}",
            )
            phase = CursorPhase.DONE
            host.exit()
        }
    }

    /** Environment control used before a request, never to repair a measurement in progress. */
    private fun frontScenarioWindow() {
        val native = nativeWindow ?: return
        NSApplication(NSApplication.sharedApplication()).activateIgnoringOtherApps(true)
        native.makeKeyAndOrderFront(MemorySegment.NULL)
        native.orderFrontRegardless()
    }

    /** Ready requires key + hit and an unchanged focus generation across one outer pump turn. */
    private fun prepareForRequest(host: ApplicationHost): Boolean {
        val native = nativeWindow
        if (System.nanoTime() >= phaseDeadline) {
            failRequestPreparation(host, native)
            return false
        }
        val ready = native != null && native.isKeyWindow() &&
            cursorHitWindowNumber() == native.windowNumber()
        if (ready) {
            val prepared = preparedFocusGeneration
            if (prepared != null && prepared == focusGeneration) return true
            preparedFocusGeneration = focusGeneration
            return false
        }
        preparedFocusGeneration = null
        frontScenarioWindow()
        if (native != null) {
            targets = computeCursorTargets(native)
            pumpCursorInside()
        }
        if (System.nanoTime() >= phaseDeadline) failRequestPreparation(host, native)
        return false
    }

    private fun failRequestPreparation(host: ApplicationHost, native: NSWindow?) {
        val hit = cursorHitWindowNumber()
        log.verify(
            "the cursor window is ready for the next request",
            false,
            "hit=$hit window=${native?.windowNumber()} key=${native?.isKeyWindow()} " +
                "main=${native?.isMainWindow()} focusGeneration=$focusGeneration",
        )
        phase = CursorPhase.DONE
        host.exit()
    }

    private fun cursorHitWindowNumber(): Long {
        val mouse = NSEvent.mouseLocation()
        return NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(mouse, 0L)
    }

    private fun cursorTimeoutDiagnostic(): String = autoreleasePool {
        val currentPointer = NSCursor.currentCursor()
        val current = NSCursor(currentPointer)
        val matchingSystemIcons = listOf(
            "arrow" to NSCursor.arrowCursor(),
            "crosshair" to NSCursor.crosshairCursor(),
            "pointingHand" to NSCursor.pointingHandCursor(),
            "IBeam" to NSCursor.IBeamCursor(),
            "operationNotAllowed" to NSCursor.operationNotAllowedCursor(),
            "openHand" to NSCursor.openHandCursor(),
            "closedHand" to NSCursor.closedHandCursor(),
        ).mapNotNull { (name, pointer) ->
            name.takeIf { sameCursorAppearance(current, NSCursor(pointer)) }
        }
        val mouse = NSEvent.mouseLocation()
        val hit = NSWindow.windowNumberAtPoint_belowWindowWithWindowNumber(mouse, 0L)
        "diagnosticCurrent=${currentPointer.address()} matchingSystemIcons=$matchingSystemIcons " +
            "mouse=$mouse hit=$hit key=${nativeWindow?.isKeyWindow()} " +
            "main=${nativeWindow?.isMainWindow()} visible=${nativeWindow?.isVisible()} " +
            "windowNumber=${nativeWindow?.windowNumber()} position=${currentCursorPosition()} " +
            "inside=${targets?.inside} outside=${targets?.outside}"
    }

    /**
     * Cursor rects are rebuilt lazily and warp delivery is asynchronous. Probe once per application
     * turn so the outer AppKitEventPump keeps dispatching events between attempts. A non-matching
     * result means "pending"; null means a phase or the scenario-wide deadline expired and the
     * scenario is exiting. The scenario-wide deadline caps the sum of all phase budgets. A probe
     * can keep the pointer inside while it measures a continuous stability window. Any focus
     * transition during a read fails the measurement instead of being repaired by harness fronting.
     */
    private fun pollCursor(
        host: ApplicationHost,
        label: String,
        probe: () -> CursorProbe,
    ): CursorProbe? {
        val keyWindow = nativeWindow?.isKeyWindow() ?: false
        val measurementGeneration = measurementFocusGeneration
        if (measurementGeneration == null || focusGeneration != measurementGeneration || !keyWindow) {
            val diagnostic = try {
                cursorTimeoutDiagnostic()
            } catch (error: Throwable) {
                "diagnosticFailed=$error"
            }
            log.verify(
                label,
                false,
                "focus precondition lost during measurement generation=$focusGeneration " +
                    "baseline=$measurementGeneration $diagnostic",
            )
            phase = CursorPhase.DONE
            host.exit()
            return null
        }
        val result = autoreleasePool { probe() }
        val now = System.nanoTime()
        val scenarioTimedOut = now >= scenarioDeadline
        if (scenarioTimedOut || (!result.matches && now >= phaseDeadline)) {
            val diagnostic = try {
                cursorTimeoutDiagnostic()
            } catch (error: Throwable) {
                "diagnosticFailed=$error"
            }
            val scope = if (scenarioTimedOut) "scenario timeout" else "timeout"
            log.verify(label, false, "$scope ${result.detail} $diagnostic")
            phase = CursorPhase.DONE
            host.exit()
            return null
        }
        if (result.matches) {
            log.verify(label, true, result.detail)
            return result
        }
        if (result.keepInside) {
            pumpCursorInside()
        } else {
            pumpCursor()
        }
        Thread.sleep(1L)
        return result
    }

    private fun advance(next: CursorPhase) {
        phase = next
        phaseFrames = 0
        measurementFocusGeneration = when (next) {
            CursorPhase.READ_ICON,
            CursorPhase.READ_HIDDEN,
            CursorPhase.READ_CHANGED_HIDDEN,
            CursorPhase.READ_SHOWN,
            CursorPhase.READ_DIAGONAL_NWSE,
            CursorPhase.READ_DIAGONAL_NESW,
            -> focusGeneration
            else -> null
        }
        preparedFocusGeneration = null
        phaseDeadline = minOf(System.nanoTime() + CURSOR_READ_TIMEOUT_NANOS, scenarioDeadline)
    }

    private fun pumpCursor() {
        val currentTargets = targets ?: return
        warpCursor(currentTargets.outside)
        AppKitRuntime.turnRunLoop()
        pumpCursorInside()
    }

    private fun pumpCursorInside() {
        val currentTargets = targets ?: return
        warpCursor(currentTargets.inside)
        AppKitRuntime.turnRunLoop()
    }
}

private data class CursorScenarioTargets(
    val inside: CGPoint,
    val outside: CGPoint,
)

private fun computeCursorTargets(window: NSWindow): CursorScenarioTargets = autoreleasePool {
    val view = NSView(window.contentView())
    val bounds = view.bounds()
    val centerX = bounds.origin.x + bounds.size.width / 2.0
    val centerY = bounds.origin.y + bounds.size.height / 2.0
    val centerInWindow = view.convertPoint_toView(NSPoint(centerX, centerY), MemorySegment.NULL)
    val centerOnScreen = window.convertPointToScreen(centerInWindow)
    val screens = NSArray(NSScreen.screens())
    check(screens.count() > 0L) { "AppKit reported no screen" }
    val primaryFrame = NSScreen(screens.objectAtIndex(0L)).frame()
    val frame = window.frame()
    val frameCenterX = frame.origin.x + frame.size.width / 2.0
    val frameCenterY = frame.origin.y + frame.size.height / 2.0
    val right = frame.origin.x + frame.size.width + 40.0
    val left = frame.origin.x - 40.0
    val above = frame.origin.y + frame.size.height + 40.0
    val below = frame.origin.y - 40.0
    val minX = primaryFrame.origin.x
    val maxX = minX + primaryFrame.size.width
    val minY = primaryFrame.origin.y
    val maxY = minY + primaryFrame.size.height
    val outsideOnScreen = when {
        right <= maxX -> NSPoint(right, frameCenterY)
        left >= minX -> NSPoint(left, frameCenterY)
        above <= maxY -> NSPoint(frameCenterX, above)
        else -> {
            check(below >= minY) { "the cursor scenario needs screen space outside its window" }
            NSPoint(frameCenterX, below)
        }
    }

    fun toCoreGraphics(point: NSPoint): CGPoint = CGPoint(
        point.x - primaryFrame.origin.x,
        primaryFrame.origin.y + primaryFrame.size.height - point.y,
    )

    CursorScenarioTargets(
        inside = toCoreGraphics(centerOnScreen),
        outside = toCoreGraphics(outsideOnScreen),
    )
}

private fun currentCursorPosition(): CGPoint {
    val event = CGEventCreate(MemorySegment.NULL)
    check(event != MemorySegment.NULL) { "CoreGraphics could not snapshot the cursor position" }
    try {
        Arena.ofConfined().use { arena ->
            val location = CGEventGetLocationTyped(arena, event)
            return CGPoint(location.x, location.y)
        }
    } finally {
        CFRelease(event)
    }
}

private fun warpCursor(point: CGPoint) {
    val error = CGWarpMouseCursorPosition(point)
    check(error == CGError.kCGErrorSuccess) { "CGWarpMouseCursorPosition failed: $error" }
}
