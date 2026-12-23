@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.math.roundToInt
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.VideoMode
import org.graphiks.kffi.objc.NSOperatingSystemVersion
import org.graphiks.kffi.objc.NSProcessInfo
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.appkit.AppKitDisplayServices
import org.graphiks.kffi.objc.appkit.CGDisplayModeSnapshot
import org.graphiks.kffi.objc.appkit.OwnedCGDisplayMode

/** Pointer-free display-mode data owned by kadre, including the native identity for later use. */
internal data class AppKitDisplayMode(
    val identity: Long,
    val size: PhysicalSize,
    val refreshRateHz: Double?,
    val ioFlags: Long,
)

internal fun appKitDisplayMode(
    identity: Long,
    pixelWidth: Long,
    pixelHeight: Long,
    refreshRateHz: Double?,
    ioFlags: Long,
): AppKitDisplayMode = AppKitDisplayMode(
    identity = identity,
    size = PhysicalSize(Math.toIntExact(pixelWidth), Math.toIntExact(pixelHeight)),
    refreshRateHz = refreshRateHz,
    ioFlags = ioFlags,
)

internal fun CGDisplayModeSnapshot.toAppKitDisplayMode(): AppKitDisplayMode = appKitDisplayMode(
    identity = modeIdentity,
    pixelWidth = pixelWidth,
    pixelHeight = pixelHeight,
    refreshRateHz = refreshRateHz,
    ioFlags = ioFlags,
)

internal fun AppKitDisplayMode.toVideoMode(): VideoMode = VideoMode(
    size = size,
    refreshRateMilliHertz = refreshRateHz?.let { (it * 1000.0).roundToInt() } ?: 0,
)

/** A borrowed native mode whose owner stays open until [close]. */
internal interface AppKitDisplayModeLease : AutoCloseable {
    val mode: AppKitDisplayMode
}

internal interface AppKitDisplayModeSource {
    fun allModes(displayId: Int): List<AppKitDisplayMode>

    fun currentMode(displayId: Int): AppKitDisplayModeLease
}

/** Copies CoreGraphics values into kadre-owned data and balances the current-mode CF owner. */
internal object AppKitCoreGraphicsDisplayModeSource : AppKitDisplayModeSource {
    override fun allModes(displayId: Int): List<AppKitDisplayMode> =
        AppKitDisplayServices.allModes(displayId).map { it.toAppKitDisplayMode() }

    override fun currentMode(displayId: Int): AppKitDisplayModeLease =
        CoreGraphicsDisplayModeLease(AppKitDisplayServices.currentMode(displayId))
}

private class CoreGraphicsDisplayModeLease(
    private val owned: OwnedCGDisplayMode,
) : AppKitDisplayModeLease {
    // Convert on access, inside the caller's use block: a conversion failure still closes [owned].
    override val mode: AppKitDisplayMode
        get() = appKitDisplayMode(
            identity = owned.modeIdentity,
            pixelWidth = owned.pixelWidth,
            pixelHeight = owned.pixelHeight,
            refreshRateHz = owned.refreshRateHz,
            ioFlags = owned.ioFlags,
        )

    override fun close() = owned.close()
}

/** The display-ID selector is available only on macOS 26; availability annotations are not a runtime gate. */
internal fun appKitIsMacOs26OrLater(): Boolean = autoreleasePool {
    NSProcessInfo(NSProcessInfo.processInfo()).isOperatingSystemAtLeastVersion(
        NSOperatingSystemVersion(26L, 0L, 0L),
    )
}
