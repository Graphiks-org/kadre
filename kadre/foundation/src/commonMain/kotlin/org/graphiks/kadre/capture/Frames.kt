package org.graphiks.kadre.capture

import org.graphiks.kadre.application.EventStamp
import org.graphiks.kadre.surface.PhysicalSize
import kotlin.time.Duration
import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

@ExperimentalKadreApi
public sealed interface PixelFormat {
    public data object Rgba8 : PixelFormat
    public data object Bgra8 : PixelFormat
    public data object Bgrx8 : PixelFormat
    public data object Nv12 : PixelFormat
    public data object I420 : PixelFormat

    public data class Opaque(public val code: String, public val planeCount: Int) : PixelFormat {
        init {
            require(code.isNotEmpty() && code.length <= 256 && code.all { it.code in 0x21..0x7e }) {
                "code must be a non-empty ASCII identifier of at most 256 code units"
            }
            require(planeCount > 0) { "planeCount must be positive" }
        }
    }
}

@ExperimentalKadreApi
public enum class AlphaMode { Opaque, Straight, Premultiplied, Unknown }
@ExperimentalKadreApi
public enum class ColorPrimaries { Bt601, Bt709, Bt2020, DisplayP3, Unknown }
@ExperimentalKadreApi
public enum class TransferFunction { Linear, Srgb, Bt1886, Pq, Hlg, Unknown }
@ExperimentalKadreApi
public enum class MatrixCoefficients { Identity, Bt601, Bt709, Bt2020NonConstant, Unknown }
@ExperimentalKadreApi
public enum class ColorRange { Full, Limited, Unknown }

@ExperimentalKadreApi
public class Chromaticity(x: Double, y: Double) {
    public val x: Double = canonicalChromaticity(x, "x")
    public val y: Double = canonicalChromaticity(y, "y")
    public operator fun component1(): Double = x
    public operator fun component2(): Double = y
    public fun copy(x: Double = this.x, y: Double = this.y): Chromaticity = Chromaticity(x, y)
    override fun equals(other: Any?): Boolean = other is Chromaticity && x == other.x && y == other.y
    override fun hashCode(): Int = 31 * x.hashCode() + y.hashCode()
    override fun toString(): String = "Chromaticity(x=$x, y=$y)"
}

@ExperimentalKadreApi
public data class MasteringDisplayMetadata private constructor(
    public val red: Chromaticity,
    public val green: Chromaticity,
    public val blue: Chromaticity,
    public val whitePoint: Chromaticity,
    public val minimumLuminanceNits: Double,
    public val maximumLuminanceNits: Double,
    private val canonicalized: Unit,
) {
    public constructor(
        red: Chromaticity,
        green: Chromaticity,
        blue: Chromaticity,
        whitePoint: Chromaticity,
        minimumLuminanceNits: Double,
        maximumLuminanceNits: Double,
    ) : this(
        red,
        green,
        blue,
        whitePoint,
        canonicalLuminance(minimumLuminanceNits, "minimumLuminanceNits"),
        canonicalLuminance(maximumLuminanceNits, "maximumLuminanceNits"),
        Unit,
    )

    init {
        require(maximumLuminanceNits > minimumLuminanceNits) { "mastering luminance range is invalid" }
    }

    public fun copy(
        red: Chromaticity = this.red,
        green: Chromaticity = this.green,
        blue: Chromaticity = this.blue,
        whitePoint: Chromaticity = this.whitePoint,
        minimumLuminanceNits: Double = this.minimumLuminanceNits,
        maximumLuminanceNits: Double = this.maximumLuminanceNits,
    ): MasteringDisplayMetadata = MasteringDisplayMetadata(
        red,
        green,
        blue,
        whitePoint,
        minimumLuminanceNits,
        maximumLuminanceNits,
    )

    override fun toString(): String =
        "MasteringDisplayMetadata(red=$red, green=$green, blue=$blue, whitePoint=$whitePoint, " +
            "minimumLuminanceNits=$minimumLuminanceNits, maximumLuminanceNits=$maximumLuminanceNits)"
}

@ExperimentalKadreApi
public sealed interface HdrMetadata {
    public data object None : HdrMetadata

