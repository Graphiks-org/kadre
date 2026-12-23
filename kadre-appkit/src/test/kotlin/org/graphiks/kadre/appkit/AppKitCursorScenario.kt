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
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGError
import org.graphiks.kffi.objc.CGEventCreate
import org.graphiks.kffi.objc.CGEventGetLocationTyped
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGWarpMouseCursorPosition
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSArray
import org.graphiks.kffi.objc.NSCursor
import org.graphiks.kffi.objc.NSData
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

private class CursorApplication(
    private val log: CursorScenarioLog,
) : Application {
    var window: Window? = null
        private set

    private var nativeWindow: NSWindow? = null
    private var targets: CursorScenarioTargets? = null
    private var phase = CursorPhase.MAPPING
    private var phaseFrames = 0
    private var originalPosition: CGPoint? = null
    private var originalCursor: MemorySegment? = null
    private var hiddenCursor: MemorySegment? = null
    private var diagonalRequestSucceeded = false

    override fun onStart(host: ApplicationHost) {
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

    override fun onAboutToWait(host: ApplicationHost) {
        if (phase == CursorPhase.DONE) return
        phaseFrames++
        when (phase) {
            CursorPhase.MAPPING -> advanceMapping(host)
            CursorPhase.APPLY_ICON -> {
                if (phaseFrames < 2) return
                val result = window?.cursor?.setIcon(CursorIcon.CROSSHAIR)
                log.verify("the crosshair request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_ICON)
            }

            CursorPhase.READ_ICON -> {
                if (phaseFrames < 2) return
                val current = NSCursor.currentCursor()
                val expected = NSCursor.crosshairCursor()
                log.verify(
                    "AppKit applies the requested icon",
                    current.address() == expected.address(),
                    "current=${current.address()} expected=${expected.address()}",
                )
                advance(CursorPhase.HIDE)
            }

            CursorPhase.HIDE -> {
                val result = window?.cursor?.setVisible(false)
                log.verify("the hide request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_HIDDEN)
            }

            CursorPhase.READ_HIDDEN -> {
                if (phaseFrames < 2) return
                val hidden = NSCursor.currentCursor()
                hiddenCursor = hidden
                val visibleIcon = NSCursor.crosshairCursor()
                log.verify(
                    "hiding replaces the visible icon",
                    hidden.address() != visibleIcon.address() && hidden.address() != 0L,
                    "current=${hidden.address()} visible=${visibleIcon.address()}",
                )
                advance(CursorPhase.CHANGE_HIDDEN_ICON)
            }

            CursorPhase.CHANGE_HIDDEN_ICON -> {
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
                if (phaseFrames < 2) return
                val before = hiddenCursor
                val stillHidden = NSCursor.currentCursor()
                log.verify(
                    "hiding survives an icon change",
                    before != null && stillHidden.address() == before.address(),
                    "before=${before?.address()} after=${stillHidden.address()}",
                )
                advance(CursorPhase.SHOW)
            }

            CursorPhase.SHOW -> {
                val result = window?.cursor?.setVisible(true)
                log.verify("the show request succeeds", result is RequestResult.Success, result.toString())
                pumpCursor()
                advance(CursorPhase.READ_SHOWN)
            }

            CursorPhase.READ_SHOWN -> {
                if (phaseFrames < 2) return
                val current = NSCursor.currentCursor()
                val expected = NSCursor.pointingHandCursor()
                log.verify(
                    "showing restores the requested icon",
                    current.address() == expected.address(),
                    "current=${current.address()} expected=${expected.address()}",
                )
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
                if (!appKitIsMacOs15OrLater()) {
                    val nwse = window?.cursor?.setIcon(CursorIcon.RESIZE_DIAGONAL_NWSE)
                    val nesw = window?.cursor?.setIcon(CursorIcon.RESIZE_DIAGONAL_NESW)
                    log.verify(
                        "diagonal resize icons are refused before macOS 15",
                        nwse is RequestResult.Failure && nwse.error is RequestError.Unsupported &&
                            nesw is RequestResult.Failure && nesw.error is RequestError.Unsupported,
                        "nwse=$nwse nesw=$nesw",
                    )
                    phase = CursorPhase.DONE
                    host.exit()
                    return
                }
                applyDiagonalIcon(
                    CursorIcon.RESIZE_DIAGONAL_NWSE,
                    "NWSE",
                    CursorPhase.READ_DIAGONAL_NWSE,
                )
            }

            CursorPhase.READ_DIAGONAL_NWSE -> {
                if (phaseFrames < 2) return
                if (diagonalRequestSucceeded) {
                    readDiagonalIcon(
                        NSCursorFrameResizePosition.NSCursorFrameResizePositionTopLeft,
                        "NWSE",
                    )
                }
                advance(CursorPhase.APPLY_DIAGONAL_NESW)
            }

            CursorPhase.APPLY_DIAGONAL_NESW -> {
                applyDiagonalIcon(
                    CursorIcon.RESIZE_DIAGONAL_NESW,
                    "NESW",
                    CursorPhase.READ_DIAGONAL_NESW,
                )
            }

            CursorPhase.READ_DIAGONAL_NESW -> {
                if (phaseFrames < 2) return
                if (diagonalRequestSucceeded) {
                    readDiagonalIcon(
                        NSCursorFrameResizePosition.NSCursorFrameResizePositionTopRight,
                        "NESW",
                    )
                }
                phase = CursorPhase.DONE
                host.exit()
            }

            CursorPhase.DONE -> Unit
        }
    }

    private fun applyDiagonalIcon(icon: CursorIcon, label: String, next: CursorPhase) {
        val result = window?.cursor?.setIcon(icon)
        diagonalRequestSucceeded = result is RequestResult.Success
        log.verify("the $label diagonal resize request succeeds", diagonalRequestSucceeded, result.toString())
        pumpCursor()
        advance(next)
    }

    private fun readDiagonalIcon(position: NSCursorFrameResizePosition, label: String) {
        autoreleasePool {
            val expected = NSCursor.frameResizeCursorFromPosition_inDirections(
                position,
                NSCursorFrameResizeDirections.NSCursorFrameResizeDirectionsAll,
            )
            val current = NSCursor.currentCursor()
            log.verify(
                "AppKit applies the $label diagonal resize icon",
                sameCursorAppearance(NSCursor(current), NSCursor(expected)),
                "current=${current.address()} expected=${expected.address()}",
            )
        }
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
        val native = onlyNativeWindow()
        if (native != null && native.isVisible()) {
            nativeWindow = native
            targets = computeCursorTargets(native)
            advance(CursorPhase.APPLY_ICON)
            return
        }
        if (phaseFrames > 120) {
            log.verify("the cursor window maps", false, "native=$native visible=${native?.isVisible()}")
            phase = CursorPhase.DONE
            host.exit()
        }
    }

    private fun advance(next: CursorPhase) {
        phase = next
        phaseFrames = 0
    }

    private fun pumpCursor() {
        val currentTargets = targets ?: return
        repeat(3) {
            warpCursor(currentTargets.outside)
            AppKitRuntime.turnRunLoop()
            warpCursor(currentTargets.inside)
            AppKitRuntime.turnRunLoop()
        }
    }
}

private data class CursorScenarioTargets(
    val inside: CGPoint,
    val outside: CGPoint,
)

private fun onlyNativeWindow(): NSWindow? = autoreleasePool {
    val windows = NSArray(NSApplication(NSApplication.sharedApplication()).windows())
    if (windows.count() == 0L) null else NSWindow(windows.objectAtIndex(0L))
}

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
