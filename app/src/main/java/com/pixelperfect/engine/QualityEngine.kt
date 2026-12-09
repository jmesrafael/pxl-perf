package com.pixelperfect.engine

import android.graphics.Bitmap
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.math.ln

class EncodeOutcome(
    val format: OutFormat, val quality: Int, val bytes: ByteArray, val score: QualityScore,
    val passed: Boolean, val targetReached: Boolean?, val notes: List<String>,
)

/**
 * Quality-aware encoder. Never uses one fixed quality: it searches the encoder quality scale and
 * validates each candidate with [validator] against the exact pixels that were encoded.
 *
 *  - Quality-first (default): smallest quality whose SSIM (mean AND worst tile) meets the mode threshold.
 *  - Target-size: if the quality-first result is larger than the target, lower quality only down to the
 *    mode's hard SSIM floor. If the target still cannot be met, the smallest *acceptable* result is
 *    returned with targetReached=false – quality is never sacrificed silently.
 *  - HEIC (explicit choice only, never part of AUTO): encodes are slow, so a fixed per-mode quality with at most
 *    one SSIM-driven step up and one target-size step down; falls back to JPEG/WebP on any problem.
 */
class QualityEngine(
    private val validator: QualityValidator,
    /** Where HEIC temp files go (HeifWriter only writes files). Null = java.io.tmpdir (the app cache on Android). */
    private val tempDir: File? = null,
) {
    companion object {
        const val EXIF_RESERVE = 2048
        private const val KEEP_BYTES_MAX_PIXELS = 8_000_000L
        private const val LOSSLESS_MAX_PIXELS = 6_000_000L
        private const val TARGET_QUALITY_FLOOR = 30

        /** HEIC uses a fixed per-mode quality (encodes are slow); see [heicSearch]. */
        private const val HEIC_STEP_UP = 12
        /** Rough HEVC rate model: file size about halves per this many quality points. */
        private const val HEIC_Q_PER_HALVING = 12.0
        /** Lowest quality a target-size HEIC encode may use when SSIM can't be measured on this device. */
        private const val HEIC_UNMEASURED_FLOOR = 40

        fun heicBaseQuality(opts: ProcessOptions): Int = when {
            opts.qualityFloor >= ProcessOptions.INSTAGRAM_MIN_QUALITY -> 90
            else -> when (opts.mode) {
                CompressionMode.MAXIMUM -> 55
                CompressionMode.BALANCED -> 68
                CompressionMode.HIGH -> 80
            }
        }

        fun compress(bmp: Bitmap, fmt: OutFormat, q: Int, tempDir: File? = null): ByteArray {
            val cf = when (fmt) {
                OutFormat.HEIC -> return HeicEncoder.encode(bmp, q, tempDir)
                OutFormat.JPEG -> Bitmap.CompressFormat.JPEG
                OutFormat.WEBP_LOSSY -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
                OutFormat.WEBP_LOSSLESS -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSLESS else throw ProcessingException(ErrorKind.ENCODE, "lossless WebP needs Android 11+")
            }
            val out = ByteArrayOutputStream(256 * 1024)
            if (!bmp.compress(cf, if (fmt == OutFormat.WEBP_LOSSLESS) 100 else q, out)) throw ProcessingException(ErrorKind.ENCODE, "encoder returned false")
            return out.toByteArray()
        }
    }

    private class Trial(val q: Int, val size: Int, val score: QualityScore, val bytes: ByteArray?)

    fun encode(
        ref: Bitmap, hasAlpha: Boolean, opts: ProcessOptions,
        progress: (Int) -> Unit, check: () -> Unit,
    ): EncodeOutcome {
        val pixels = ref.width.toLong() * ref.height
        var trialsDone = 0
        val tick = { trialsDone++; progress(minOf(95, 40 + trialsDone * 5)) }
        val formats = ArrayList<OutFormat>()
        when (opts.format) {
            OutputFormat.JPEG -> formats += OutFormat.JPEG
            OutputFormat.WEBP -> formats += OutFormat.WEBP_LOSSY
            OutputFormat.HEIC -> return encodeHeic(ref, hasAlpha, opts, pixels <= KEEP_BYTES_MAX_PIXELS, check, tick)
            OutputFormat.AUTO -> {
                if (!hasAlpha) formats += OutFormat.JPEG
                formats += OutFormat.WEBP_LOSSY
                if (Build.VERSION.SDK_INT >= 30 && pixels <= LOSSLESS_MAX_PIXELS) formats += OutFormat.WEBP_LOSSLESS
            }
        }
        val outcomes = formats.map { fmt -> Search(fmt, ref, opts, pixels <= KEEP_BYTES_MAX_PIXELS, check, tick).run() }
        val best = outcomes.sortedWith(
            compareBy<EncodeOutcome> { if (it.targetReached == false) 1 else 0 }
                .thenBy { if (it.passed) 0 else 1 }
                .thenBy { it.bytes.size }
        ).first()
        if (outcomes.size > 1) {
            val summary = outcomes.joinToString(", ") { "${it.format.label} ${it.bytes.size / 1024} KB" }
            return EncodeOutcome(best.format, best.quality, best.bytes, best.score, best.passed, best.targetReached,
                best.notes + "Auto format compared: $summary → ${best.format.label}")
        }
        return best
    }

    /**
     * HEIC was chosen. Transparent images go to WebP (HEIC written here has no alpha); unsupported devices and any
     * HEIC failure (codec error, timeout, wrong size) go to JPEG. HEIC itself never fails the item.
     */
    private fun encodeHeic(
        ref: Bitmap, hasAlpha: Boolean, opts: ProcessOptions, keepBytes: Boolean,
        check: () -> Unit, tick: () -> Unit,
    ): EncodeOutcome {
        val (fallback, why) = when {
            hasAlpha -> OutFormat.WEBP_LOSSY to "HEIC can't keep transparent areas, so this photo was saved as WebP."
            !HeicSupport.isAvailable() -> OutFormat.JPEG to "HEIC isn't supported on this phone, saved as JPEG."
            else -> try {
                return heicSearch(ref, opts, check, tick)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HeicSupport.reportFailure()
                OutFormat.JPEG to "HEIC encoding failed on this phone, saved as JPEG."
            }
        }
        val o = Search(fallback, ref, opts, keepBytes, check, tick).run()
        return EncodeOutcome(o.format, o.quality, o.bytes, o.score, o.passed, o.targetReached, listOf(why) + o.notes)
    }

    private class HeicTrial(val q: Int, val bytes: ByteArray, val score: QualityScore?)

    /**
     * At most 3 HEIC encodes: a fixed per-mode quality, one step up if the measured SSIM fails the mode, and one
     * step down (from a size model) if a target size was requested. SSIM is measured by decoding the HEIC back;
     * when this device can't decode it, the result is reported as not verified instead of passed.
     */
    private fun heicSearch(ref: Bitmap, opts: ProcessOptions, check: () -> Unit, tick: () -> Unit): EncodeOutcome {
        val mode = opts.mode
        var measurable = true
        fun enc(q: Int): HeicTrial {
            check()
            val bytes = compress(ref, OutFormat.HEIC, q, tempDir)
            HeicSupport.reportSuccess()
            val score = if (!measurable) null else
                runCatching { validator.evaluate(ref, bytes) }.getOrNull()?.takeIf { it.tiles > 0 && !it.meanSsim.isNaN() }
            if (score == null) measurable = false
            tick()
            return HeicTrial(q, bytes, score)
        }
        fun meets(t: HeicTrial): Boolean? = t.score?.let { it.meanSsim >= mode.ssimThreshold && it.minTileSsim >= mode.minTileSsim }
        fun meetsHard(t: HeicTrial): Boolean? = t.score?.let { it.meanSsim >= mode.hardSsim && it.minTileSsim >= mode.minTileSsim - 0.04 }
        fun f(d: Double) = String.format(Locale.US, "%.3f", d)

        val notes = ArrayList<String>()
        val ceilQ = CompressionMode.QUALITY_CEIL
        var chosen = enc(heicBaseQuality(opts))
        if (meets(chosen) == false && chosen.q < ceilQ) chosen = enc(minOf(ceilQ, chosen.q + HEIC_STEP_UP))

        var reached: Boolean? = null
        val target = opts.targetBytes // no EXIF is written to HEIC, so no reserve is needed
        if (target != null) {
            if (chosen.bytes.size <= target) reached = true
            else {
                val minQ = if (measurable) TARGET_QUALITY_FLOOR else HEIC_UNMEASURED_FLOOR
                val halvings = ln(chosen.bytes.size.toDouble() / target) / ln(2.0)
                val qT = (chosen.q - ceil(halvings * HEIC_Q_PER_HALVING).toInt() - 2).coerceIn(minQ, chosen.q)
                if (qT >= chosen.q) {
                    reached = false
                    notes += "Target size could not be reached without unacceptable quality loss; kept ${chosen.bytes.size / 1024} KB."
                } else {
                    val lower = enc(qT)
                    if (meetsHard(lower) == false) {
                        reached = false
                        notes += "Target size could not be reached without unacceptable quality loss; kept best quality (${chosen.bytes.size / 1024} KB)."
                    } else if (lower.bytes.size <= target) {
                        chosen = lower; reached = true
                        if (meets(lower) == false) notes += "Target size reached by lowering quality below the ${mode.label} threshold (SSIM ${f(lower.score!!.meanSsim)})."
                    } else {
                        if (lower.bytes.size < chosen.bytes.size) chosen = lower
                        reached = false
                        notes += "Target size could not be reached safely. Smallest acceptable HEIC is ${chosen.bytes.size / 1024} KB; target was ${target / 1024} KB."
                    }
                }
            }
        }

        val score = chosen.score
        if (score == null) notes += "Quality check not available for HEIC on this device; a fixed quality (${chosen.q}) was used for ${mode.label}."
        else if (meets(chosen) == false && reached != true)
            notes += "Quality check (SSIM ≥ ${f(mode.ssimThreshold)}) not reached at HEIC quality ${chosen.q}; best result kept (SSIM ${f(score.meanSsim)})."
        return EncodeOutcome(OutFormat.HEIC, chosen.q, chosen.bytes, score ?: QualityScore(0.0, 0.0, 0),
            meets(chosen) == true, reached, notes)
    }

    private inner class Search(
        val fmt: OutFormat, val ref: Bitmap, val opts: ProcessOptions, val keepBytes: Boolean,
        val check: () -> Unit, val tick: () -> Unit,
    ) {
        private val trials = HashMap<Int, Trial>()
        private val sizes = HashMap<Int, Int>()
        private val mode = opts.mode

        private fun trial(q: Int): Trial = trials.getOrPut(q) {
            check()
            val bytes = compress(ref, fmt, q)
            sizes[q] = bytes.size
            val s = validator.evaluate(ref, bytes)
            tick()
            Trial(q, bytes.size, s, if (keepBytes) bytes else null)
        }

        private fun sizeOf(q: Int): Int = sizes.getOrPut(q) { check(); compress(ref, fmt, q).size }

        private fun meetsMode(t: Trial) = t.score.meanSsim >= mode.ssimThreshold && t.score.minTileSsim >= mode.minTileSsim
        private fun meetsHard(t: Trial) = t.score.meanSsim >= mode.hardSsim && t.score.minTileSsim >= mode.minTileSsim - 0.04

        private fun outcome(t: Trial, passed: Boolean, reached: Boolean?, notes: List<String>) =
            EncodeOutcome(fmt, t.q, t.bytes ?: compress(ref, fmt, t.q), t.score, passed, reached, notes)

        private fun f(d: Double) = String.format(Locale.US, "%.3f", d)

        fun run(): EncodeOutcome {
            val target = opts.targetBytes?.let { (it - EXIF_RESERVE).coerceAtLeast(1) }
            if (fmt == OutFormat.WEBP_LOSSLESS) {
                val t = trial(100)
                return outcome(t, true, target?.let { t.size <= it }, if (target != null && t.size > target) listOf("Target size not reachable losslessly.") else emptyList())
            }
            val notes = ArrayList<String>()
            val ceil = CompressionMode.QUALITY_CEIL; val maxQ = CompressionMode.QUALITY_MAX
            val qFirst = QualitySearch.smallestPassing(opts.qualityFloor, ceil, maxQ) { meetsMode(trial(it)) }
            val first = trial(qFirst ?: maxQ)
            val firstPassed = qFirst != null
            if (!firstPassed) notes += "Quality check (SSIM ≥ ${f(mode.ssimThreshold)}) not reached even at quality $maxQ; best result kept (SSIM ${f(first.score.meanSsim)})."
            if (target == null) return outcome(first, firstPassed, null, notes)
            if (first.size <= target) return outcome(first, firstPassed, true, notes)

            // Target-size mode: only go as low as the hard SSIM floor.
            val qHard = QualitySearch.smallestPassing(TARGET_QUALITY_FLOOR, first.q, maxQ) { meetsHard(trial(it)) }
            if (qHard == null) {
                notes += "Target size could not be reached without unacceptable quality loss; kept best quality (${first.size / 1024} KB)."
                return outcome(first, firstPassed, false, notes)
            }
            val hard = trial(qHard)
            if (hard.size > target) {
                notes += "Target size could not be reached safely. Smallest acceptable result is ${hard.size / 1024} KB (SSIM ${f(hard.score.meanSsim)}); target was ${(opts.targetBytes ?: 0) / 1024} KB."
                return outcome(hard, meetsMode(hard), false, notes)
            }
            val qFit = QualitySearch.largestFitting(qHard, first.q) { sizeOf(it) <= target } ?: qHard
            val chosen = trial(qFit)
            val passed = meetsMode(chosen)
            if (!passed) notes += "Target size reached by lowering quality below the ${mode.label} threshold (SSIM ${f(chosen.score.meanSsim)})."
            return outcome(chosen, passed, true, notes)
        }
    }
}
