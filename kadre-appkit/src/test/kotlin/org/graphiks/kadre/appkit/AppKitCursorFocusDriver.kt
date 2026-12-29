@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.managed.allocate

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main() {
    AppKitApplication.ensureLaunched()
    val pointerLocks = AppKitPointerLockManager()
    var windowA: AppKitWindow? = null
    var windowB: AppKitWindow? = null
    try {
        val viewA = RecordingCursorView()
        val viewB = RecordingCursorView()
        var nativeAAddress: MemorySegment? = null
        var nativeBAddress: MemorySegment? = null
        val services = unusedExclusiveServices()

        val resultA = AppKitWindow.create(
            id = WindowId(0xC001L),
            attributes = WindowAttributes(
                title = "kadre cursor focus A",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
            pointerLocks = pointerLocks,
            exclusiveServices = services,
            allocateWindow = {
                ObjCRuntime.allocate("NSWindow").also { nativeAAddress = it }
            },
            cursorViewFactory = { _, _ -> viewA },
        )
        val createdA = resultA.getOrNull()
        verify("A creation succeeds", createdA != null, resultA.toString())
        check(createdA != null) { "A creation failed: $resultA" }
        windowA = createdA
        val nativeA = NSWindow(requireNotNull(nativeAAddress))
        verify("A is key after creation", nativeA.isKeyWindow())
        val beforeResign = viewA.invalidations

        val resultB = AppKitWindow.create(
            id = WindowId(0xC002L),
            attributes = WindowAttributes(
                title = "kadre cursor focus B",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
            pointerLocks = pointerLocks,
            exclusiveServices = services,
            allocateWindow = {
                ObjCRuntime.allocate("NSWindow").also { nativeBAddress = it }
            },
            cursorViewFactory = { _, _ -> viewB },
        )
        val createdB = resultB.getOrNull()
        verify("B creation succeeds", createdB != null, resultB.toString())
        check(createdB != null) { "B creation failed: $resultB" }
        windowB = createdB
        val nativeB = NSWindow(requireNotNull(nativeBAddress))
        verify(
            "B takes key focus from A",
            nativeB.isKeyWindow() && !nativeA.isKeyWindow(),
            "keyA=${nativeA.isKeyWindow()} keyB=${nativeB.isKeyWindow()}",
        )
        verify(
            "focus resign does not invalidate A cursor rects",
            viewA.invalidations == beforeResign,
            "before=$beforeResign after=${viewA.invalidations}",
        )

        val beforeRegain = viewA.invalidations
        nativeA.makeKeyAndOrderFront(MemorySegment.NULL)
        verify(
            "A regains key focus",
            nativeA.isKeyWindow() && !nativeB.isKeyWindow(),
            "keyA=${nativeA.isKeyWindow()} keyB=${nativeB.isKeyWindow()}",
        )
        verify(
            "focus regain invalidates A cursor rects",
            viewA.invalidations > beforeRegain,
            "before=$beforeRegain after=${viewA.invalidations}",
        )
    } catch (error: Throwable) {
        verify("focus scenario completes without throwing", false, error.toString())
        error.printStackTrace()
    } finally {
        try {
            windowB?.close()
        } catch (error: Throwable) {
            verify("B closes cleanly", false, error.toString())
        }
        try {
            windowA?.close()
        } catch (error: Throwable) {
            verify("A closes cleanly", false, error.toString())
        }
        try {
            pointerLocks.close()
        } catch (error: Throwable) {
            verify("pointer locks close cleanly", false, error.toString())
        }
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    System.out.flush()
    exitProcess(if (failures == 0) 0 else 1)
}

private class RecordingCursorView : AppKitCursorView {
    var invalidations = 0
        private set

    override fun invalidate() {
        invalidations++
    }

    override fun addCursorRect(cursor: MemorySegment) = Unit
}

private fun unusedExclusiveServices() = AppKitExclusiveServices(
    targets = AppKitExclusiveTargetResolver { _, _ -> error("unused resolver") },
    windowLeases = AppKitWindowLeaseFactory { error("unused window lease") },
    displayLeases = AppKitDisplayLeaseFactory { _, _ -> error("unused display lease") },
    recoveries = AppKitExclusiveRecoveryRegistry { 0L },
    isMacOs26OrLater = { true },
)
