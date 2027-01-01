package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.SendMessageW
import org.graphiks.kffi.win32.generated.SetLastError
import org.graphiks.kffi.win32.generated.SetWindowLongPtrW
import org.graphiks.kffi.win32.generated.ShowWindow
import org.graphiks.kffi.win32.managed.Win32DisplayModeLease
import org.graphiks.kffi.win32.managed.Win32ExclusiveWindowPresentationLease
import org.graphiks.kffi.win32.managed.Win32DisplayModeLeaseOpenResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeOperation
import org.graphiks.kffi.win32.managed.Win32DisplayModeReadback
import org.graphiks.kffi.win32.managed.Win32DisplayModeReleaseResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32PlacementValue
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowPlacement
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
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.graphiks.kffi.win32.managed.Win32WindowSnapshot

private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

/** Runs one Win32 exclusive window-lifecycle scenario in a separate process. */
public fun main(args: Array<String>): Unit {
    require(args.size == 1) { "expected one Win32 exclusive lifecycle scenario" }
    check(System.getProperty("os.name").startsWith("Windows")) {
        "Win32 exclusive lifecycle scenarios require Windows"
    }
    check(System.getenv("KADRE_WIN32_INTEGRATION") == "1") {
        "Win32 exclusive lifecycle scenarios require KADRE_WIN32_INTEGRATION=1"
    }
    val scenario = args.single()
    val failure = try {
        when (scenario) {
            "hidden-guards" -> verifyHiddenGuards()
            "visible-roundtrip" -> verifyVisibleRoundtrip()
            "recovery-guards" -> verifyRecoveryGuards()
            "idle-exit-guards" -> verifyIdleExitGuards()
            "entry-failure-reset" -> verifyEntryFailureReset()
            "entry-retained-recovery" -> verifyEntryRetainedRecovery()
            "event-loop-orphan-recovery" -> verifyEventLoopOrphanRecovery()
            else -> throw IllegalArgumentException("unknown Win32 exclusive lifecycle scenario: $scenario")
        }
        null
    } catch (error: Throwable) {
        error
    }
    verify("$scenario completed", failure == null, failure?.toString() ?: "null")
    failure?.printStackTrace()
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (failures == 0) 0 else 1)
}

private fun verifyHiddenGuards() {
    val calls = mutableListOf<String>()
    val host = Win32Host(
        displayTracker = Win32DisplayTracker(read = { emptyList() }),
        exclusiveServicesFactory = Win32ExclusiveServicesFactory { _, recoveries ->
            guardServices(calls, recoveries)
        },
        onWakeUp = {},
    )
    val application = RecordingApplication()
    try {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-hidden-guards",
                visible = false,
            ),
        )
        check(created is RequestResult.Success) { "hidden creation failed: $created" }
        val window = created.value as Win32Window
        host.dispatchPending(application)

        val runtime = window.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(runtime is RequestResult.Failure) { "hidden runtime entry succeeded: $runtime" }
        check(runtime.error is org.graphiks.kadre.RequestError.Invalid) {
            "hidden runtime entry did not report Invalid: $runtime"
        }
        check(calls.isEmpty()) { "hidden runtime entry performed native work: $calls" }

        val initial = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-hidden-initial",
                visible = false,
                fullscreen = FullscreenMode.Exclusive(),
            ),
        )
        check(initial is RequestResult.Failure) { "hidden initial entry succeeded: $initial" }
        check(initial.error is org.graphiks.kadre.RequestError.Invalid) {
            "hidden initial entry did not report Invalid: $initial"
        }
        check(host.windows().size == 1) { "hidden initial failure registered a window" }
        check(calls.isEmpty()) { "hidden initial entry performed native work: $calls" }

        window.close()
    } finally {
        host.finish(application)
    }

    verify("hidden runtime and initial entry are Invalid without lease work", calls.isEmpty(), calls.toString())
    verify(
        "hidden idle close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  hidden guards completed without resolver or lease calls")
}

