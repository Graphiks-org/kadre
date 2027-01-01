package org.graphiks.kadre.win32

import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.graphiks.kffi.win32.managed.Win32DisplayModeFailure
import org.graphiks.kffi.win32.managed.Win32DisplayModeLease
import org.graphiks.kffi.win32.managed.Win32DisplayModeLeaseOpenResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeOperation
import org.graphiks.kffi.win32.managed.Win32DisplayModeReadback
import org.graphiks.kffi.win32.managed.Win32DisplayModeReleaseResult
import org.graphiks.kffi.win32.managed.Win32DisplayModeTerminal
import org.graphiks.kffi.win32.managed.Win32DisplayModeValue

internal fun exclusiveMode(
    key: Long,
    width: Int = 1920,
    height: Int = 1080,
    hz: Int = 60,
    bits: Int = 32,
): Win32NativeVideoMode = Win32NativeVideoMode(
    key = key,
    width = width,
    height = height,
    hz = hz,
    bits = bits,
)

internal fun exclusiveSample(
    monitor: Long = 42L,
    identity: String? = "exclusive-display-$monitor",
    deviceName: String? = "DISPLAY$monitor",
    left: Int = 0,
    top: Int = 0,
    width: Int = 1920,
    height: Int = 1080,
    modes: List<Win32NativeVideoMode>,
    current: Win32NativeVideoMode?,
): Win32DisplaySample = Win32DisplaySample(
    monitor = monitor,
    identity = identity,
    deviceName = deviceName,
    primary = true,
    left = left,
    top = top,
    right = left + width,
    bottom = top + height,
    sizePx = PhysicalSize(width, height),
    scale = ScaleFactor.ONE,
    modes = modes,
    current = current,
)

internal fun exclusiveTarget(
    sample: Win32DisplaySample,
    mode: Win32NativeVideoMode,
): Win32ExclusiveTarget = Win32ExclusiveTarget(
    monitor = sample.monitor,
    deviceName = checkNotNull(sample.deviceName),
    mode = mode,
    bounds = sample.bounds(),
)

internal fun exclusiveKffiMode(mode: Win32NativeVideoMode): Win32DisplayModeValue =
    Win32DisplayModeValue(
        key = mode.key,
        width = mode.width,
        height = mode.height,
        hz = mode.hz,
        bits = mode.bits,
    )

internal fun exclusiveFailure(
    operation: Win32DisplayModeOperation = Win32DisplayModeOperation.Readback,
    code: Int = 5,
    message: String = "boom",
): Win32DisplayModeFailure = Win32DisplayModeFailure(operation, code, message)

internal fun assertInvalidResult(result: RequestResult<*>): RequestError.Invalid {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Invalid, result.toString())
    return error
}

internal fun assertUnsupportedResult(result: RequestResult<*>) {
    assertTrue(result is RequestResult.Failure, result.toString())
    assertTrue(result.error is RequestError.Unsupported, result.toString())
}

internal fun assertPlatformResult(
    result: RequestResult<*>,
    code: Long,
): RequestError.Platform {
    assertTrue(result is RequestResult.Failure, result.toString())
    val error = result.error
    assertTrue(error is RequestError.Platform, result.toString())
    assertEquals(code, error.code)
    return error
}

/**
 * KFFI keeps this constructor internal so only its factory creates the result in production. The
 * bytecode constructor remains available to deterministic cross-module fakes, and its init block
 * still validates the terminal/recovery invariant on every construction.
 */
internal fun failedAfterApply(
    terminal: Win32DisplayModeTerminal,
    cleanup: Win32DisplayModeReleaseResult,
    recovery: Win32DisplayModeLease?,
    failure: Win32DisplayModeFailure,
): Win32DisplayModeLeaseOpenResult.FailedAfterApply =
    Win32DisplayModeLeaseOpenResult.FailedAfterApply::class.java
        .getDeclaredConstructor(
            Win32DisplayModeTerminal::class.java,
            Win32DisplayModeReleaseResult::class.java,
            Win32DisplayModeLease::class.java,
            Win32DisplayModeFailure::class.java,
        )
        .newInstance(terminal, cleanup, recovery, failure)
        as Win32DisplayModeLeaseOpenResult.FailedAfterApply

internal class FakeExclusiveLease(
    target: Win32ExclusiveTarget,
) : Win32DisplayModeLease {
    override val deviceName: String = target.deviceName
    override val initial: Win32DisplayModeValue = exclusiveKffiMode(
        exclusiveMode(key = -1L, width = 1920, height = 1080),
    )
    override val target: Win32DisplayModeValue = exclusiveKffiMode(target.mode)

    var readbackTerminal: Win32DisplayModeTerminal =
        Win32DisplayModeTerminal.Applied(target.mode.key)
    var releaseResult: Win32DisplayModeReleaseResult = Win32DisplayModeReleaseResult(
        Win32DisplayModeTerminal.Restored(initial.key),
        emptyList(),
    )
    var readbackFailure: RuntimeException? = null
    var releaseFailure: RuntimeException? = null
    var readbackCalls: Int = 0
        private set
    var releaseCalls: Int = 0
        private set

    override fun readback(): Win32DisplayModeReadback {
        readbackCalls++
        readbackFailure?.let { throw it }
        return Win32DisplayModeReadback(readbackTerminal)
    }

    override fun release(): Win32DisplayModeReleaseResult {
        releaseCalls++
        releaseFailure?.let { throw it }
        return releaseResult
    }
}
