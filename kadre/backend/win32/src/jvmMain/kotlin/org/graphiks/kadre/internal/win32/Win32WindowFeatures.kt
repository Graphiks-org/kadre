package org.graphiks.kadre.internal.win32

import org.graphiks.kadre.surface.BinaryImage
import org.graphiks.kadre.surface.ImageFormat
import org.graphiks.kffi.win32.generated.IsWindow
import org.graphiks.kffi.win32.managed.Win32OwnedImage
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import java.lang.foreign.MemorySegment

/** UI-owned icon handles. Icon storage outlives the HWND until closed. */
internal class Win32WindowFeatures(
    private val hwnd: Long,
) : AutoCloseable {
    private data class Icon(val native: Win32OwnedImage, val image: BinaryImage)
    private val icons = mutableMapOf<Long, Icon>()

    fun icon(): BinaryImage? {
        val handle = Win32WindowOperations.readIcon(hwnd)
        return if (handle == 0L) null else checkNotNull(icons[handle]) { "unowned native icon readback" }.image
    }

    fun setIcon(image: BinaryImage?) {
        val next = image?.let { value ->
            val size = checkNotNull(value.pixelSize)
            require(value.format == ImageFormat.Rgba8)
            Icon(Win32OwnedImage.icon(size.width, size.height, value.bytes), value).also { icons[it.native.handle] = it }
        }
        try { Win32WindowOperations.setIcon(hwnd, next?.native?.handle ?: 0L) }
        finally {
            // A reentrant destroy or a failed second WM_SETICON must not free a still-installed icon.
            val installed = if (IsWindow(MemorySegment.ofAddress(hwnd)) != 0) Win32WindowOperations.iconSlots(hwnd) else emptySet()
            icons.keys.toList().filter { it !in installed }.forEach { icons.remove(it)?.native?.close() }
        }
    }

    fun beforeDestroy() {
        if (IsWindow(MemorySegment.ofAddress(hwnd)) != 0) Win32WindowOperations.requestAttention(hwnd, 0)
    }

    override fun close() {
        icons.values.forEach { it.native.close() }
        icons.clear()
    }
}
