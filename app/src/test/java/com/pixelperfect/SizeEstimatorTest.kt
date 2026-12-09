package com.pixelperfect

import com.pixelperfect.engine.*
import org.junit.Assert.*
import org.junit.Test

class SizeEstimatorTest {
    private fun opts(mode: CompressionMode, preset: ResizePreset = ResizePreset.FACEBOOK_X, format: OutputFormat = OutputFormat.JPEG) =
        ProcessOptions(preset = preset, mode = mode, format = format)

    @Test fun smallerModeIsSmaller() {
        val s = SizeEstimator.estimate(4000, 3000, 5_000_000, opts(CompressionMode.MAXIMUM))
        val b = SizeEstimator.estimate(4000, 3000, 5_000_000, opts(CompressionMode.BALANCED))
        val h = SizeEstimator.estimate(4000, 3000, 5_000_000, opts(CompressionMode.HIGH))
        assertTrue("$s < $b < $h", s < b && b < h)
    }

    @Test fun neverUpscalesAndNeverAboveSource() {
        assertEquals(800 to 600, SizeEstimator.outputDims(800, 600, opts(CompressionMode.HIGH)))
        assertEquals(2048 to 1536, SizeEstimator.outputDims(4000, 3000, opts(CompressionMode.HIGH)))
        assertTrue(SizeEstimator.estimate(4000, 3000, 100_000, opts(CompressionMode.HIGH, ResizePreset.ORIGINAL)) <= 100_000)
    }

    @Test fun instagramLimitsWidth() {
        assertEquals(1080 to 1440, SizeEstimator.outputDims(3000, 4000, opts(CompressionMode.HIGH, ResizePreset.INSTAGRAM)))
    }

    @Test fun targetSizeCapsEstimate() {
        val o = opts(CompressionMode.HIGH, ResizePreset.ORIGINAL).copy(targetBytes = 200_000)
        assertTrue(SizeEstimator.estimate(4000, 3000, 9_000_000, o) <= 200_000)
    }

    @Test fun webpSmallerThanJpeg() {
        val j = SizeEstimator.estimate(3000, 2000, 5_000_000, opts(CompressionMode.BALANCED))
        val w = SizeEstimator.estimate(3000, 2000, 5_000_000, opts(CompressionMode.BALANCED, format = OutputFormat.WEBP))
        assertTrue(w < j)
    }

    @Test fun namingRoundTrips() {
        val o = ProcessOptions(naming = NamePattern.DATE)
        assertEquals(NamePattern.DATE, ProcessOptions.fromJson(o.toJson()).naming)
        assertEquals(NamePattern.SUFFIX, ProcessOptions.fromJson("{}").naming)
    }
}
