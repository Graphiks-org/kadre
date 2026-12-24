package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.Monitor
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.VideoMode

/**
 * The native target of one exclusive-fullscreen request: the CoreGraphics display ID and the
 * native identity of the mode to set. Both are copied values; no native resource is held.
 */
internal data class AppKitExclusiveTarget(
    val displayId: Int,
    val modeIdentity: Long,
)

internal fun interface AppKitExclusiveTargetResolver {
    fun resolve(
        screen: MemorySegment,
        request: FullscreenMode.Exclusive,
    ): RequestResult<AppKitExclusiveTarget>
}

/**
 * Resolves a public [FullscreenMode.Exclusive] request to exactly one native target, without
 * changing any display state.
 *
 * A public [VideoMode] deliberately excludes the native identity and the I/O flags, so several
 * native modes can share one public value. Choosing among them arbitrarily would set a mode the
 * caller did not ask for, so a public value that maps to more than one native identity is refused
 * as ambiguous. Resolution only reads: it opens no exclusive lease and leaves the current mode
 * untouched.
 */
internal class AppKitExclusiveDisplayResolver(
    private val displays: AppKitDisplays,
    private val modeSource: AppKitDisplayModeSource = AppKitCoreGraphicsDisplayModeSource,
    private val readScreens: () -> List<ScreenReading> = AppKitScreens::read,
) : AppKitExclusiveTargetResolver {

    override fun resolve(
        screen: MemorySegment,
        request: FullscreenMode.Exclusive,
    ): RequestResult<AppKitExclusiveTarget> = try {
        when (val id = displayId(screen, request.monitor)) {
            is RequestResult.Failure -> id
            is RequestResult.Success -> when (val identity = modeIdentity(id.value, request.mode)) {
                is RequestResult.Failure -> identity
                is RequestResult.Success -> RequestResult.Success(
                    AppKitExclusiveTarget(displayId = id.value, modeIdentity = identity.value),
                )
            }
        }
    } catch (error: RuntimeException) {
        // The display may have been unplugged since the last sample, or CoreGraphics refused the
        // read; a native failure is reported, not thrown.
        RequestResult.Failure(RequestError.Platform(0L, error.message ?: error.toString()))
    }

    /** The display the request targets: the given monitor when there is one, else the window's screen. */
    private fun displayId(screen: MemorySegment, monitor: Monitor?): RequestResult<Int> {
        if (monitor != null) {
            // Identity comparison against a fresh sample: a stale or foreign handle never matches.
            val current = displays.currentMonitor(monitor)
                ?: return RequestResult.Failure(
                    RequestError.Invalid("the monitor is not one of the current displays"),
                )
            return current.displayId?.let { RequestResult.Success(it) }
                ?: RequestResult.Failure(RequestError.Unsupported(DISPLAY_ID_UNAVAILABLE))
        }
        if (screen == MemorySegment.NULL) {
            return RequestResult.Failure(
                RequestError.Platform(0L, "AppKit did not report a screen for the window"),
            )
        }
        val reading = readScreens().firstOrNull { it.address == screen.address() }
            ?: return RequestResult.Failure(
                RequestError.Invalid("the window's screen is not one of the current displays"),
            )
        return reading.displayId?.let { RequestResult.Success(it) }
            ?: RequestResult.Failure(RequestError.Unsupported(DISPLAY_ID_UNAVAILABLE))
    }

    /** The native identity of the requested mode, or of the current mode when none was requested. */
    private fun modeIdentity(displayId: Int, mode: VideoMode?): RequestResult<Long> {
        if (mode == null) {
            // Copy the identity out of the lease; use closes the native owner on every path.
            return RequestResult.Success(modeSource.currentMode(displayId).use { it.mode.identity })
        }
        val identities = modeSource.allModes(displayId)
            .groupBy { it.toVideoMode() }
            .getOrElse(mode) { emptyList() }
            .map { it.identity }
            .distinct()
        return when (identities.size) {
            0 -> RequestResult.Failure(
                RequestError.Invalid("no native mode matches the requested $mode on display $displayId"),
            )
            1 -> RequestResult.Success(identities.single())
            else -> RequestResult.Failure(
                RequestError.Invalid(
                    "the requested $mode is ambiguous on display $displayId:" +
                        " ${identities.size} native identities share it",
                ),
            )
        }
    }
}

private const val DISPLAY_ID_UNAVAILABLE: String =
    "AppKit exclusive fullscreen requires display IDs, available on macOS 26 and later"
