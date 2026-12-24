@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowId
import org.graphiks.kffi.objc.NSNotificationCenter
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowWillCloseNotification
import org.graphiks.kffi.objc.appkit.CGDisplayBoundsSnapshot
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLease
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayLeaseOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeFailure
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayNativeOperation
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReadback
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayReleaseResult
import org.graphiks.kffi.objc.appkit.ExclusiveDisplayTerminal
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationCloseResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationLease
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationOpenResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadback
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationReadbackResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationRestoreResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationResult
import org.graphiks.kffi.objc.appkit.ExclusiveWindowPresentationTerminalRestoration
import org.graphiks.kffi.objc.managed.observe

/**
 * Drives the public [AppKitWindow.create] wiring on the process main thread when creation-time
 * exclusive entry fails after native mutation.
 *
 * Run forked with `-XstartOnFirstThread` through [AppKitExclusiveCreateCleanupProcessTest], never
 * in a Gradle test worker: the creation under test builds a real `NSWindow`, which AppKit gates on
 * `pthread_main_np()`. Every exclusive lease, the target resolver and the platform gate are
 * deterministic fakes, so no real display is ever captured or reconfigured and the driver runs in
 * the default test task on any macOS; only the window itself is real, and every scenario closes
 * what it creates.
 *
 * Scenario A fails the display open with `FailedAfterCapture` plus a recovery lease whose release
 * stays unconfirmed, so the rollback keeps the lease in Recovery and the creation-time close both
 * transfers it to the recovery registry exactly once and throws, aggregating the close failure
 * after the entry failure. Scenario B fails the same way but lets the close-time release confirm,
 * so the close is clean and `create` must return the entry failure unchanged. Scenario C proves a
 * plain creation still works afterwards, so the failed creations left no native damage behind.
 */
private var failures = 0

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main() {
    AppKitApplication.ensureLaunched()
    val willClose = WillCloseCounter()
    try {
        runScenario("A") { scenarioThrowingCloseAggregatesEntryAndClose(willClose) }
        runScenario("B") { scenarioCleanCloseReturnsTheEntryFailureUnchanged(willClose) }
        runScenario("C") { scenarioPlainCreationStillWorksAfterFailedExclusiveCreation(willClose) }
    } finally {
        try {
            willClose.close()
        } catch (error: Throwable) {
            verify("the close-notification observation closes", false, error.toString())
        }
    }
    println(if (failures == 0) "RESULT ok" else "RESULT $failures failure(s)")
    System.out.flush()
    exitProcess(if (failures == 0) 0 else 1)
}

private fun runScenario(name: String, block: () -> Unit) {
    try {
        block()
    } catch (error: Throwable) {
        verify("scenario $name completes without throwing", false, "${error::class.qualifiedName}: ${error.message}")
        error.printStackTrace()
    }
}

