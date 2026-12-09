package com.pixelperfect.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.heifwriter.HeifWriter
import java.io.File

/**
 * Encodes an opaque bitmap to HEIC with androidx [HeifWriter] (bitmap input mode; Android 9+ only).
 * HeifWriter can only write to a file, so the result goes through a temp file in the app cache that is always
 * deleted. The caller must flatten or reject transparency first (HEIC written here has no alpha).
 * Throws [ProcessingException] (or the codec's exception) on any failure; callers fall back to JPEG/WebP.
 */
object HeicEncoder {
    private const val PREFIX = "pp_heic_"
    private const val STALE_MS = 10 * 60 * 1000L

    fun encode(bmp: Bitmap, quality: Int, tempDir: File?): ByteArray {
        if (Build.VERSION.SDK_INT < 28) throw ProcessingException(ErrorKind.ENCODE, "HEIC needs Android 9 or newer")
        return encode28(bmp, quality, tempDir)
    }

    /** Generous timeout: hardware encoders take well under a second per megapixel, software ones much longer. */
    private fun timeoutMs(w: Int, h: Int): Long = (10_000L + w.toLong() * h / 1_000_000L * 4_000L).coerceAtMost(60_000L)

    @RequiresApi(28)
    private fun encode28(bmp: Bitmap, quality: Int, tempDir: File?): ByteArray {
        val dir = (tempDir ?: System.getProperty("java.io.tmpdir")?.let { File(it) })
            ?: throw ProcessingException(ErrorKind.ENCODE, "no temp directory for HEIC")
        dir.mkdirs()
        cleanStale(dir)
        val src = if (bmp.config == Bitmap.Config.ARGB_8888) bmp
            else bmp.copy(Bitmap.Config.ARGB_8888, false) ?: throw ProcessingException(ErrorKind.ENCODE, "bitmap copy failed")
        val tmp = File.createTempFile(PREFIX, ".heic", dir)
        try {
            val writer = HeifWriter.Builder(tmp.absolutePath, src.width, src.height, HeifWriter.INPUT_MODE_BITMAP)
                .setQuality(quality.coerceIn(1, 100))
                .setMaxImages(1)
                .setPrimaryIndex(0)
                .setGridEnabled(true)
                .build()
            try {
                writer.start()
                writer.addBitmap(src)
                writer.stop(timeoutMs(src.width, src.height)) // throws (e.g. TimeoutException) on failure
            } finally {
                runCatching { writer.close() }
            }
            val bytes = tmp.readBytes()
            if (bytes.size < 64) throw ProcessingException(ErrorKind.ENCODE, "HEIC encoder produced no data")
            // Self-check: some encoders round odd sizes. Only enforced when this device can read HEIC bounds.
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) }
            if (o.outWidth > 0 && o.outHeight > 0 && (o.outWidth != src.width || o.outHeight != src.height))
                throw ProcessingException(ErrorKind.ENCODE, "HEIC size ${o.outWidth}x${o.outHeight} != ${src.width}x${src.height}")
            return bytes
        } finally {
            if (src !== bmp) src.recycle()
            tmp.delete()
        }
    }

    /** Removes temp files left behind by a crash/kill mid-encode (old ones only: another worker may be encoding). */
    private fun cleanStale(dir: File) {
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { f -> if (f.name.startsWith(PREFIX) && now - f.lastModified() > STALE_MS) f.delete() }
        }
    }
}
