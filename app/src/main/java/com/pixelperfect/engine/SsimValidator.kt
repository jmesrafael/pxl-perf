package com.pixelperfect.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.Build
import kotlin.math.min

/**
 * Scores an encoded image against the in-memory reference (the already cropped + resized pixels that
 * were handed to the encoder). The encoded bytes are decoded tile-by-tile with a region decoder, so
 * only the reference and one 512x512 tile are resident – never two full-size bitmaps.
 */
class SsimValidator : QualityValidator {
    override fun evaluate(reference: Bitmap, encoded: ByteArray): QualityScore {
        val w = reference.width; val h = reference.height
        val tiles = Ssim.tileRects(w, h)
        val scratch = Ssim.Scratch(min(w, Ssim.TILE), min(h, Ssim.TILE))
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (Build.VERSION.SDK_INT >= 26) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        @Suppress("DEPRECATION")
        val decoder = runCatching { BitmapRegionDecoder.newInstance(encoded, 0, encoded.size, false) }.getOrNull()
        var full: Bitmap? = null
        val refPx = IntArray(Ssim.TILE * Ssim.TILE); val tstPx = IntArray(Ssim.TILE * Ssim.TILE)
        val lumaA = IntArray(Ssim.TILE * Ssim.TILE); val lumaB = IntArray(Ssim.TILE * Ssim.TILE)
        var sum = 0.0; var cnt = 0; var worst = 1.0; var used = 0
        try {
            for (t in tiles) {
                val tw = t.width; val th = t.height
                val tileBmp = if (decoder != null) decoder.decodeRegion(Rect(t.left, t.top, t.right, t.bottom), opts) else {
                    if (full == null) full = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, opts)
                    full?.let { Bitmap.createBitmap(it, t.left, t.top, tw, th) }
                } ?: throw ProcessingException(ErrorKind.ENCODE, "could not decode encoded result for validation")
                try {
                    if (tileBmp.width != tw || tileBmp.height != th)
                        throw ProcessingException(ErrorKind.ENCODE, "decoded size ${tileBmp.width}x${tileBmp.height} != ${tw}x$th")
                    reference.getPixels(refPx, 0, tw, t.left, t.top, tw, th)
                    tileBmp.getPixels(tstPx, 0, tw, 0, 0, tw, th)
                } finally { tileBmp.recycle() }
                for (i in 0 until tw * th) { lumaA[i] = Ssim.luma(refPx[i]); lumaB[i] = Ssim.luma(tstPx[i]) }
                val r = Ssim.tile(lumaA, lumaB, tw, th, scratch)
                if (r.count > 0) { sum += r.sum; cnt += r.count; worst = min(worst, r.mean); used++ }
            }
        } finally { decoder?.recycle(); full?.recycle() }
        return QualityScore(if (cnt == 0) 1.0 else sum / cnt, worst, used)
    }
}
