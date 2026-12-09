package com.pixelperfect.engine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 2-D affine map  x' = a x + b y + e,  y' = c x + d y + f. Pure maths, no Android types. */
data class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    fun x(px: Double, py: Double) = a * px + b * py + e
    fun y(px: Double, py: Double) = c * px + d * py + f

    /** Apply this, then [o]. */
    infix fun then(o: Affine) = Affine(
        o.a * a + o.b * c, o.a * b + o.b * d,
        o.c * a + o.d * c, o.c * b + o.d * d,
        o.a * e + o.b * f + o.e, o.c * e + o.d * f + o.f,
    )

    fun inverse(): Affine {
        val det = a * d - b * c
        val ia = d / det; val ib = -b / det; val ic = -c / det; val id = a / det
        return Affine(ia, ib, ic, id, -(ia * e + ib * f), -(ic * e + id * f))
    }
}

data class IRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** Raw-pixel -> displayed-pixel transform (EXIF orientation, then user rotation). */
class Transform(val affine: Affine, val rawW: Int, val rawH: Int, val finalW: Int, val finalH: Int) {
    /** True when width/height are swapped between raw and displayed space (90/270 degree turns, transposes). */
    val swapsAxes: Boolean get() = affine.a == 0.0
}

object Geometry {
    /** Maps raw sensor pixels to the upright image for EXIF orientation [o] (1..8). */
    fun exifAffine(o: Int, w: Int, h: Int): Affine = when (o) {
        2 -> Affine(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0)
        3 -> Affine(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble())
        4 -> Affine(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble())
        5 -> Affine(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
        6 -> Affine(0.0, -1.0, 1.0, 0.0, h.toDouble(), 0.0)
        7 -> Affine(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble())
        8 -> Affine(0.0, 1.0, -1.0, 0.0, 0.0, w.toDouble())
        else -> Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
    }

    private fun swaps(o: Int) = o in 5..8

    /** [rotationDeg] is the extra clockwise user rotation (multiple of 90). */
    fun build(orientation: Int, rotationDeg: Int, rawW: Int, rawH: Int): Transform {
        var aff = exifAffine(orientation, rawW, rawH)
        var w = if (swaps(orientation)) rawH else rawW
        var h = if (swaps(orientation)) rawW else rawH
        val turns = ((rotationDeg / 90) % 4 + 4) % 4
        repeat(turns) {
            // 90 degrees clockwise: x' = H - y, y' = x
            aff = aff then Affine(0.0, -1.0, 1.0, 0.0, h.toDouble(), 0.0)
            val t = w; w = h; h = t
        }
        return Transform(aff, rawW, rawH, w, h)
    }

    /**
     * Converts a crop expressed on the displayed image into (a) a pixel rect in displayed space and
     * (b) the matching rect in raw (undecoded-orientation) space, so a region decoder can read it.
     */
    fun cropRects(t: Transform, crop: NormRect?): Pair<IRect, IRect> {
        val fw = t.finalW; val fh = t.finalH
        val fr = if (crop == null) IRect(0, 0, fw, fh) else {
            require(crop.l.isFinite() && crop.t.isFinite() && crop.r.isFinite() && crop.b.isFinite()) { "non-finite crop" }
            require(crop.r > crop.l && crop.b > crop.t) { "empty crop" }
            val l = (crop.l * fw).roundToInt().coerceIn(0, fw - 1)
            val tp = (crop.t * fh).roundToInt().coerceIn(0, fh - 1)
            val r = (crop.r * fw).roundToInt().coerceIn(l + 1, fw)
            val b = (crop.b * fh).roundToInt().coerceIn(tp + 1, fh)
            IRect(l, tp, r, b)
        }
        val inv = t.affine.inverse()
        val x1 = inv.x(fr.left.toDouble(), fr.top.toDouble()); val y1 = inv.y(fr.left.toDouble(), fr.top.toDouble())
        val x2 = inv.x(fr.right.toDouble(), fr.bottom.toDouble()); val y2 = inv.y(fr.right.toDouble(), fr.bottom.toDouble())
        val raw = IRect(
            min(x1, x2).roundToInt().coerceIn(0, t.rawW - 1), min(y1, y2).roundToInt().coerceIn(0, t.rawH - 1),
            max(x1, x2).roundToInt().coerceIn(1, t.rawW), max(y1, y2).roundToInt().coerceIn(1, t.rawH),
        )
        return fr to raw
    }

    /** Output size for a [cw]x[ch] crop limited to [maxDim] on the long edge (never upscales). */
    fun targetSize(cw: Int, ch: Int, maxDim: Int?): Pair<Int, Int> {
        val longEdge = max(cw, ch)
        if (maxDim == null || longEdge <= maxDim) return cw to ch
        val s = maxDim.toDouble() / longEdge
        return if (cw >= ch) maxDim to max(1, (ch * s).roundToInt()) else max(1, (cw * s).roundToInt()) to maxDim
    }

    /** Output size for a [cw]x[ch] crop limited to [maxW] pixels of *width* (never upscales). */
    fun targetSizeByWidth(cw: Int, ch: Int, maxW: Int): Pair<Int, Int> {
        if (cw <= maxW) return cw to ch
        val s = maxW.toDouble() / cw
        return maxW to max(1, (ch * s).roundToInt())
    }

    /** Instagram accepts 1.91:1 (wide) to 3:4 (tall) in the app. */
    const val IG_MAX_RATIO = 1.91f
    const val IG_MIN_RATIO = 0.75f
    fun isInstagramRatio(w: Int, h: Int): Boolean {
        val r = w.toFloat() / h
        return r <= IG_MAX_RATIO + 0.005f && r >= IG_MIN_RATIO - 0.005f
    }

    /** Canvas size (3:4) that fully contains a [w]x[h] image without scaling it. */
    fun gridCanvas(w: Int, h: Int): Pair<Int, Int> =
        if (w.toLong() * 4 >= h.toLong() * 3) w to ((w * 4 + 2) / 3) else ((h * 3 + 2) / 4) to h

    /** Largest power-of-two decode sample such that the decoded image is still >= the target size. */
    fun sampleSize(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Int {
        var s = 1
        while (srcW / (s * 2) >= dstW && srcH / (s * 2) >= dstH) s *= 2
        return s
    }

    /** Oriented (upright) size of a raw image. */
    fun orientedSize(orientation: Int, w: Int, h: Int) = if (swaps(orientation)) h to w else w to h
}

enum class AspectChoice(val label: String, val w: Int, val h: Int) {
    ORIGINAL("Original", 0, 0), FREE("Free", 0, 0),
    R1_1("1:1", 1, 1), R4_5("4:5", 4, 5), R5_4("5:4", 5, 4), R3_4("3:4", 3, 4),
    R4_3("4:3", 4, 3), R16_9("16:9", 16, 9), R9_16("9:16", 9, 16);

    /** Pixel aspect (w/h) to lock to, or null when unlocked. */
    fun ratio(imgW: Int, imgH: Int): Float? = when (this) {
        FREE -> null
        ORIGINAL -> imgW.toFloat() / imgH
        else -> w.toFloat() / h
    }
}

/** Interactive-crop maths on normalised rects. [ratio] is pixel w/h or null for free. */
object CropMath {
    const val MIN_SIDE = 0.04f

    /** Largest centred rect with the given pixel aspect inside the image (full image when ratio is null). */
    fun initial(ratio: Float?, imgW: Int, imgH: Int): NormRect {
        if (ratio == null) return NormRect(0f, 0f, 1f, 1f)
        val imgAspect = imgW.toFloat() / imgH
        val (w, h) = if (ratio >= imgAspect) 1f to (imgAspect / ratio) else (ratio / imgAspect) to 1f
        return NormRect((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
    }

    fun move(r: NormRect, dx: Float, dy: Float): NormRect {
        val nx = (r.l + dx).coerceIn(0f, 1f - r.w)
        val ny = (r.t + dy).coerceIn(0f, 1f - r.h)
        return NormRect(nx, ny, nx + r.w, ny + r.h)
    }

    /** Scale about the centre keeping the aspect, clamped to the image. */
    fun scale(r: NormRect, factor: Float): NormRect {
        val maxF = min(1f / r.w, 1f / r.h)
        val minF = max(MIN_SIDE / r.w, MIN_SIDE / r.h)
        val f = factor.coerceIn(min(minF, maxF), maxF)
        val w = r.w * f; val h = r.h * f
        val l = (r.cx - w / 2).coerceIn(0f, 1f - w)
        val t = (r.cy - h / 2).coerceIn(0f, 1f - h)
        return NormRect(l, t, l + w, t + h)
    }

    /** Drag a corner (0=TL,1=TR,2=BL,3=BR) to the normalised point ([px],[py]). */
    fun dragCorner(r: NormRect, corner: Int, px: Float, py: Float, ratio: Float?, imgW: Int, imgH: Int): NormRect {
        val ax = if (corner == 0 || corner == 2) r.r else r.l
        val ay = if (corner == 0 || corner == 1) r.b else r.t
        val x = px.coerceIn(0f, 1f); val y = py.coerceIn(0f, 1f)
        val sx = if (x >= ax) 1f else -1f
        val sy = if (y >= ay) 1f else -1f
        if (ratio == null) {
            val nx = if (kotlin.math.abs(x - ax) < MIN_SIDE) ax + sx * MIN_SIDE else x
            val ny = if (kotlin.math.abs(y - ay) < MIN_SIDE) ay + sy * MIN_SIDE else y
            val cx = nx.coerceIn(0f, 1f); val cy = ny.coerceIn(0f, 1f)
            return NormRect(min(ax, cx), min(ay, cy), max(ax, cx), max(ay, cy))
        }
        var wPx = max(kotlin.math.abs(x - ax) * imgW, kotlin.math.abs(y - ay) * imgH * ratio)
        val availW = (if (sx > 0) 1f - ax else ax) * imgW
        val availH = (if (sy > 0) 1f - ay else ay) * imgH
        wPx = min(wPx, min(availW, availH * ratio))
        wPx = max(wPx, min(MIN_SIDE * imgW, min(availW, availH * ratio)))
        val hPx = wPx / ratio
        val nx = ax + sx * wPx / imgW
        val ny = ay + sy * hPx / imgH
        return NormRect(min(ax, nx), min(ay, ny), max(ax, nx), max(ay, ny))
    }
}