private fun verifyVisibleRoundtrip() {
    val fixture = LifecycleFixture()
    val host = fixture.createHost()
    val application = RecordingApplication()
    var window: Win32Window? = null
    var baseline: NativeBaseline? = null
    cleanWindowScenario(
        host = host,
        application = application,
        fixture = fixture,
        window = { window },
        baseline = { baseline },
    ) {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-visible-roundtrip",
                visible = true,
            ),
        )
        check(created is RequestResult.Success) { "visible creation failed: $created" }
        val createdWindow = created.value as Win32Window
        window = createdWindow
        val hwnd = createdWindow.hwnd
        baseline = readNativeBaseline(hwnd)
        check(baseline.properties.visible) { "the authorized test HWND is not visible" }
        val surface = createdWindow.surface.current
        check(surface != null) { "the visible window has no surface" }
        host.dispatchPending(application)

        val entered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(entered is RequestResult.Success) { "visible fake entry failed: $entered" }
        check(
            fixture.calls == listOf(
                "openWindow",
                "resolve",
                "openDisplay",
                "readDisplay",
                "present",
                "readDisplay",
            ),
        ) { "unexpected entry order: ${fixture.calls}" }
        check(createdWindow.hwnd == hwnd) { "exclusive entry replaced the HWND" }
        check(createdWindow.surface.current === surface) { "exclusive entry replaced the surface" }
        check(createdWindow.isFullscreenControlled) { "exclusive entry is not tracked" }

        val callsBeforeFocus = fixture.calls.size
        SendMessageW(MemorySegment.ofAddress(hwnd), WIN32_WM_KILLFOCUS, 0L, 0L)
        check(fixture.calls.size == callsBeforeFocus) { "focus loss performed exclusive work" }
        check(createdWindow.isFullscreenControlled) { "focus loss left exclusive state" }

        SendMessageW(MemorySegment.ofAddress(hwnd), Win32ManagedWindow.WM_CLOSE, 0L, 0L)
        host.dispatchPending(application)
        check(fixture.calls.size == callsBeforeFocus) { "CloseRequested performed exclusive work" }
        check(createdWindow.surface.current === surface) { "CloseRequested invalidated the surface" }
        check(application.events.count { event -> event == WindowEvent.CloseRequested } == 1) {
            "CloseRequested was not delivered once: ${application.events}"
        }

        val initialDecorations = createdWindow.chrome.decorations
        val nativeBeforeChrome = Win32WindowProperties.read(hwnd)
        createdWindow.chrome.decorations = !initialDecorations
        check(createdWindow.chrome.decorations != initialDecorations) {
            "decorations intent was not retained"
        }
        check(Win32WindowProperties.read(hwnd).style == nativeBeforeChrome.style) {
            "deferred decorations changed the native style during exclusive control"
        }
        val position = createdWindow.chrome.setPosition(LogicalPosition(0.0, 0.0))
        check(position is RequestResult.Failure && position.error is RequestError.Invalid) {
            "position was not refused during exclusive control: $position"
        }
        val minimum = createdWindow.chrome.setMinSize(null)
        check(minimum is RequestResult.Failure && minimum.error is RequestError.Invalid) {
            "minimum size was not refused during exclusive control: $minimum"
        }

        val exited = createdWindow.chrome.setFullscreen(null)
        check(exited is RequestResult.Success) { "visible fake exit failed: $exited" }
        check(
            fixture.calls.takeLast(3) == listOf("restoreWindow", "releaseDisplay", "closeWindow"),
        ) { "unexpected exit order: ${fixture.calls}" }
        check(!createdWindow.isFullscreenControlled) { "exclusive state survived certified exit" }
        check(createdWindow.surface.current === surface) { "exclusive exit replaced the surface" }
        val expectedStyle = win32WindowStyle(
            baseline.properties.style,
            createdWindow.chrome.resizable,
            createdWindow.chrome.decorations,
        )
        check(Win32WindowProperties.read(hwnd).style == expectedStyle) {
            "deferred chrome was not applied after certified exit"
        }

        createdWindow.chrome.decorations = initialDecorations
        createdWindow.close()
    }

    verify(
        "visible close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  visible fake-lease roundtrip preserved HWND, surface, focus and chrome ordering")
}

