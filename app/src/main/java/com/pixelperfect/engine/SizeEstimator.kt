package com.pixelperfect.engine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Rough output-size prediction shown before processing starts. Pure maths, no decoding: it multiplies the output
 * pixel count by a typical bits-per-pixel figure for the chosen mode/format. Real files vary with image detail
 * (noisy photos are bigger, smooth ones smaller), so the UI must always say "about".
 */
object SizeEstimator {
    /** Typical JPEG bits per pixel at each mode's quality floor for ordinary photos. */
    private fun jpegBpp(mode: CompressionMode, qualityFloor: Int): Double {
        val base = when (mode) { CompressionMode.MAXIMUM -> 1.1; CompressionMode.BALANCED -> 1.6; CompressionMode.HIGH -> 2.3 }
        // Instagram keeps quality >= 92, which costs roughly 3.3 bpp
        return if (qualityFloor >= ProcessOptions.INSTAGRAM_MIN_QUALITY) max(base, 3.3) else base
    }

    private fun formatFactor(f: OutputFormat) = when (f) {
        OutputFormat.JPEG -> 1.0
        OutputFormat.WEBP -> 0.7
        OutputFormat.HEIC -> 0.55
        OutputFormat.AUTO -> 0.75
    }

    /** Output size in pixels after the preset's resize (never enlarges). [w]/[h] are the cropped, upright dimensions. */
    fun outputDims(w: Int, h: Int, o: ProcessOptions): Pair<Int, Int> {
        val limit = o.maxDimension ?: return w to h
        val side = if (o.limitByWidth) w else max(w, h)
        if (side <= limit || side <= 0) return w to h
        val s = limit.toDouble() / side
        return max(1, (w * s).roundToInt()) to max(1, (h * s).roundToInt())
    }

    /** Estimated bytes for one image. Never above the source size (the app flags results that would be larger). */
    fun estimate(w: Int, h: Int, srcBytes: Long, o: ProcessOptions): Long {
        if (w <= 0 || h <= 0) return srcBytes
        val (ow, oh) = outputDims(w, h, o)
        val bits = ow.toDouble() * oh * jpegBpp(o.mode, o.qualityFloor) * formatFactor(o.format)
        var bytes = (bits / 8.0).toLong()
        o.targetBytes?.let { bytes = min(bytes, it) }
        return if (srcBytes > 0) min(bytes, srcBytes) else bytes
    }
}