private fun scenarioThrowingCloseAggregatesEntryAndClose(willClose: WillCloseCounter) {
    val harness = CreateHarness()
    val windowLease = CleanupWindowLease(harness.events, restoreResults = listOf(restored()))
    harness.queueWindowLease(windowLease)
    val recoveryLease = CleanupDisplayLease(DISPLAY_ID, harness.events)
    // Rollback release stays unconfirmed, the close-time release fails and transfers the lease to
    // the registry, and the registry's final cleanup is the one that confirms the release.
    recoveryLease.queueRelease(capturedRelease("rollback release busy"))
    recoveryLease.queueRelease(capturedRelease("close release busy"))
    recoveryLease.queueRelease(released())
    harness.queueFailedAfterCapture(recoveryLease, "mode rejected")

    val id = WindowId(0xA001L)
    val lockUsedByCreate = harness.pointerLocks.forWindow(id)
    val willCloseBefore = willClose.count

    val result = harness.create(id, FullscreenMode.Exclusive())

    // Capture the close evidence before any cleanup, so a Success regression cannot mask it.
    val lockAfterCreate = harness.pointerLocks.forWindow(id)
    val lockClosedAfterCreate = lockUsedByCreate.closed
    closeIfCreated(result)
    harness.pointerLocks.close()

    val failure = result as? RequestResult.Failure
    verify("A create never returns Success when exclusive entry fails after mutation", failure != null, result.toString())
    val error = failure?.error
    verify("A the failure is Platform(0)", error is RequestError.Platform && error.code == 0L, error.toString())
    val message = (error as? RequestError.Platform)?.message.orEmpty()
    verify(
        "A the Platform message aggregates entry and close exactly",
        message == "SetTargetMode: mode rejected; display terminal after cleanup: Captured(modeIdentity=7); " +
            "ReleaseCapture: rollback release busy; exclusive creation cleanup: " +
            "exclusive fullscreen cleanup failed: ReleaseCapture: close release busy",
        message,
    )
    verify(
        "A the mutation order is exact",
        harness.events == listOf(
            "openWindow",
            "openDisplay:42:7",
            "restoreWindow",
            "releaseDisplay:42",
            "closeWindow",
            "releaseDisplay:42",
        ),
        harness.events.toString(),
    )
    verify("A resolution ran exactly once before mutation", harness.resolver.requests.size == 1, harness.resolver.requests.toString())
    verify(
        "A the display open was attempted exactly once",
        harness.displayFactory.requests == listOf(DISPLAY_ID to MODE_IDENTITY),
        harness.displayFactory.requests.toString(),
    )
    verify("A the window lease was restored exactly once", windowLease.restoreCount == 1, windowLease.restoreCount.toString())
    verify("A the window lease was terminally closed exactly once", windowLease.closeCount == 1, windowLease.closeCount.toString())
    verify("A present was never attempted", windowLease.presentCount == 0, windowLease.presentCount.toString())
    verify(
        "A the recovery lease was released exactly once by each owner",
        recoveryLease.releaseCount == 2,
        recoveryLease.releaseCount.toString(),
    )
    verify(
        "A the unconfirmed lease was transferred to the registry exactly once",
        harness.recoveries.pendingCount == 1,
        harness.recoveries.pendingCount.toString(),
    )
    verify(
        "A the created native window posted exactly one close notification",
        willClose.count - willCloseBefore == 1,
        "delta=${willClose.count - willCloseBefore}",
    )
    verify(
        "A the window close ran the pointer-lock teardown exactly once",
        lockAfterCreate !== lockUsedByCreate && lockClosedAfterCreate,
        "sameInstance=${lockAfterCreate === lockUsedByCreate} closed=$lockClosedAfterCreate",
    )

    // Ownership transfer proof: the registry holds the very same lease instance, and its final
    // cleanup is what confirms the release.
    val report = harness.recoveries.close()
    verify(
        "A the registry releases the very same recovery lease",
        recoveryLease.releaseCount == 3,
        recoveryLease.releaseCount.toString(),
    )
    verify(
        "A the registry final cleanup drains the lease",
        report.pendingCount == 0 && report.failures.isEmpty() && harness.recoveries.pendingCount == 0,
        report.toString(),
    )
}