private fun verifyRecoveryGuards() {
    val fixture = LifecycleFixture()
    val host = fixture.createHost()
    val application = RecordingApplication()
    var window: Win32Window? = null
    var baseline: NativeBaseline? = null
    cleanWindowScenario(
        host = host,
        application = application,
        fixture = fixture,
        window = { window },
        baseline = { baseline },
    ) {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-recovery-guards",
                visible = true,
            ),
        )
        check(created is RequestResult.Success) { "recovery window creation failed: $created" }
        val createdWindow = created.value as Win32Window
        window = createdWindow
        val hwnd = createdWindow.hwnd
        baseline = readNativeBaseline(hwnd)
        host.dispatchPending(application)

        val entered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(entered is RequestResult.Success) { "recovery entry failed: $entered" }
        val initialDecorations = createdWindow.chrome.decorations
        createdWindow.chrome.decorations = !initialDecorations
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val failedExit = createdWindow.chrome.setFullscreen(null)
        check(failedExit is RequestResult.Failure) { "unconfirmed exit succeeded: $failedExit" }
        check(createdWindow.isFullscreenControlled) { "retained exit lost exclusive control" }
        check(Win32WindowProperties.read(hwnd).style == baseline.properties.style) {
            "retained exit flushed deferred chrome"
        }

        createdWindow.setNativeVisible(false)
        val hiddenStyle = Win32WindowProperties.read(hwnd).style
        fixture.calls.clear()
        val hidden = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(hidden is RequestResult.Failure && hidden.error is RequestError.Invalid) {
            "hidden recovery was not Invalid: $hidden"
        }
        check(fixture.calls.isEmpty()) { "hidden recovery performed lease work: ${fixture.calls}" }
        check(Win32WindowProperties.read(hwnd).style == hiddenStyle) {
            "hidden recovery flushed deferred chrome"
        }

        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
            emptyList(),
        )
        createdWindow.close()
    }

    verify(
        "retained close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  hidden recovery stops before cleanup and retained close restores the display")
}

private fun verifyIdleExitGuards() {
    val fixture = LifecycleFixture()
    val host = fixture.createHost()
    val application = RecordingApplication()
    var window: Win32Window? = null
    var baseline: NativeBaseline? = null
    cleanWindowScenario(
        host = host,
        application = application,
        fixture = fixture,
        window = { window },
        baseline = { baseline },
    ) {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-idle-exit-guards",
                visible = true,
                level = WindowLevel.NORMAL,
            ),
        )
        check(created is RequestResult.Success) { "idle-exit window creation failed: $created" }
        val createdWindow = created.value as Win32Window
        window = createdWindow
        val hwnd = createdWindow.hwnd
        baseline = readNativeBaseline(hwnd)
        host.dispatchPending(application)

        val entered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(entered is RequestResult.Success) { "idle-exit entry failed: $entered" }
        createdWindow.chrome.level = WindowLevel.ALWAYS_ON_TOP
        check(!Win32WindowOperations.readTopmost(hwnd)) {
            "deferred level changed native topmost during exclusive control"
        }
        val lease = checkNotNull(fixture.windowLease)
        lease.restoreResult = Win32WindowPresentationRestoreResult.Closed
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
            listOf(exclusiveFailure(Win32DisplayModeOperation.Readback, 5, "late")),
        )

        val failedExit = createdWindow.chrome.setFullscreen(null)
        check(failedExit is RequestResult.Failure) { "idle failed exit succeeded: $failedExit" }
        check(createdWindow.isFullscreenControlled) { "idle failure lost deferred control" }
        val callsAfterFailure = fixture.calls.size
        check(!Win32WindowOperations.readTopmost(hwnd)) { "idle failure flushed deferred level" }

        setExtendedStyle(hwnd, baseline.properties.extendedStyle xor 1)
        val uncertified = createdWindow.chrome.setFullscreen(null)
        check(uncertified is RequestResult.Failure) {
            "uncertified native state was flushed: $uncertified"
        }
        check(fixture.calls.size == callsAfterFailure) {
            "certification failure performed lease work: ${fixture.calls}"
        }
        check(!Win32WindowOperations.readTopmost(hwnd)) {
            "certification failure applied deferred level"
        }
        check(createdWindow.chrome.level == WindowLevel.ALWAYS_ON_TOP) {
            "certification failure lost deferred level intent"
        }
        check(createdWindow.isFullscreenControlled) {
            "certification failure cleared exclusive control"
        }

        restoreNativeBaseline(hwnd, baseline)
        setCurrentDpi(createdWindow, 0)
        val partialFlush = createdWindow.chrome.setFullscreen(null)
        check(partialFlush is RequestResult.Failure) { "partial flush succeeded: $partialFlush" }
        check(fixture.calls.size == callsAfterFailure) {
            "partial flush performed lease work: ${fixture.calls}"
        }
        check(Win32WindowOperations.readTopmost(hwnd)) {
            "the injected failure happened before the native topmost write"
        }
        check(createdWindow.isFullscreenControlled) { "partial flush cleared exclusive control" }
        check(createdWindow.chrome.level == WindowLevel.ALWAYS_ON_TOP) {
            "partial flush lost deferred level intent"
        }

        setCurrentDpi(createdWindow, baseline.properties.dpi)
        val retried = createdWindow.chrome.setFullscreen(null)
        check(retried is RequestResult.Success) { "certified flush retry failed: $retried" }
        check(fixture.calls.size == callsAfterFailure) {
            "certified flush retry performed lease work: ${fixture.calls}"
        }
        check(!createdWindow.isFullscreenControlled) { "flush retry retained exclusive control" }
        check(Win32WindowOperations.readTopmost(hwnd)) { "flush retry lost the deferred level" }

        createdWindow.chrome.level = WindowLevel.NORMAL
        createdWindow.close()
    }

    verify(
        "idle recovery close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  uncertified exit blocks flush and certified partial flush retries without leases")
}

