package org.graphiks.kadre

import kotlin.jvm.JvmInline
import kotlin.math.roundToInt

/**
 * Ratio between logical units and physical pixels of a window.
 *
 * Logical units are what layout and UI code use; physical pixels are what a GPU surface, a
 * rasterizer or a swapchain use. Every surface reports both, and this type is the only sanctioned
 * way to convert between them.
 */
@JvmInline
public value class ScaleFactor(public val value: Double) {
    init {
        require(value > 0.0) { "ScaleFactor must be strictly positive, was $value" }
    }

    public companion object {
        public val ONE: ScaleFactor = ScaleFactor(1.0)
    }
}

/** Size in physical pixels: the size a rendering surface must be created or resized to. */
public data class PhysicalSize(public val width: Int, public val height: Int) {
    init {
        require(width >= 0 && height >= 0) { "PhysicalSize must not be negative, was ${width}x$height" }
    }

    public fun toLogical(scale: ScaleFactor): LogicalSize =
        LogicalSize(width / scale.value, height / scale.value)
}

/** Size in logical units: the size user interface code should lay out against. */
public data class LogicalSize(public val width: Double, public val height: Double) {
    init {
        require(width >= 0.0 && height >= 0.0) { "LogicalSize must not be negative, was ${width}x$height" }
    }

    public fun toPhysical(scale: ScaleFactor): PhysicalSize =
        PhysicalSize((width * scale.value).roundToInt(), (height * scale.value).roundToInt())
}

/** Position in physical pixels, relative to the top-left of a surface or of a display. */
public data class PhysicalPosition(public val x: Int, public val y: Int)

/**
 * Position in logical units, relative to the top-left of the primary screen on desktop platforms.
 *
 * Other displays use the same global point space, with positive or negative coordinates. Backing
 * scale factors do not rescale this position.
 */
public data class LogicalPosition(public val x: Double, public val y: Double)

/**
 * Full bounds of a display in the global, primary-relative, top-left logical point space.
 *
 * The space is the one [LogicalPosition] uses: the primary display's top-left corner is the
 * origin, other displays keep positive or negative coordinates, and backing scale factors do
 * not rescale it. [size] is the exact logical size of the native sample, not a value derived
 * back from the rounded [PhysicalSize], which would lose fractional points at non-integer
 * scales.
 */
public data class LogicalBounds(
    public val origin: LogicalPosition,
    public val size: LogicalSize,
)

/**
 * Full bounds of a display in the global physical pixel space described by [Monitor.boundsPx]:
 * the primary display's top-left corner is the origin, x grows right, y grows down, and both
 * values are whole physical pixels. [size] carries the same rounded pixel values [Monitor.sizePx]
 * reports, so the two never disagree.
 */
public data class PhysicalBounds(
    public val origin: PhysicalPosition,
    public val size: PhysicalSize,
)

/**
 * System-owned margins that reduce the usable area of a surface: status bar, navigation bar,
 * display cutout, keyboard area.
 *
 * Only meaningful on platforms that report them; `ZERO` everywhere else, which is why the core
 * surface contract can carry it unconditionally.
 */
public data class Insets(
    public val left: Int = 0,
    public val top: Int = 0,
    public val right: Int = 0,
    public val bottom: Int = 0,
) {
    public companion object {
        public val ZERO: Insets = Insets()
    }
}