private fun scenarioCleanCloseReturnsTheEntryFailureUnchanged(willClose: WillCloseCounter) {
    val harness = CreateHarness()
    val windowLease = CleanupWindowLease(harness.events, restoreResults = listOf(restored()))
    harness.queueWindowLease(windowLease)
    val recoveryLease = CleanupDisplayLease(DISPLAY_ID, harness.events)
    // The rollback release stays unconfirmed, but the close-time release confirms it, so the close
    // is clean, nothing is transferred, and create must return the entry failure unchanged.
    recoveryLease.queueRelease(capturedRelease("rollback release busy"))
    recoveryLease.queueRelease(released())
    harness.queueFailedAfterCapture(recoveryLease, "mode rejected")

    val id = WindowId(0xA002L)
    val lockUsedByCreate = harness.pointerLocks.forWindow(id)
    val willCloseBefore = willClose.count

    val result = harness.create(id, FullscreenMode.Exclusive())

    val lockAfterCreate = harness.pointerLocks.forWindow(id)
    val lockClosedAfterCreate = lockUsedByCreate.closed
    closeIfCreated(result)
    harness.pointerLocks.close()

    val failure = result as? RequestResult.Failure
    verify("B create never returns Success when exclusive entry fails after mutation", failure != null, result.toString())
    val error = failure?.error
    verify("B the failure is Platform(0)", error is RequestError.Platform && error.code == 0L, error.toString())
    val message = (error as? RequestError.Platform)?.message.orEmpty()
    verify(
        "B a clean close returns the entry failure unchanged",
        message == "SetTargetMode: mode rejected; display terminal after cleanup: Captured(modeIdentity=7); " +
            "ReleaseCapture: rollback release busy",
        message,
    )
    verify("B no close aggregation appears in the message", "exclusive creation cleanup" !in message, message)
    verify(
        "B the mutation order is exact",
        harness.events == listOf(
            "openWindow",
            "openDisplay:42:7",
            "restoreWindow",
            "releaseDisplay:42",
            "closeWindow",
            "releaseDisplay:42",
        ),
        harness.events.toString(),
    )
    verify("B the window lease was terminally closed exactly once", windowLease.closeCount == 1, windowLease.closeCount.toString())
    verify(
        "B the close-time release confirmed the lease exactly once",
        recoveryLease.releaseCount == 2,
        recoveryLease.releaseCount.toString(),
    )
    verify(
        "B no lease was transferred to the registry",
        harness.recoveries.pendingCount == 0,
        harness.recoveries.pendingCount.toString(),
    )
    verify(
        "B the created native window posted exactly one close notification",
        willClose.count - willCloseBefore == 1,
        "delta=${willClose.count - willCloseBefore}",
    )
    verify(
        "B the window close ran the pointer-lock teardown exactly once",
        lockAfterCreate !== lockUsedByCreate && lockClosedAfterCreate,
        "sameInstance=${lockAfterCreate === lockUsedByCreate} closed=$lockClosedAfterCreate",
    )

    val report = harness.recoveries.close()
    verify(
        "B the registry stays empty",
        report.pendingCount == 0 && report.failures.isEmpty() && recoveryLease.releaseCount == 2,
        report.toString(),
    )
}

private fun scenarioPlainCreationStillWorksAfterFailedExclusiveCreation(willClose: WillCloseCounter) {
    val harness = CreateHarness()
    val id = WindowId(0xA003L)
    val willCloseBefore = willClose.count

    val result = harness.create(id, null)
    val created = (result as? RequestResult.Success)?.value
    verify(
        "C a plain window still creates after the failed exclusive creations",
        created != null,
        result.toString(),
    )
    var closeFailure: Throwable? = null
    if (created != null) {
        try {
            created.close()
        } catch (error: Throwable) {
            closeFailure = error
        }
    }
    verify("C the plain window closes cleanly", closeFailure == null, closeFailure.toString())
    verify(
        "C the plain window posted exactly one close notification",
        willClose.count - willCloseBefore == 1,
        "delta=${willClose.count - willCloseBefore}",
    )
    harness.pointerLocks.close()
}

/** Closes the window a Success regression would return, so the driver still cleans up completely. */
private fun closeIfCreated(result: RequestResult<AppKitWindow>) {
    if (result is RequestResult.Success) {
        try {
            result.value.close()
        } catch (_: Throwable) {
            // The scenario already reported the unexpected Success; cleanup must not mask it.
        }
    }
}

/** Counts every native `NSWindowWillCloseNotification` the process posts. */
private class WillCloseCounter : AutoCloseable {
    var count: Int = 0
        private set

    private val center = NSNotificationCenter(NSNotificationCenter.defaultCenter())
    private val observation = center.observe(name = NSWindowWillCloseNotification) { count++ }

    override fun close() {
        observation.close()
    }
}

/** Wires the fakes into one creation attempt; each scenario queues exactly the results it expects. */
private class CreateHarness {
    val events = mutableListOf<String>()
    val clock = mutableListOf(0L)
    val recoveries = AppKitExclusiveRecoveryRegistry { clock.single() }
    val resolver = CleanupResolver()
    val windowFactory = CleanupWindowLeaseFactory(events)
    val displayFactory = CleanupDisplayLeaseFactory(events)
    val services = AppKitExclusiveServices(
        targets = resolver,
        windowLeases = windowFactory,
        displayLeases = displayFactory,
        recoveries = recoveries,
        isMacOs26OrLater = { true },
    )
    val pointerLocks = AppKitPointerLockManager()

    fun queueWindowLease(lease: CleanupWindowLease) {
        windowFactory.queue(ExclusiveWindowPresentationOpenResult.Opened(lease))
    }

