package com.pixelperfect.engine

/**
 * Structural similarity (Wang et al. 2004) – baseline implementation.
 *
 * Details / limitations (important):
 *  - Computed on LUMA only (Rec.601). Chroma damage (colour bleeding, blocky chroma subsampling) is not scored.
 *  - Uniform 8x8 windows with stride 4 (not the 11x11 Gaussian of the original paper), computed with
 *    integral images, so absolute values differ slightly from other SSIM tools.
 *  - Large images are scored on a grid of 512 px tiles; if there are more than [MAX_TILES] tiles an evenly
 *    spaced subset is used. The result is therefore an estimate for very large images.
 *  - SSIM is a proxy. A high score does NOT guarantee visually lossless output; always spot-check.
 */
object Ssim {
    const val WINDOW = 8
    const val STRIDE = 4
    const val TILE = 512
    const val MAX_TILES = 40
    private const val C1 = (0.01 * 255) * (0.01 * 255)
    private const val C2 = (0.03 * 255) * (0.03 * 255)

    fun luma(argb: Int): Int {
        val a = argb ushr 24
        var r = (argb shr 16) and 0xFF; var g = (argb shr 8) and 0xFF; var b = argb and 0xFF
        if (a != 255) { // composite over white so transparent pixels compare consistently
            r = (r * a + 255 * (255 - a)) / 255; g = (g * a + 255 * (255 - a)) / 255; b = (b * a + 255 * (255 - a)) / 255
        }
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    /** Reusable integral-image buffers (one per thread / call). */
    class Scratch(maxW: Int = TILE, maxH: Int = TILE) {
        val n = (maxW + 1) * (maxH + 1)
        val sx = LongArray(n); val sy = LongArray(n); val sxx = LongArray(n); val syy = LongArray(n); val sxy = LongArray(n)
    }

    class TileScore(val sum: Double, val count: Int) {
        val mean get() = if (count == 0) 1.0 else sum / count
    }

    /** SSIM of two equally sized luma planes (values 0..255, row-major). */
    fun tile(x: IntArray, y: IntArray, w: Int, h: Int, s: Scratch = Scratch(w, h)): TileScore {
        require(x.size >= w * h && y.size >= w * h) { "plane too small" }
        val win = minOf(WINDOW, w, h)
        if (win < 2) return TileScore(0.0, 0)
        val stride = w + 1
        require(s.n >= (w + 1) * (h + 1)) { "scratch too small" }
        java.util.Arrays.fill(s.sx, 0, stride, 0L); java.util.Arrays.fill(s.sy, 0, stride, 0L)
        java.util.Arrays.fill(s.sxx, 0, stride, 0L); java.util.Arrays.fill(s.syy, 0, stride, 0L); java.util.Arrays.fill(s.sxy, 0, stride, 0L)
        for (j in 0 until h) {
            var rx = 0L; var ry = 0L; var rxx = 0L; var ryy = 0L; var rxy = 0L
            val o = (j + 1) * stride; val p = j * stride
            s.sx[o] = 0; s.sy[o] = 0; s.sxx[o] = 0; s.syy[o] = 0; s.sxy[o] = 0
            for (i in 0 until w) {
                val a = x[j * w + i].toLong(); val b = y[j * w + i].toLong()
                rx += a; ry += b; rxx += a * a; ryy += b * b; rxy += a * b
                s.sx[o + i + 1] = s.sx[p + i + 1] + rx; s.sy[o + i + 1] = s.sy[p + i + 1] + ry
                s.sxx[o + i + 1] = s.sxx[p + i + 1] + rxx; s.syy[o + i + 1] = s.syy[p + i + 1] + ryy
                s.sxy[o + i + 1] = s.sxy[p + i + 1] + rxy
            }
        }
        val n = (win * win).toDouble()
        var sum = 0.0; var count = 0
        var j = 0
        while (j + win <= h) {
            var i = 0
            while (i + win <= w) {
                val a = j * stride + i; val b = j * stride + i + win
                val c = (j + win) * stride + i; val d = (j + win) * stride + i + win
                val mx = (s.sx[d] - s.sx[b] - s.sx[c] + s.sx[a]) / n
                val my = (s.sy[d] - s.sy[b] - s.sy[c] + s.sy[a]) / n
                val vx = (s.sxx[d] - s.sxx[b] - s.sxx[c] + s.sxx[a]) / n - mx * mx
                val vy = (s.syy[d] - s.syy[b] - s.syy[c] + s.syy[a]) / n - my * my
                val cv = (s.sxy[d] - s.sxy[b] - s.sxy[c] + s.sxy[a]) / n - mx * my
                sum += ((2 * mx * my + C1) * (2 * cv + C2)) / ((mx * mx + my * my + C1) * (vx + vy + C2))
                count++
                i += STRIDE
            }
            j += STRIDE
        }
        return TileScore(sum, count)
    }

    /** Whole-image SSIM for two ARGB pixel arrays (used by tests and small images). */
    fun image(xArgb: IntArray, yArgb: IntArray, w: Int, h: Int): Double {
        val s = Scratch(minOf(w, TILE), minOf(h, TILE))
        var sum = 0.0; var cnt = 0
        for (t in tileRects(w, h)) {
            val tw = t.width; val th = t.height
            val a = IntArray(tw * th); val b = IntArray(tw * th)
            for (j in 0 until th) for (i in 0 until tw) {
                a[j * tw + i] = luma(xArgb[(t.top + j) * w + t.left + i]); b[j * tw + i] = luma(yArgb[(t.top + j) * w + t.left + i])
            }
            val r = tile(a, b, tw, th, s); sum += r.sum; cnt += r.count
        }
        return if (cnt == 0) 1.0 else sum / cnt
    }

    /** Tile grid, thinned evenly to at most [maxTiles]. Tiles never overlap and cover the sampled area fully. */
    fun tileRects(w: Int, h: Int, tile: Int = TILE, maxTiles: Int = MAX_TILES): List<IRect> {
        val all = ArrayList<IRect>()
        var y = 0
        while (y < h) {
            var x = 0
            val th = minOf(tile, h - y)
            while (x < w) { all += IRect(x, y, x + minOf(tile, w - x), y + th); x += tile }
            y += tile
        }
        // fold sliver edge tiles (<8 px) into scoring only if nothing else exists
        val usable = all.filter { it.width >= WINDOW && it.height >= WINDOW }.ifEmpty { all }
        if (usable.size <= maxTiles) return usable
        val step = usable.size.toDouble() / maxTiles
        return List(maxTiles) { usable[(it * step).toInt()] }
    }
}

class QualityScore(val meanSsim: Double, val minTileSsim: Double, val tiles: Int)

/** Pluggable quality metric so SSIM can later be replaced (e.g. by a perceptual metric). */
interface QualityValidator {
    fun evaluate(reference: android.graphics.Bitmap, encoded: ByteArray): QualityScore
}
