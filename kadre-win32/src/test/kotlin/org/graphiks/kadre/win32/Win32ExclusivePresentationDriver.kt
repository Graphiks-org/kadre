package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import org.graphiks.kffi.win32.generated.DefWindowProcW
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.SetLastError
import org.graphiks.kffi.win32.generated.SetWindowLongPtrW
import org.graphiks.kffi.win32.generated.ShowWindow
import org.graphiks.kffi.win32.managed.Win32ExclusiveWindowPresentationLease
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32PlacementValue
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowPlacement
import org.graphiks.kffi.win32.managed.Win32WindowPresentationCloseResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationOpenResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationReadback
import org.graphiks.kffi.win32.managed.Win32WindowPresentationRestoreResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationResult
import org.graphiks.kffi.win32.managed.Win32WindowPresentationSnapshot
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTarget
import org.graphiks.kffi.win32.managed.Win32WindowPresentationTerminalRestoration
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.graphiks.kffi.win32.managed.Win32WindowRect
import org.graphiks.kffi.win32.managed.Win32WindowSnapshot

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Runs the owned hidden-HWND presentation round-trip in a separate process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1 && args.single() == "hidden-roundtrip") {
        "expected the Win32 exclusive presentation hidden-roundtrip scenario"
    }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 exclusive presentation scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 exclusive presentation scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val failure = try {
        onPresentationWorker(::verifyHiddenRoundtrip)
        null
    } catch (error: Throwable) {
        error
    }
    verify("hidden-roundtrip completed", failure == null, failure?.toString() ?: "null")
    failure?.printStackTrace()
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun verifyHiddenRoundtrip() {
    Win32ManagedWindow.open("kadre-exclusive-presentation") { hwnd, message, wParam, lParam ->
        DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
    }.use { window ->
        val hwnd = window.hwnd
        val initialProperties = Win32WindowProperties.read(hwnd)
        val initialPlacement = Win32WindowPlacement.read(hwnd)
        val initialTopmost = Win32WindowOperations.readTopmost(hwnd)
        check(!initialProperties.visible) { "the owned test HWND must start hidden" }
        check(!initialTopmost) { "the owned test HWND must not start topmost" }
        var lease: Win32ExclusiveWindowPresentationLease? = null
        var primary: Throwable? = null
        try {
            val opened = openWin32ExclusivePresentation(hwnd)
            check(opened is Win32WindowPresentationOpenResult.Opened) { "open failed: $opened" }
            val openedLease = opened.lease
            lease = openedLease
            check(openedLease.initial.properties == initialProperties) {
                "opening properties differ: ${openedLease.initial.properties} != $initialProperties"
            }
            check(openedLease.initial.placement.normalPosition == initialPlacement.normalPosition) {
                "opening placement differs"
            }
            check(openedLease.initial.topmost == initialTopmost) { "opening topmost differs" }
            val duplicate = openWin32ExclusivePresentation(hwnd)
            check(duplicate is Win32WindowPresentationOpenResult.DuplicateWindowLease) {
                "duplicate open was not refused: $duplicate"
            }
            val targetExtendedStyle = initialProperties.extendedStyle and 0x00020301.inv()
            val target = Win32WindowPresentationTarget(
                bounds = Win32WindowRect(
                    initialProperties.outer.x + 16,
                    initialProperties.outer.y + 16,
                    320,
                    240,
                ),
                style = (initialProperties.style and 0x00CF0000.inv()) or Int.MIN_VALUE,
                extendedStyle = targetExtendedStyle,
                visible = false,
                topmost = (targetExtendedStyle and 0x00000008) != 0,
            )
            val presentation = openedLease.present(target)
            check(presentation is Win32WindowPresentationResult.Presented) {
                "presentation failed: $presentation"
            }
            check(presentation.readback.properties.outer == target.bounds) {
                "presented bounds differ: ${presentation.readback.properties.outer} != ${target.bounds}"
            }
            check(presentation.readback.properties.style == target.style) { "presented style differs" }
            check(
                presentation.readback.properties.extendedStyle == target.extendedStyle,
            ) { "presented extended style differs" }
            check(!presentation.readback.properties.visible) { "the hidden HWND became visible" }
            check(!presentation.readback.topmost) { "the hidden HWND became topmost" }
            val restored = openedLease.restore()
            check(restored is Win32WindowPresentationRestoreResult.Restored) {
                "restore failed: $restored"
            }
            verifyRestored(restored.readback, openedLease.initial)
            val closed = openedLease.close()
            check(
                closed is Win32WindowPresentationCloseResult.Terminated &&
                    closed.restoration is Win32WindowPresentationTerminalRestoration.Restored,
            ) { "close failed: $closed" }
            val reopened = openWin32ExclusivePresentation(hwnd)
            check(reopened is Win32WindowPresentationOpenResult.Opened) {
                "reopen after close failed: $reopened"
            }
            val reopenedLease = reopened.lease
            lease = reopenedLease
            val reclosed = reopenedLease.close()
            check(
                reclosed is Win32WindowPresentationCloseResult.Terminated &&
                    reclosed.restoration is Win32WindowPresentationTerminalRestoration.Restored,
            ) { "second close failed: $reclosed" }
            println("PASS  hidden presentation hwnd=$hwnd restored=true")
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            try {
                val close = lease?.close()
                if (close !is Win32WindowPresentationCloseResult.Terminated ||
                    close.restoration !is Win32WindowPresentationTerminalRestoration.Restored
                ) {
                    restoreDefensively(hwnd, initialProperties, initialPlacement, initialTopmost)
                }
                verifyInitialState(hwnd, initialProperties, initialPlacement, initialTopmost)
            } catch (cleanup: Throwable) {
                val original = primary
                if (original != null) {
                    original.addSuppressed(cleanup)
                } else {
                    throw cleanup
                }
            }
        }
    }
}