    public data class Static private constructor(
        public val masteringDisplay: MasteringDisplayMetadata?,
        public val maximumContentLightLevelNits: Double?,
        public val maximumFrameAverageLightLevelNits: Double?,
        private val canonicalized: Unit,
    ) : HdrMetadata {
        public constructor(
            masteringDisplay: MasteringDisplayMetadata?,
            maximumContentLightLevelNits: Double?,
            maximumFrameAverageLightLevelNits: Double?,
        ) : this(
            masteringDisplay,
            canonicalOptionalLuminance(maximumContentLightLevelNits, "maximumContentLightLevelNits"),
            canonicalOptionalLuminance(
                maximumFrameAverageLightLevelNits,
                "maximumFrameAverageLightLevelNits",
            ),
            Unit,
        )

        init {
            require(
                masteringDisplay != null ||
                    maximumContentLightLevelNits != null ||
                    maximumFrameAverageLightLevelNits != null,
            ) { "static HDR metadata must contain at least one value" }
            require(
                maximumContentLightLevelNits == null ||
                    maximumFrameAverageLightLevelNits == null ||
                    maximumFrameAverageLightLevelNits <= maximumContentLightLevelNits,
            ) { "frame average light level must not exceed content light level" }
        }

        public fun copy(
            masteringDisplay: MasteringDisplayMetadata? = this.masteringDisplay,
            maximumContentLightLevelNits: Double? = this.maximumContentLightLevelNits,
            maximumFrameAverageLightLevelNits: Double? = this.maximumFrameAverageLightLevelNits,
        ): Static = Static(
            masteringDisplay,
            maximumContentLightLevelNits,
            maximumFrameAverageLightLevelNits,
        )

        override fun toString(): String =
            "Static(masteringDisplay=$masteringDisplay, " +
                "maximumContentLightLevelNits=$maximumContentLightLevelNits, " +
                "maximumFrameAverageLightLevelNits=$maximumFrameAverageLightLevelNits)"
    }

    public data object Unknown : HdrMetadata
}

@ExperimentalKadreApi
public data class ColorEncoding(
    public val primaries: ColorPrimaries,
    public val transfer: TransferFunction,
    public val matrix: MatrixCoefficients,
    public val range: ColorRange,
    public val hdr: HdrMetadata,
)

@ExperimentalKadreApi
public interface CaptureFrame : AutoCloseable {
    public val size: PhysicalSize
    public val format: PixelFormat
    public val planes: List<PixelPlaneLayout>
    public val configurationRevision: CaptureConfigurationRevision
    public val stamp: EventStamp
    public val sourceTimestamp: CaptureSourceInstant?
    public val duration: Duration?
    public val discontinuity: CaptureDiscontinuity?
    public val colorEncoding: ColorEncoding
    public val alphaMode: AlphaMode
    public val orientation: CaptureOrientation

    override fun close()
    public fun copyPlanes(): List<CopiedPixelPlane>
}

@ExperimentalKadreApi
public data class PixelPlaneLayout(
    public val width: Int,
    public val height: Int,
    public val rowStride: Int,
    public val pixelStride: Int,
    public val byteCount: Int,
    public val horizontalSubsampling: Int,
    public val verticalSubsampling: Int,
) {
    init {
        require(
            width > 0 &&
                height > 0 &&
                rowStride > 0 &&
                pixelStride > 0 &&
                byteCount > 0 &&
                horizontalSubsampling > 0 &&
                verticalSubsampling > 0,
        ) { "plane layout values must be positive" }
        val lastSampleEnd = (width.toLong() - 1L) * pixelStride + 1L
        val lastRowEnd = (height.toLong() - 1L) * rowStride + lastSampleEnd
        require(rowStride.toLong() >= lastSampleEnd) { "rowStride is too small" }
        require(byteCount.toLong() >= lastRowEnd) { "byteCount is too small" }
    }
}

@ExperimentalKadreApi
public class CopiedPixelPlane internal constructor(
    public val layout: PixelPlaneLayout,
    public val bytes: ByteArray,
) {
    init {
        require(bytes.size == layout.byteCount) { "bytes must match layout.byteCount" }
    }
}

private fun canonicalLuminance(value: Double, name: String): Double {
    require(value.isFinite() && value >= 0.0) { "$name must be finite and non-negative" }
    return if (value == 0.0) 0.0 else value
}

private fun canonicalOptionalLuminance(value: Double?, name: String): Double? {
    return value?.let { canonicalLuminance(it, name) }
}

private fun canonicalChromaticity(value: Double, name: String): Double {
    require(value.isFinite() && value in 0.0..1.0) { "$name must be in [0, 1]" }
    return if (value == 0.0) 0.0 else value
}