private fun verifyEntryFailureReset() {
    val fixture = LifecycleFixture()
    val host = fixture.createHost()
    val application = RecordingApplication()
    var window: Win32Window? = null
    var baseline: NativeBaseline? = null
    cleanWindowScenario(
        host = host,
        application = application,
        fixture = fixture,
        window = { window },
        baseline = { baseline },
    ) {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-entry-failure-reset",
                visible = true,
            ),
        )
        check(created is RequestResult.Success) { "entry-reset window creation failed: $created" }
        val createdWindow = created.value as Win32Window
        window = createdWindow
        val hwnd = createdWindow.hwnd
        baseline = readNativeBaseline(hwnd)
        host.dispatchPending(application)
        fixture.resolveResult = RequestResult.Failure(RequestError.Invalid("resolver boom"))

        val entered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(entered is RequestResult.Failure && entered.error is RequestError.Invalid) {
            "resolver failure did not remain Invalid: $entered"
        }
        check(!createdWindow.isFullscreenControlled) { "idle entry failure retained control" }
        check(
            fixture.calls == listOf("openWindow", "resolve", "restoreWindow", "closeWindow"),
        ) { "unexpected idle rollback: ${fixture.calls}" }

        val initialDecorations = createdWindow.chrome.decorations
        val styleBeforeChrome = Win32WindowProperties.read(hwnd).style
        createdWindow.chrome.decorations = !initialDecorations
        val expectedChromeStyle = win32WindowStyle(
            styleBeforeChrome,
            createdWindow.chrome.resizable,
            createdWindow.chrome.decorations,
        )
        check(Win32WindowProperties.read(hwnd).style == expectedChromeStyle) {
            "idle reset left chrome deferred"
        }
        val outer = Win32WindowProperties.read(hwnd).outer
        val scale = createdWindow.surface.scale.value
        val position = createdWindow.chrome.setPosition(
            LogicalPosition(outer.x / scale, outer.y / scale),
        )
        check(position is RequestResult.Success) { "idle reset rejected position: $position" }
        val minimum = createdWindow.chrome.setMinSize(null)
        check(minimum is RequestResult.Success) { "idle reset rejected minimum size: $minimum" }

        val callsAfterFailure = fixture.calls.size
        val styleBeforeNoOp = Win32WindowProperties.read(hwnd).style
        val noOp = createdWindow.chrome.setFullscreen(null)
        check(noOp is RequestResult.Success) { "idle null request failed: $noOp" }
        check(fixture.calls.size == callsAfterFailure) { "idle null request invented lease work" }
        check(Win32WindowProperties.read(hwnd).style == styleBeforeNoOp) {
            "idle null request invented a flush"
        }

        val borderless = createdWindow.chrome.setFullscreen(FullscreenMode.Borderless)
        check(borderless is RequestResult.Success) { "borderless after idle reset failed: $borderless" }
        check(fixture.calls.size == callsAfterFailure) {
            "borderless after idle reset used exclusive leases: ${fixture.calls}"
        }
        val restored = createdWindow.chrome.setFullscreen(null)
        check(restored is RequestResult.Success) { "borderless restore after reset failed: $restored" }
        check(fixture.calls.size == callsAfterFailure) {
            "borderless restore used exclusive leases: ${fixture.calls}"
        }
        createdWindow.close()
    }

    verify(
        "idle entry reset close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  idle entry failure restores chrome, requests and borderless without exclusive work")
}

