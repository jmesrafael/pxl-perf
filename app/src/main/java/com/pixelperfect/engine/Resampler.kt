package com.pixelperfect.engine

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * Separable Lanczos-3 resampler (anti-aliased: the kernel widens when downscaling).
 *
 * Memory: one source bitmap + one (dstW x srcH) intermediate IntArray + the destination.
 * The decode step (power-of-two sampling) guarantees src is < 2x the destination on each axis,
 * so the intermediate stays small even for 50 MP inputs.
 * Colour is weighted by alpha so transparent edges do not bleed dark fringes.
 */
object Resampler {
    private class Weights(val start: IntArray, val count: IntArray, val w: FloatArray, val stride: Int)

    private fun lanczos3(x: Double): Double {
        val ax = abs(x)
        if (ax >= 3.0) return 0.0
        if (ax < 1e-9) return 1.0
        val px = PI * x
        return 3.0 * sin(px) * sin(px / 3.0) / (px * px)
    }

    private fun weights(srcN: Int, dstN: Int): Weights {
        val scale = srcN.toDouble() / dstN
        val fs = max(1.0, scale)
        val support = 3.0 * fs
        val maxTaps = ceil(support * 2).toInt() + 2
        val start = IntArray(dstN); val count = IntArray(dstN); val w = FloatArray(dstN * maxTaps)
        for (i in 0 until dstN) {
            val center = (i + 0.5) * scale
            val left = floor(center - support + 0.5).toInt()
            val right = floor(center + support + 0.5).toInt()
            var n = 0; var sum = 0.0
            for (j in left until right) {
                if (n >= maxTaps) break
                val v = lanczos3((j + 0.5 - center) / fs)
                w[i * maxTaps + n] = v.toFloat(); sum += v; n++
            }
            if (sum != 0.0) for (k in 0 until n) w[i * maxTaps + k] = (w[i * maxTaps + k] / sum).toFloat()
            start[i] = left; count[i] = n
        }
        return Weights(start, count, w, maxTaps)
    }

    private fun clamp8(v: Float): Int { val i = (v + 0.5f).toInt(); return if (i < 0) 0 else if (i > 255) 255 else i }

    fun resize(src: Bitmap, dstW: Int, dstH: Int, check: () -> Unit = {}): Bitmap {
        val sw = src.width; val sh = src.height
        val alphaAware = src.hasAlpha()
        val hw = weights(sw, dstW); val vw = weights(sh, dstH)
        val tmp = IntArray(dstW * sh)
        val row = IntArray(sw)
        // horizontal pass
        for (y in 0 until sh) {
            if (y and 63 == 0) check()
            src.getPixels(row, 0, sw, 0, y, sw, 1)
            val base = y * dstW
            for (x in 0 until dstW) {
                val s0 = hw.start[x]; val n = hw.count[x]; val wo = x * hw.stride
                var a = 0f; var r = 0f; var g = 0f; var b = 0f
                for (k in 0 until n) {
                    var si = s0 + k; if (si < 0) si = 0 else if (si >= sw) si = sw - 1
                    val p = row[si]; val wt = hw.w[wo + k]
                    val pa = (p ushr 24).toFloat()
                    if (alphaAware) {
                        val wa = wt * pa
                        a += wa; r += wa * ((p shr 16) and 255); g += wa * ((p shr 8) and 255); b += wa * (p and 255)
                    } else {
                        r += wt * ((p shr 16) and 255); g += wt * ((p shr 8) and 255); b += wt * (p and 255)
                    }
                }
                tmp[base + x] = if (alphaAware) {
                    if (a <= 0.0001f) 0 else (clamp8(a) shl 24) or (clamp8(r / a) shl 16) or (clamp8(g / a) shl 8) or clamp8(b / a)
                } else (255 shl 24) or (clamp8(r) shl 16) or (clamp8(g) shl 8) or clamp8(b)
            }
        }
        // vertical pass
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val accA = FloatArray(dstW); val accR = FloatArray(dstW); val accG = FloatArray(dstW); val accB = FloatArray(dstW)
        val line = IntArray(dstW)
        for (y in 0 until dstH) {
            if (y and 63 == 0) check()
            java.util.Arrays.fill(accA, 0f); java.util.Arrays.fill(accR, 0f); java.util.Arrays.fill(accG, 0f); java.util.Arrays.fill(accB, 0f)
            val s0 = vw.start[y]; val n = vw.count[y]; val wo = y * vw.stride
            for (k in 0 until n) {
                var sy = s0 + k; if (sy < 0) sy = 0 else if (sy >= sh) sy = sh - 1
                val wt = vw.w[wo + k]; val base = sy * dstW
                if (alphaAware) {
                    for (x in 0 until dstW) {
                        val p = tmp[base + x]; val wa = wt * (p ushr 24)
                        accA[x] += wa; accR[x] += wa * ((p shr 16) and 255); accG[x] += wa * ((p shr 8) and 255); accB[x] += wa * (p and 255)
                    }
                } else {
                    for (x in 0 until dstW) {
                        val p = tmp[base + x]
                        accR[x] += wt * ((p shr 16) and 255); accG[x] += wt * ((p shr 8) and 255); accB[x] += wt * (p and 255)
                    }
                }
            }
            for (x in 0 until dstW) {
                line[x] = if (alphaAware) {
                    val a = accA[x]
                    if (a <= 0.0001f) 0 else (clamp8(a) shl 24) or (clamp8(accR[x] / a) shl 16) or (clamp8(accG[x] / a) shl 8) or clamp8(accB[x] / a)
                } else (255 shl 24) or (clamp8(accR[x]) shl 16) or (clamp8(accG[x]) shl 8) or clamp8(accB[x])
            }
            out.setPixels(line, 0, dstW, 0, y, dstW, 1)
        }
        return out
    }

    /** True if any pixel has alpha < 255 (row-by-row, no big allocation). */
    fun hasTransparency(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val w = bmp.width; val row = IntArray(w)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (p in row) if ((p ushr 24) != 255) return true
        }
        return false
    }
}
