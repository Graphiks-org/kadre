package org.graphiks.kadre

import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * JVM-only companion to [GeometryTest], showing what the JUnit 5 platform buys over plain kotlin.test:
 * one named case per input instead of a loop, and a real timeout.
 *
 * The assertions are the same property the portable test states, applied to inputs a hand-written
 * loop would not think of: the conversion must never drift by more than half a pixel, whatever the
 * scale factor, because [LogicalSize.toPhysical] rounds to the nearest pixel.
 */
class ScaleConversionParameterizedTest {
    @ParameterizedTest(name = "1280x720 round-trips at scale {0}")
    @ValueSource(doubles = [1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0])
    @Timeout(value = 2, unit = TimeUnit.SECONDS)
    fun roundTripsAtEverySupportedScale(scale: Double) {
        val factor = ScaleFactor(scale)
        val logical = LogicalSize(1280.0, 720.0)

        val back = logical.toPhysical(factor).toLogical(factor)

        assertTrue(abs(back.width - logical.width) <= 0.5, "width drifted to ${back.width} at scale $scale")
        assertTrue(abs(back.height - logical.height) <= 0.5, "height drifted to ${back.height} at scale $scale")
    }

    @ParameterizedTest(name = "{0}x{1} at scale {2} stays within half a pixel")
    @CsvSource(
        "1001.0, 601.0, 1.5",
        "333.3, 777.7, 1.25",
        "1920.5, 1080.5, 1.75",
        "7.0, 3.0, 3.0",
    )
    @Timeout(value = 2, unit = TimeUnit.SECONDS)
    fun driftIsBoundedByHalfAPixel(width: Double, height: Double, scale: Double) {
        val factor = ScaleFactor(scale)
        val logical = LogicalSize(width, height)

        val back = logical.toPhysical(factor).toLogical(factor)

        // Rounding to the nearest physical pixel bounds the logical error by 0.5 / scale.
        val tolerance = 0.5 / scale + 1e-9
        assertTrue(abs(back.width - width) <= tolerance, "width ${back.width} vs $width at scale $scale")
        assertTrue(abs(back.height - height) <= tolerance, "height ${back.height} vs $height at scale $scale")
    }
}