private fun verifyEntryRetainedRecovery() {
    val fixture = LifecycleFixture()
    val host = fixture.createHost()
    val application = RecordingApplication()
    var window: Win32Window? = null
    var baseline: NativeBaseline? = null
    cleanWindowScenario(
        host = host,
        application = application,
        fixture = fixture,
        window = { window },
        baseline = { baseline },
    ) {
        host.openDisplays()
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre-win32-exclusive-entry-retained-recovery",
                visible = true,
            ),
        )
        check(created is RequestResult.Success) { "retained-entry window creation failed: $created" }
        val createdWindow = created.value as Win32Window
        window = createdWindow
        val hwnd = createdWindow.hwnd
        baseline = readNativeBaseline(hwnd)
        host.dispatchPending(application)
        fixture.presentResult = Win32WindowPresentationResult.Failed(
            Win32WindowPresentationFailure(
                Win32WindowPresentationOperation.PresentBounds,
                5,
                "boom",
            ),
        )
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val entered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(entered is RequestResult.Failure) { "retained entry failure succeeded: $entered" }
        check(createdWindow.isFullscreenControlled) { "retained entry failure cleared control" }
        val initialDecorations = createdWindow.chrome.decorations
        val nativeBeforeChrome = Win32WindowProperties.read(hwnd).style
        createdWindow.chrome.decorations = !initialDecorations
        check(Win32WindowProperties.read(hwnd).style == nativeBeforeChrome) {
            "retained entry failure stopped deferring chrome"
        }
        val position = createdWindow.chrome.setPosition(LogicalPosition(0.0, 0.0))
        check(position is RequestResult.Failure && position.error is RequestError.Invalid) {
            "retained entry failure accepted position: $position"
        }

        fixture.presentResult = null
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
            emptyList(),
        )
        fixture.calls.clear()
        val reentered = createdWindow.chrome.setFullscreen(FullscreenMode.Exclusive())
        check(reentered is RequestResult.Success) { "retained cleanup retry failed: $reentered" }
        check(
            fixture.calls == listOf(
                "restoreWindow",
                "releaseDisplay",
                "closeWindow",
                "openWindow",
                "resolve",
                "openDisplay",
                "readDisplay",
                "present",
                "readDisplay",
            ),
        ) { "cleanup did not precede new presentation: ${fixture.calls}" }

        val exited = createdWindow.chrome.setFullscreen(null)
        check(exited is RequestResult.Success) { "exit after retained retry failed: $exited" }
        check(!createdWindow.isFullscreenControlled) { "retained retry kept exclusive control" }
        createdWindow.close()
    }

    verify(
        "retained entry recovery close delivers one Lost",
        application.events.count { event -> event.isLost() } == 1,
        application.events.toString(),
    )
    println("PASS  retained entry failure preserves deferral and retries cleanup before presentation")
}

