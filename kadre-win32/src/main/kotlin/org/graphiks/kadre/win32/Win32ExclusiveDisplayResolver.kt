package org.graphiks.kadre.win32

import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.win32.managed.Win32WindowRect

/** One fresh native display and enumerated mode selected without changing display state. */
internal data class Win32ExclusiveTarget(
    val monitor: Long,
    val deviceName: String,
    val mode: Win32NativeVideoMode,
    /** Monitor rectangle sampled during resolution, before any display-mode mutation. */
    val bounds: Win32WindowRect,
) {
    /** Outer HWND bounds after the selected mode is applied, at the same monitor origin. */
    val presentationBounds: Win32WindowRect
        get() = bounds.copy(width = mode.width, height = mode.height)

    init {
        require(deviceName.isNotBlank()) { "an exclusive target requires a device name" }
    }
}

internal fun interface Win32ExclusiveTargetResolver {
    fun resolve(
        windowBounds: Win32WindowRect?,
        request: FullscreenMode.Exclusive,
    ): RequestResult<Win32ExclusiveTarget>
}

/**
 * Resolves one current monitor and one enumerated native mode using reads only.
 *
 * Public video modes omit their native identity. Zero matches and ambiguous matches are refused,
 * never resolved arbitrarily. A null mode must also resolve to one enumerated identity because the
 * current-settings key is not accepted by the display-mode lease.
 */
internal class Win32ExclusiveDisplayResolver(
    private val tracker: Win32DisplayTracker,
    private val readSamples: () -> List<Win32DisplaySample> = ::readWin32Displays,
) : Win32ExclusiveTargetResolver {
    override fun resolve(
        windowBounds: Win32WindowRect?,
        request: FullscreenMode.Exclusive,
    ): RequestResult<Win32ExclusiveTarget> = try {
        when (val selected = selectMonitor(windowBounds, request.monitor)) {
            is RequestResult.Failure -> selected
            is RequestResult.Success -> resolveDisplay(
                selected.value,
                request.mode,
                windowBounds.takeIf { request.monitor == null },
            )
        }
    } catch (failure: RuntimeException) {
        RequestResult.Failure(
            RequestError.Platform(0L, failure.message ?: failure.toString()),
        )
    }

    private fun selectMonitor(
        windowBounds: Win32WindowRect?,
        requested: Monitor?,
    ): RequestResult<Win32DisplaySample> {
        if (requested != null) {
            val current = tracker.currentSample(requested)
                ?: return RequestResult.Failure(
                    RequestError.Invalid("the monitor is not one of the current displays"),
                )
            return RequestResult.Success(current)
        }
        if (windowBounds == null) {
            return RequestResult.Failure(
                RequestError.Invalid("window monitor bounds are required when no monitor is requested"),
            )
        }
        val matches = tracker.currentSamples().filter { it.bounds() == windowBounds }
        if (matches.size != 1) {
            return RequestResult.Failure(
                RequestError.Invalid("the window bounds do not match exactly one current display"),
            )
        }
        return RequestResult.Success(matches.single())
    }

    private fun resolveDisplay(
        monitor: Win32DisplaySample,
        requestedMode: VideoMode?,
        requiredWindowBounds: Win32WindowRect?,
    ): RequestResult<Win32ExclusiveTarget> {
        val identity = monitor.identity ?: return RequestResult.Failure(
            RequestError.Invalid("the monitor has no canonical presence identity"),
        )
        val freshSamples = readSamples()
        if (requiredWindowBounds != null) {
            val boundsMatches = freshSamples.filter { it.bounds() == requiredWindowBounds }
            if (boundsMatches.size != 1 || boundsMatches.single().identity != identity) {
                return RequestResult.Failure(
                    RequestError.Invalid(
                        "the window bounds do not match exactly one fresh display " +
                            "for the selected presence",
                    ),
                )
            }
        }
        val identityMatches = freshSamples.filter { it.identity == identity }
        if (identityMatches.size != 1) {
            return RequestResult.Failure(
                RequestError.Invalid("the monitor changed or disappeared during resolution"),
            )
        }
        val display = identityMatches.single()
        if (display.deviceName != monitor.deviceName || display.bounds() != monitor.bounds()) {
            return RequestResult.Failure(
                RequestError.Invalid("the monitor changed or disappeared during resolution"),
            )
        }
        val device = display.deviceName
        if (device.isNullOrBlank()) {
            return RequestResult.Failure(
                RequestError.Unsupported("Win32 exclusive fullscreen requires a display device name"),
            )
        }
        val current = display.current
        val requested = requestedMode ?: run {
            if (current == null) {
                return RequestResult.Failure(
                    RequestError.Platform(0L, "the current mode is unavailable on $device"),
                )
            }
            current.toVideoMode()
        }
        val matches = display.modes.filter { it.toVideoMode() == requested }
        val identities = matches.map { it.key }.distinct()
        if (identities.isEmpty()) {
            return if (requestedMode == null) {
                RequestResult.Failure(
                    RequestError.Platform(
                        0L,
                        "the current mode $requested is absent from the enumerated modes on $device",
                    ),
                )
            } else {
                RequestResult.Failure(
                    RequestError.Invalid("no native mode matches $requested on $device"),
                )
            }
        }
        if (identities.size != 1 || matches.size != 1) {
            return RequestResult.Failure(
                RequestError.Invalid(
                    "the requested $requested is ambiguous on $device: " +
                        "${identities.size} native identities share it",
                ),
            )
        }
        if (tracker.currentSamples().none { it.identity == identity }) {
            return RequestResult.Failure(
                RequestError.Invalid("the monitor presence ended during resolution"),
            )
        }
        return RequestResult.Success(
            Win32ExclusiveTarget(
                monitor = display.monitor,
                deviceName = device,
                mode = matches.single(),
                bounds = display.bounds(),
            ),
        )
    }
}

internal fun Win32DisplaySample.bounds(): Win32WindowRect =
    Win32WindowRect(left, top, sizePx.width, sizePx.height)
