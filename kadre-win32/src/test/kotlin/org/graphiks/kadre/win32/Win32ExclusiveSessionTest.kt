package org.graphiks.kadre.win32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeLeaseOpenResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeOperation
import org.graphiks.kffi.win32.managed.Win32DisplayModeReleaseResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal

class Win32ExclusiveSessionTest {
    @Test
    fun enterCertifiesLeaseRepeatUsesReadbackAndExitReleases() {
        val harness = SessionHarness()

        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
        assertTrue(harness.session.isActive)
        assertEquals(listOf(harness.target), harness.requests)
        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
        assertEquals(1, harness.requests.size)
        assertEquals(2, harness.lease.readbackCalls)
        assertTrue(harness.session.exit() is RequestResult.Success)
        assertEquals(1, harness.lease.releaseCalls)
        assertTrue(!harness.session.isActive && !harness.session.isRecovery)
    }

    @Test
    fun differentTargetWhileActiveIsInvalidWithoutAnotherOpen() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())
        harness.resolveResult = RequestResult.Success(testTarget(key = 8L))

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        assertInvalidResult(result)
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun activeDivergenceIsPlatformWithoutBlindRelease() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())
        harness.lease.readbackTerminal = Win32DisplayModeTerminal.Unknown

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        assertPlatformResult(result, 0L)
        assertEquals(0, harness.lease.releaseCalls)
        assertTrue(harness.session.exit() is RequestResult.Success)
    }

    @Test
    fun failedBeforeApplyMapsNativeCodeAndAllowsRetry() {
        val harness = SessionHarness()
        harness.openResult = Win32DisplayModeLeaseOpenResult.FailedBeforeApply(
            exclusiveFailure(Win32DisplayModeOperation.ApplyTargetMode, 87, "refused"),
        )

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        assertPlatformResult(result, 87L)
        assertTrue(!harness.session.isRecovery)
        harness.openResult = Win32DisplayModeLeaseOpenResult.Opened(harness.lease)
        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
        assertEquals(2, harness.requests.size)
    }

    @Test
    fun failedAfterApplyWithoutRecoveryLeavesCleanState() {
        val harness = SessionHarness()
        val cleanup = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.lease.initial.key),
            emptyList(),
        )
        harness.openResult = failedAfterApply(
            terminal = cleanup.terminal,
            cleanup = cleanup,
            recovery = null,
            failure = exclusiveFailure(Win32DisplayModeOperation.ApplyTargetMode, 9, "apply"),
        )

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        assertPlatformResult(result, 9L)
        assertTrue(!harness.session.isRecovery)
        harness.openResult = Win32DisplayModeLeaseOpenResult.Opened(harness.lease)
        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
    }

    @Test
    fun failedAfterApplyRecoveryBlocksEntryUntilCleanupSucceeds() {
        val harness = SessionHarness()
        val cleanup = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            listOf(exclusiveFailure(message = "cleanup")),
        )
        harness.openResult = failedAfterApply(
            terminal = cleanup.terminal,
            cleanup = cleanup,
            recovery = harness.lease,
            failure = exclusiveFailure(Win32DisplayModeOperation.ApplyTargetMode, 9, "apply"),
        )
        assertPlatformResult(harness.session.enter(null, FullscreenMode.Exclusive()), 9L)
        assertTrue(harness.session.isRecovery)
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val blocked = harness.session.enter(null, FullscreenMode.Exclusive())

        assertPlatformResult(blocked, 0L)
        assertEquals(1, harness.requests.size)
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.lease.initial.key),
            emptyList(),
        )
        harness.openResult = Win32DisplayModeLeaseOpenResult.Opened(harness.lease)
        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
        assertEquals(2, harness.requests.size)
    }

    @Test
    fun exitRetainsUnconfirmedLeaseAndRetries() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Applied(harness.target.mode.key),
            emptyList(),
        )

        val failed = harness.session.exit()

        assertPlatformResult(failed, 0L)
        assertTrue(harness.session.isRecovery)
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.lease.initial.key),
            emptyList(),
        )
        assertTrue(harness.session.exit() is RequestResult.Success)
        assertEquals(2, harness.lease.releaseCalls)
        assertTrue(!harness.session.isRecovery)
    }

    @Test
    fun restoredWithFailuresClearsStateButReturnsPlatform() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.lease.initial.key),
            listOf(exclusiveFailure(Win32DisplayModeOperation.RestoreInitialMode, 5, "late")),
        )

        val result = harness.session.exit()

        assertPlatformResult(result, 5L)
        assertTrue(!harness.session.isActive && !harness.session.isRecovery)
    }

    @Test
    fun closeTransfersUnconfirmedLeaseAndIsIdempotent() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Unknown,
            emptyList(),
        )

        val failures = harness.session.close()

        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("Unknown"), failures.single())
        assertEquals(1, harness.recoveries.pendingCount)
        assertTrue(harness.session.close().isEmpty())
        harness.lease.releaseResult = Win32DisplayModeReleaseResult(
            Win32DisplayModeTerminal.Restored(harness.lease.initial.key),
            emptyList(),
        )
        val report = harness.recoveries.retry()
        assertEquals(0, report.pendingCount)
        assertTrue(report.failures.isEmpty())
    }

    @Test
    fun closeWithCertifiedRestoreHasNoFailureOrRecovery() {
        val harness = SessionHarness()
        harness.session.enter(null, FullscreenMode.Exclusive())

        assertTrue(harness.session.close().isEmpty())
        assertEquals(0, harness.recoveries.pendingCount)
    }

    @Test
    fun resolverFailureNeverOpensLease() {
        val harness = SessionHarness()
        harness.resolveResult = RequestResult.Failure(RequestError.Invalid("bad request"))

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        assertInvalidResult(result)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun openedReadbackMismatchAttemptsCleanupBeforeRetry() {
        val harness = SessionHarness()
        harness.lease.readbackTerminal = Win32DisplayModeTerminal.Unknown

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        val error = assertPlatformResult(result, 0L)
        assertTrue(error.message.contains("not certified"), error.message)
        assertEquals(1, harness.lease.releaseCalls)
        assertTrue(!harness.session.isRecovery)
        harness.lease.readbackTerminal = Win32DisplayModeTerminal.Applied(harness.target.mode.key)
        assertTrue(harness.session.enter(null, FullscreenMode.Exclusive()) is RequestResult.Success)
    }

    @Test
    fun openedReadbackExceptionStillAttemptsCleanup() {
        val harness = SessionHarness()
        harness.lease.readbackFailure = IllegalStateException("read")

        val result = harness.session.enter(null, FullscreenMode.Exclusive())

        val error = assertPlatformResult(result, 0L)
        assertTrue(error.message.contains("read"), error.message)
        assertEquals(1, harness.lease.releaseCalls)
        assertTrue(!harness.session.isRecovery)
    }
}

private fun testTarget(key: Long = 7L): Win32ExclusiveTarget {
    val mode = exclusiveMode(key = key)
    val sample = exclusiveSample(modes = listOf(mode), current = mode)
    return exclusiveTarget(sample, mode)
}

private class SessionHarness(
    val target: Win32ExclusiveTarget = testTarget(),
    val lease: FakeExclusiveLease = FakeExclusiveLease(target),
) {
    var resolveResult: RequestResult<Win32ExclusiveTarget> = RequestResult.Success(target)
    var openResult: Win32DisplayModeLeaseOpenResult =
        Win32DisplayModeLeaseOpenResult.Opened(lease)
    val requests = mutableListOf<Win32ExclusiveTarget>()
    var nowNanos: Long = 0L
    val recoveries = Win32ExclusiveRecoveryRegistry { nowNanos }
    val session = Win32ExclusiveSession(
        resolver = Win32ExclusiveTargetResolver { _, _ -> resolveResult },
        leases = Win32ExclusiveLeaseFactory { target ->
            requests += target
            openResult
        },
        recoveries = recoveries,
    )
}
