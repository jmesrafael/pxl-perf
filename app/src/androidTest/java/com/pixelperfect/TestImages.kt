package com.pixelperfect

import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Synthetic-but-representative fixtures. Built row by row to keep peak heap low. */
object TestImages {
    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    /** Portrait/landscape-like photo: smooth colour fields + mid-frequency texture + sensor noise. */
    fun photo(w: Int, h: Int, seed: Int = 1, noise: Int = 5): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sx = DoubleArray(w) { sin(it / (w / 9.0 + 1)) }; val cx = DoubleArray(w) { cos(it / (w / 13.0 + 1)) }
        val tx = DoubleArray(w) { sin(it / 5.0) }
        val sy = DoubleArray(h) { cos(it / (h / 7.0 + 1)) }; val cy = DoubleArray(h) { sin(it / (h / 11.0 + 1)) }
        val ty = DoubleArray(h) { cos(it / 6.0) }
        var s = seed * 2654435761L.toInt() or 1
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5)
                val n = if (noise == 0) 0 else (s and 0xFFFF) % (2 * noise + 1) - noise
                val tex = (10 * tx[x] * ty[y]).toInt()
                val r = clamp(120 + (70 * sx[x] * sy[y]).toInt() + tex + n)
                val g = clamp(110 + (60 * cx[x] * cy[y]).toInt() + tex + n)
                val b = clamp(100 + (50 * sx[x] * cy[y]).toInt() - tex / 2 + n)
                row[x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    fun gradient(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) row[x] = (255 shl 24) or ((x * 255 / w) shl 16) or ((y * 255 / h) shl 8) or (255 - x * 255 / w)
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    /** Screenshot-like: flat colour, hard edges, small text. */
    fun text(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = h / 28f }
        var y = h / 20f; var i = 0
        while (y < h) { c.drawText("PixelPerfect line $i – The quick brown fox jumps over the lazy dog 0123456789", w / 30f, y, p); y += h / 24f; i++ }
        p.color = Color.rgb(30, 100, 200); c.drawRect(w * 0.1f, h * 0.7f, w * 0.9f, h * 0.9f, p)
        return bmp
    }

    /** Fine, high-frequency texture (worst case for lossy codecs). */
    fun texture(w: Int, h: Int, seed: Int = 3): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var s = seed * 40503 or 1; val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5)
                val v = 90 + (s and 0x7F) + (if ((x / 3 + y / 3) % 2 == 0) 20 else 0)
                row[x] = (255 shl 24) or (clamp(v) shl 16) or (clamp(v - 10) shl 8) or clamp(v + 10)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    fun transparent(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 40, 40) }
        c.drawCircle(w / 2f, h / 2f, minOf(w, h) * 0.4f, p)
        return bmp
    }

    /** Four coloured quadrants (TL red, TR green, BL blue, BR yellow) for crop/orientation checks. */
    fun quadrants(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val p = Paint()
        p.color = Color.RED; c.drawRect(0f, 0f, w / 2f, h / 2f, p)
        p.color = Color.GREEN; c.drawRect(w / 2f, 0f, w.toFloat(), h / 2f, p)
        p.color = Color.BLUE; c.drawRect(0f, h / 2f, w / 2f, h.toFloat(), p)
        p.color = Color.YELLOW; c.drawRect(w / 2f, h / 2f, w.toFloat(), h.toFloat(), p)
        return bmp
    }

    fun saveJpeg(b: Bitmap, f: File, q: Int = 95, orientation: Int? = null, gps: Boolean = false): File {
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, q, it) }
        if (orientation != null || gps) {
            val e = ExifInterface(f.absolutePath)
            if (orientation != null) e.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            if (gps) e.setLatLong(37.7749, -122.4194)
            e.setAttribute(ExifInterface.TAG_MAKE, "TestCam"); e.setAttribute(ExifInterface.TAG_MODEL, "T-1")
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:01:02 03:04:05")
            e.saveAttributes()
        }
        return f
    }

    fun savePng(b: Bitmap, f: File): File { f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; return f }

    @Suppress("DEPRECATION")
    fun saveWebp(b: Bitmap, f: File, q: Int = 90): File { f.outputStream().use { b.compress(Bitmap.CompressFormat.WEBP, q, it) }; return f }
}