private fun verifyEventLoopOrphanRecovery() {
    val fixture = LifecycleFixture()
    val registry = Win32ExclusiveRecoveryRegistry { 0L }
    val loop = Win32EventLoop(
        ownerThread = Thread.currentThread(),
        gamepadMonitorOpener = FakeWin32GamepadMonitorOpener().opener,
        displayTrackerFactory = { Win32DisplayTracker(read = { emptyList() }) },
        exclusiveRecoveries = registry,
        exclusiveServicesFactory = fixture.servicesFactory,
    )
    val callbacks = mutableListOf<String>()
    var closeFailure: Throwable? = null
    var releaseCallsAtExit = -1
    var pendingAtExit = -1
    var lostCount = 0
    var failure: Throwable? = null
    try {
        loop.runBlocking(
            object : Application {
                override fun onStart(host: ApplicationHost) {
                    callbacks += "start"
                    val created = host.createWindow(
                        WindowAttributes(
                            title = "kadre-win32-exclusive-event-loop-orphan",
                            visible = true,
                        ),
                    )
                    check(created is RequestResult.Success) {
                        "event-loop window creation failed: $created"
                    }
                    val window = created.value as Win32Window
                    check(readNativeBaseline(window.hwnd).properties.visible) {
                        "the authorized event-loop HWND is not visible"
                    }
                    val entered = window.chrome.setFullscreen(FullscreenMode.Exclusive())
                    check(entered is RequestResult.Success) { "event-loop entry failed: $entered" }
                    fixture.calls.clear()
                    fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
                        Win32DisplayModeTerminal.Unknown,
                        listOf(
                            exclusiveFailure(
                                Win32DisplayModeOperation.RestoreInitialMode,
                                5,
                                "orphan",
                            ),
                        ),
                    )

                    closeFailure = runCatching { window.close() }.exceptionOrNull()
                    check(closeFailure is IllegalStateException) {
                        "event-loop close did not report its orphan: $closeFailure"
                    }
                    check(registry.pendingCount == 1) {
                        "controller close did not transfer one orphan: ${registry.pendingCount}"
                    }
                    check(fixture.displayFake.releaseCalls == 1) {
                        "unexpected releases before exit: ${fixture.displayFake.releaseCalls}"
                    }
                    callbacks += "close"
                    host.exit()
                }

                override fun onWindowEvent(window: WindowId, event: WindowEvent) {
                    if (event.isLost()) {
                        lostCount++
                        callbacks += "lost:${fixture.displayFake.releaseCalls}:${registry.pendingCount}"
                    }
                }

                override fun onExit(host: ApplicationHost) {
                    releaseCallsAtExit = fixture.displayFake.releaseCalls
                    pendingAtExit = registry.pendingCount
                    callbacks += "exit:$releaseCallsAtExit:$pendingAtExit"
                    fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
                        Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
                        emptyList(),
                    )
                }
            },
        )
    } catch (error: Throwable) {
        failure = error
    } finally {
        fixture.displayFake.releaseFailure = null
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
            emptyList(),
        )
        val report = registry.close()
        if (report.pendingCount != 0 || report.failures.isNotEmpty()) {
            val cleanup = IllegalStateException("event-loop fake recovery cleanup failed: $report")
            val previous = failure
            if (previous == null) {
                failure = cleanup
            } else {
                previous.addSuppressed(cleanup)
                failure = previous
            }
        }
        loop.close()
    }
    failure?.let { throw it }

    val close = closeFailure
    check(close is IllegalStateException) { "missing event-loop close failure" }
    check(close.message?.contains("orphan") == true) { "close failure lost detail: $close" }
    check(releaseCallsAtExit == 1) { "release ran before onExit: $releaseCallsAtExit" }
    check(pendingAtExit == 1) { "orphan was not pending at onExit: $pendingAtExit" }
    check(lostCount == 1) { "event-loop Lost count was $lostCount" }
    check(registry.pendingCount == 0) { "final recovery retained ${registry.pendingCount} owners" }
    check(fixture.displayFake.releaseCalls == 2) {
        "final recovery did not release exactly once more: ${fixture.displayFake.releaseCalls}"
    }
    check(
        fixture.calls == listOf("closeWindow", "releaseDisplay", "releaseDisplay"),
    ) { "unexpected event-loop lease order: ${fixture.calls}" }
    check(
        callbacks == listOf("start", "close", "lost:1:1", "exit:1:1"),
    ) { "unexpected teardown callback order: $callbacks" }
    println("PASS  controller orphan reaches the event-loop registry for final recovery after onExit")
}