private fun restoreDefensively(
    hwnd: Long,
    properties: Win32WindowSnapshot,
    placement: Win32PlacementValue,
    topmost: Boolean,
) {
    Win32WindowProperties.setStyle(hwnd, properties.style)
    Win32WindowPlacement.write(hwnd, placement)
    setExtendedStyle(hwnd, properties.extendedStyle)
    Win32WindowOperations.setTopmost(hwnd, topmost)
    ShowWindow(MemorySegment.ofAddress(hwnd), if (properties.visible) 5 else 0)
}

private fun setExtendedStyle(hwnd: Long, style: Int) {
    SetLastError(0)
    val previous = SetWindowLongPtrW(
        MemorySegment.ofAddress(hwnd),
        -20,
        style.toLong() and 0xffffffffL,
    )
    val error = GetLastError()
    check(previous != 0L || error == 0) { "SetWindowLongPtrW(exStyle) failed: $error" }
}

private fun verifyInitialState(
    hwnd: Long,
    properties: Win32WindowSnapshot,
    placement: Win32PlacementValue,
    topmost: Boolean,
) {
    val current = Win32WindowProperties.read(hwnd)
    check(current.style == properties.style) { "initial style was not restored" }
    check(current.extendedStyle == properties.extendedStyle) { "initial extended style was not restored" }
    check(current.visible == properties.visible) { "initial visibility was not restored" }
    check(current.clientWidth == properties.clientWidth) { "initial client width was not restored" }
    check(current.clientHeight == properties.clientHeight) { "initial client height was not restored" }
    check(Win32WindowPlacement.read(hwnd).normalPosition == placement.normalPosition) {
        "initial placement was not restored"
    }
    check(Win32WindowOperations.readTopmost(hwnd) == topmost) { "initial topmost was not restored" }
}

private fun verifyRestored(
    actual: Win32WindowPresentationReadback,
    initial: Win32WindowPresentationSnapshot,
) {
    check(actual.placement.normalPosition == initial.placement.normalPosition) {
        "restored normal placement differs"
    }
    check(actual.properties.style == initial.properties.style) { "restored style differs" }
    check(actual.properties.extendedStyle == initial.properties.extendedStyle) {
        "restored extended style differs"
    }
    check(actual.properties.visible == initial.properties.visible) { "restored visibility differs" }
    check(actual.properties.clientWidth == initial.properties.clientWidth) {
        "restored client width differs"
    }
    check(actual.properties.clientHeight == initial.properties.clientHeight) {
        "restored client height differs"
    }
    check(actual.topmost == initial.topmost) { "restored topmost differs" }
}

private fun onPresentationWorker(block: () -> Unit) {
    val callbackFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kadre-win32-exclusive-presentation-driver").apply { isDaemon = true }
    }
    val future = executor.submit(
        Callable {
            val worker = Thread.currentThread()
            val previousHandler = worker.uncaughtExceptionHandler
            worker.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                callbackFailures += error
            }
            try {
                block()
            } finally {
                worker.uncaughtExceptionHandler = previousHandler
            }
        },
    )
    try {
        future.get(20L, TimeUnit.SECONDS)
        check(callbackFailures.isEmpty()) { "native callback failures: $callbackFailures" }
    } catch (failure: Throwable) {
        if (callbackFailures.isNotEmpty()) {
            failure.addSuppressed(IllegalStateException("native callback failures: $callbackFailures"))
        }
        throw failure
    } finally {
        future.cancel(true)
        executor.shutdownNow()
    }
}