    fun queueFailedAfterCapture(recovery: CleanupDisplayLease, failureMessage: String) {
        displayFactory.queue(
            failedAfterCapture(
                terminal = ExclusiveDisplayTerminal.Captured(MODE_IDENTITY),
                cleanup = ExclusiveDisplayReleaseResult(
                    ExclusiveDisplayTerminal.Captured(MODE_IDENTITY),
                    emptyList(),
                ),
                recovery = recovery,
                failure = ExclusiveDisplayNativeFailure(
                    ExclusiveDisplayNativeOperation.SetTargetMode,
                    failureMessage,
                ),
            ),
        )
    }

    fun create(id: WindowId, fullscreen: FullscreenMode?): RequestResult<AppKitWindow> =
        AppKitWindow.create(
            id = id,
            attributes = WindowAttributes(
                title = "exclusive create cleanup",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                fullscreen = fullscreen,
            ),
            pointerLocks = pointerLocks,
            exclusiveServices = services,
        )
}

private class CleanupResolver : AppKitExclusiveTargetResolver {
    val requests = mutableListOf<Pair<Long, FullscreenMode.Exclusive>>()

    override fun resolve(
        screen: MemorySegment,
        request: FullscreenMode.Exclusive,
    ): RequestResult<AppKitExclusiveTarget> {
        requests += screen.address() to request
        return RequestResult.Success(AppKitExclusiveTarget(DISPLAY_ID, MODE_IDENTITY))
    }
}

private class CleanupWindowLeaseFactory(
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

private class CleanupDisplayLeaseFactory(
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
 * test, so an unexpected extra call must be loud.
 */
private class CleanupWindowLease(
    private val events: MutableList<String>,
    restoreResults: List<ExclusiveWindowPresentationRestoreResult>,
    private val closeResult: ExclusiveWindowPresentationCloseResult = terminatedClose(),
) : ExclusiveWindowPresentationLease {
    private val restoreResults = ArrayDeque(restoreResults)

    var presentCount: Int = 0
        private set

    var restoreCount: Int = 0
        private set

    var closeCount: Int = 0
        private set

    override fun present(displayId: Int): ExclusiveWindowPresentationResult {
        presentCount++
        events += "present:$displayId"
        error("present must not be reached when the display open fails")
    }

    override fun readback(): ExclusiveWindowPresentationReadbackResult {
        error("readback must not be reached in these scenarios")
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

private class CleanupDisplayLease(
    override val displayId: Int,
    private val events: MutableList<String>,
) : ExclusiveDisplayLease {
    private val releaseResults = ArrayDeque<ExclusiveDisplayReleaseResult>()

    var releaseCount: Int = 0
        private set

    fun queueRelease(result: ExclusiveDisplayReleaseResult) {
        releaseResults += result
    }

    override fun readback(): ExclusiveDisplayReadback {
        error("readback must not be reached in these scenarios")
    }

    override fun release(): ExclusiveDisplayReleaseResult {
        releaseCount++
        events += "releaseDisplay:$displayId"
        return releaseResults.removeFirstOrNull() ?: error("no queued release result for display $displayId")
    }
}

private fun restored(): ExclusiveWindowPresentationRestoreResult.Restored =
    ExclusiveWindowPresentationRestoreResult.Restored(
        ExclusiveWindowPresentationReadback(
            styleMask = 15L,
            frame = CGDisplayBoundsSnapshot(x = 100.0, y = 100.0, width = 800.0, height = 600.0),
            displayId = DISPLAY_ID,
            level = 0L,
        ),
    )

private fun terminatedClose(): ExclusiveWindowPresentationCloseResult.Terminated =
    ExclusiveWindowPresentationCloseResult.Terminated(
        ExclusiveWindowPresentationTerminalRestoration.NotRequired,
        emptyList(),
    )

private fun released(): ExclusiveDisplayReleaseResult =
    ExclusiveDisplayReleaseResult(ExclusiveDisplayTerminal.Released(null), emptyList())

private fun capturedRelease(message: String): ExclusiveDisplayReleaseResult =
    ExclusiveDisplayReleaseResult(
        ExclusiveDisplayTerminal.Captured(MODE_IDENTITY),
        listOf(ExclusiveDisplayNativeFailure(ExclusiveDisplayNativeOperation.ReleaseCapture, message)),
    )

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

private const val DISPLAY_ID: Int = 42
private const val MODE_IDENTITY: Long = 7L