private class LifecycleFixture {
    val calls = mutableListOf<String>()
    val target = lifecycleTarget()
    val displayFake = FakeExclusiveLease(target)
    val displayLease = LifecycleRecordingDisplayLease(displayFake, calls)
    var windowLease: FakeLifecycleWindowLease? = null
        private set
    var resolveResult: RequestResult<Win32ExclusiveTarget>? = null
    var presentResult: Win32WindowPresentationResult? = null

    val servicesFactory = Win32ExclusiveServicesFactory { _, recoveries ->
        Win32ExclusiveServices(
            session = Win32ExclusiveSession(
                resolver = Win32ExclusiveTargetResolver { _, _ ->
                    calls += "resolve"
                    resolveResult ?: RequestResult.Success(target)
                },
                leases = Win32ExclusiveLeaseFactory { _ ->
                    calls += "openDisplay"
                    Win32DisplayModeLeaseOpenResult.Opened(displayLease)
                },
                recoveries = recoveries,
            ),
            windowLeases = Win32ExclusivePresentationLeaseFactory { hwnd ->
                calls += "openWindow"
                val lease = FakeLifecycleWindowLease(hwnd, calls).also {
                    it.presentResult = presentResult
                    windowLease = it
                }
                Win32WindowPresentationOpenResult.Opened(lease)
            },
        )
    }

    fun createHost(): Win32Host = Win32Host(
        displayTracker = Win32DisplayTracker(read = { emptyList() }),
        exclusiveServicesFactory = servicesFactory,
        onWakeUp = {},
    )
}

private class LifecycleRecordingDisplayLease(
    val fake: FakeExclusiveLease,
    private val calls: MutableList<String>,
) : Win32DisplayModeLease by fake {
    override fun readback(): Win32DisplayModeReadback {
        calls += "readDisplay"
        return fake.readback()
    }

    override fun release(): Win32DisplayModeReleaseResult {
        calls += "releaseDisplay"
        return fake.release()
    }
}

private class FakeLifecycleWindowLease(
    override val hwnd: Long,
    private val calls: MutableList<String>,
) : Win32ExclusiveWindowPresentationLease {
    override val initial: Win32WindowPresentationSnapshot = readNativeBaseline(hwnd).let { baseline ->
        Win32WindowPresentationSnapshot(
            properties = baseline.properties,
            placement = baseline.placement,
            topmost = baseline.topmost,
        )
    }

    var presentResult: Win32WindowPresentationResult? = null
    var readbackResult: Win32WindowPresentationReadbackResult? = null
    var restoreResult: Win32WindowPresentationRestoreResult? = null
    var closeResult: Win32WindowPresentationCloseResult? = null
    private var current: Win32WindowPresentationReadback = initialReadback(initial)

    override fun present(target: Win32WindowPresentationTarget): Win32WindowPresentationResult {
        calls += "present"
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
        calls += "readWindow"
        return readbackResult ?: Win32WindowPresentationReadbackResult.Readback(current)
    }

    override fun restore(): Win32WindowPresentationRestoreResult {
        calls += "restoreWindow"
        val result = restoreResult ?: Win32WindowPresentationRestoreResult.Restored(
            initialReadback(initial),
        )
        if (result is Win32WindowPresentationRestoreResult.Restored) current = result.readback
        return result
    }

    override fun close(): Win32WindowPresentationCloseResult {
        calls += "closeWindow"
        return closeResult ?: Win32WindowPresentationCloseResult.Terminated(
            Win32WindowPresentationTerminalRestoration.NotRequired,
            emptyList(),
        )
    }
}

private data class NativeBaseline(
    val properties: Win32WindowSnapshot,
    val placement: Win32PlacementValue,
    val topmost: Boolean,
)

private fun readNativeBaseline(hwnd: Long): NativeBaseline = NativeBaseline(
    properties = Win32WindowProperties.read(hwnd),
    placement = Win32WindowPlacement.read(hwnd),
    topmost = Win32WindowOperations.readTopmost(hwnd),
)

private fun initialReadback(
    initial: Win32WindowPresentationSnapshot,
): Win32WindowPresentationReadback = Win32WindowPresentationReadback(
    properties = initial.properties,
    placement = initial.placement,
    topmost = initial.topmost,
)

private fun restoreNativeBaseline(hwnd: Long, baseline: NativeBaseline) {
    Win32WindowProperties.setStyle(hwnd, baseline.properties.style)
    Win32WindowPlacement.write(hwnd, baseline.placement)
    setExtendedStyle(hwnd, baseline.properties.extendedStyle)
    Win32WindowOperations.setTopmost(hwnd, baseline.topmost)
    ShowWindow(MemorySegment.ofAddress(hwnd), if (baseline.properties.visible) 5 else 0)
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

private fun cleanWindowScenario(
    host: Win32Host,
    application: RecordingApplication,
    fixture: LifecycleFixture,
    window: () -> Win32Window?,
    baseline: () -> NativeBaseline?,
    action: () -> Unit,
) {
    var failure: Throwable? = null
    try {
        action()
    } catch (error: Throwable) {
        failure = error
    }

    fun cleanup(action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            val previous = failure
            failure = if (previous == null) {
                error
            } else {
                if (previous !== error) previous.addSuppressed(error)
                previous
            }
        }
    }

    cleanup {
        fixture.displayFake.releaseFailure = null
        fixture.displayFake.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(fixture.displayFake.initial.key),
            emptyList(),
        )
        fixture.windowLease?.restoreResult = null
        fixture.windowLease?.closeResult = null
    }
    val current = window()
    if (current != null && !current.isClosed) {
        val initial = baseline()
        if (initial != null) {
            cleanup { setCurrentDpi(current, initial.properties.dpi) }
            cleanup { restoreNativeBaseline(current.hwnd, initial) }
        }
    }
    cleanup { host.finish(application) }
    cleanup { host.closeExclusiveRecoveries() }
    failure?.let { throw it }
}

/** Injects one deterministic geometry failure without adding a production test hook. */
private fun setCurrentDpi(window: Win32Window, dpi: Int) {
    val field = Win32Window::class.java.getDeclaredField("currentDpi")
    field.isAccessible = true
    field.setInt(window, dpi)
}

private fun lifecycleTarget(): Win32ExclusiveTarget {
    val mode = exclusiveMode(key = 77L, width = 800, height = 600)
    val sample = exclusiveSample(
        monitor = 1L,
        identity = "lifecycle-display",
        deviceName = "FAKE-DISPLAY",
        width = 800,
        height = 600,
        modes = listOf(mode),
        current = mode,
    )
    return exclusiveTarget(sample, mode)
}

private fun guardServices(
    calls: MutableList<String>,
    recoveries: Win32ExclusiveRecoveryRegistry,
): Win32ExclusiveServices = Win32ExclusiveServices(
    session = Win32ExclusiveSession(
        resolver = Win32ExclusiveTargetResolver { _, _ ->
            calls += "resolve"
            error("unexpected resolver call")
        },
        leases = Win32ExclusiveLeaseFactory { _ ->
            calls += "openDisplay"
            error("unexpected display lease open")
        },
        recoveries = recoveries,
    ),
    windowLeases = Win32ExclusivePresentationLeaseFactory { _ ->
        calls += "openWindow"
        error("unexpected window lease open")
    },
)

private class RecordingApplication : Application {
    val events = mutableListOf<WindowEvent>()

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        events += event
    }
}

private fun WindowEvent.isLost(): Boolean =
    this is WindowEvent.Surface && event == SurfaceEvent.Lost
