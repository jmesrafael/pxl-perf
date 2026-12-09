package com.pixelperfect.engine

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class ProcessRequest(
    val uri: Uri,
    val edit: EditSpec,
    val options: ProcessOptions,
    /** Directory and base file name (without extension) for the exported file. */
    val outDir: File,
    val outBase: String,
)

/**
 * UI-independent pipeline:
 * probe → decode (sampled, region) → resize (Lanczos) → orientation → sRGB → encode+validate → metadata → verify → save.
 * Memory profile: one decoded region (≤ ~2× target size per axis), one resized bitmap, one encoded byte array.
 */
class ImageProcessor(
    private val context: Context,
    private val engine: QualityEngine = QualityEngine(SsimValidator(), context.cacheDir),
) {
    private val cr: ContentResolver get() = context.contentResolver

    // ---------------------------------------------------------------- probe

    fun probe(uri: Uri): SourceInfo {
        try {
            val head = cr.openInputStream(uri)?.use { s ->
                val buf = ByteArray(256 * 1024); var n = 0
                while (n < buf.size) { val r = s.read(buf, n, buf.size - n); if (r <= 0) break; n += r }
                buf.copyOf(n)
            } ?: throw ProcessingException(ErrorKind.MISSING)
            val sniffed = sniff(head)
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            (cr.openInputStream(uri) ?: throw ProcessingException(ErrorKind.MISSING)).use { BitmapFactory.decodeStream(it, null, o) } // returns null in bounds mode; dimensions land in o
            if (o.outWidth <= 0 || o.outHeight <= 0) {
                val heifLike = sniffed == "image/heic" || sniffed == "image/avif"
                throw ProcessingException(if (sniffed == null || heifLike) ErrorKind.UNSUPPORTED else ErrorKind.CORRUPT)
            }
            val isHeif = sniffed == "image/heic" || sniffed == "image/avif"
            val exif = runCatching { cr.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
            val orientation = if (isHeif) 1 else exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) ?: 1
            val dateMs = exifDate(exif) ?: fileDate(uri)
            val ultra = String(head, Charsets.ISO_8859_1).let { it.contains("hdrgm:") || it.contains("ns.adobe.com/hdr-gain-map") }
            val cs = if (Build.VERSION.SDK_INT >= 26) o.outColorSpace else null
            val wide = cs != null && (cs.isWideGamut || cs.name.contains("2020") || cs.name.contains("PQ") || cs.name.contains("HLG"))
            return SourceInfo(o.outMimeType ?: sniffed, o.outWidth, o.outHeight, orientation.coerceIn(1, 8), sizeOf(uri), isHeif, ultra, wide, dateMs)
        } catch (e: ProcessingException) { throw e
        } catch (e: FileNotFoundException) { throw ProcessingException(ErrorKind.MISSING, cause = e)
        } catch (e: SecurityException) { throw ProcessingException(ErrorKind.PERMISSION, cause = e)
        } catch (e: IOException) { throw ProcessingException(ErrorKind.CORRUPT, e.message, e) }
    }

    private fun exifDate(e: ExifInterface?): Long? {
        if (e == null) return null
        val s = e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED) ?: e.getAttribute(ExifInterface.TAG_DATETIME) ?: return null
        return runCatching { java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).parse(s.trim())?.time }.getOrNull()?.takeIf { it > 0 }
    }

    /** Capture/modified time from the provider (MediaStore or document provider); 0 when unavailable. */
    private fun fileDate(uri: Uri): Long {
        for ((col, mul) in listOf("datetaken" to 1L, "last_modified" to 1L, "date_modified" to 1000L)) {
            val v = runCatching { cr.query(uri, arrayOf(col), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) * mul else 0L } }.getOrNull() ?: 0L
            if (v > 0) return v
        }
        if (uri.scheme == "file") return File(uri.path ?: return 0).lastModified()
        return 0
    }

    fun sizeOf(uri: Uri): Long {
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        }
        return runCatching { cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L).coerceAtLeast(0)
    }

    private fun sniff(h: ByteArray): String? {
        fun b(i: Int) = if (i < h.size) h[i].toInt() and 0xFF else -1
        return when {
            b(0) == 0xFF && b(1) == 0xD8 -> "image/jpeg"
            b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 -> "image/png"
            h.size > 12 && String(h, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(h, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
            h.size > 12 && String(h, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> when (String(h, 8, 4, Charsets.ISO_8859_1)) {
                "heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1" -> "image/heic"
                "avif", "avis" -> "image/avif"
                else -> null
            }
            b(0) == 'G'.code && b(1) == 'I'.code && b(2) == 'F'.code -> "image/gif"
            b(0) == 'B'.code && b(1) == 'M'.code -> "image/bmp"
            else -> null
        }
    }

    // -------------------------------------------------------------- process

    suspend fun process(req: ProcessRequest, onProgress: (stage: String, percent: Int) -> Unit): ProcessResult {
        val job: Job? = currentCoroutineContext()[Job]
        val check = { job?.ensureActive(); Unit }
        val t0 = SystemClock.elapsedRealtime()
        var bmp: Bitmap? = null
        var part: File? = null
        try {
            onProgress("Reading", 3)
            val info = probe(req.uri)
            val notes = ArrayList<String>()
            if (info.ultraHdr) notes += "Ultra HDR photo: the HDR gain map is not preserved; exported as a standard (SDR) image."
            else if (info.wideGamutOrHdr) notes += "Wide-gamut/HDR source converted to sRGB (SDR); colours may look slightly different."

            val t = Geometry.build(info.effectiveOrientation, req.edit.rotation, info.width, info.height)
            val (finalRect, rawRect) = try { Geometry.cropRects(t, req.edit.crop) }
            catch (e: IllegalArgumentException) { throw ProcessingException(ErrorKind.INVALID_CROP, e.message) }
            val (tw, th) = if (req.options.limitByWidth) Geometry.targetSizeByWidth(finalRect.width, finalRect.height, req.options.maxDimension ?: Int.MAX_VALUE)
                else Geometry.targetSize(finalRect.width, finalRect.height, req.options.maxDimension)
            val (rw, rh) = if (t.swapsAxes) th to tw else tw to th
            val sample = Geometry.sampleSize(rawRect.width, rawRect.height, rw, rh)

            check(); onProgress("Decoding", 10)
            bmp = decode(req.uri, rawRect, sample, info)
            check(); onProgress("Resizing", 30)
            if (bmp.width != rw || bmp.height != rh) {
                val resized = Resampler.resize(bmp, rw, rh, check)
                bmp.recycle(); bmp = resized
            }
            bmp = ensureSrgb(bmp)
            val a = t.affine
            if (!(a.a == 1.0 && a.b == 0.0 && a.c == 0.0 && a.d == 1.0)) {
                val m = Matrix().apply { setValues(floatArrayOf(a.a.toFloat(), a.b.toFloat(), 0f, a.c.toFloat(), a.d.toFloat(), 0f, 0f, 0f, 1f)) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
                if (rotated !== bmp) { bmp.recycle(); bmp = rotated }
            }
            check()

            var transparent = bmp.hasAlpha() && Resampler.hasTransparency(bmp)
            if (!transparent && bmp.hasAlpha()) bmp.setHasAlpha(false)
            if (transparent && req.options.format == OutputFormat.JPEG) {
                val flat = flattenOnWhite(bmp); bmp.recycle(); bmp = flat; transparent = false
                notes += "Transparency was flattened onto white because JPEG has no alpha channel. Choose WebP or Auto to keep it."
            }

            if (req.options.padGrid) { val padded = padToGrid(bmp); if (padded !== bmp) { bmp.recycle(); bmp = padded; notes += "Placed on a 3:4 canvas so the whole photo shows in Instagram's profile grid." } }
            onProgress("Compressing", 40)
            val outcome = engine.encode(bmp, transparent, req.options, { onProgress("Compressing", it) }, check)
            check(); onProgress("Saving", 96)

            req.outDir.mkdirs()
            val finalFile = File(req.outDir, "${req.outBase}.${outcome.format.ext}")
            part = File(req.outDir, finalFile.name + ".part")
            part.delete()
            try { part.outputStream().use { it.write(outcome.bytes) } }
            catch (e: IOException) { throw storage(e) }
            val isHeic = outcome.format == OutFormat.HEIC
            // ExifInterface can read but not write HEIF, so HEIC output carries no EXIF (the file date is still restored below).
            if (isHeic) notes += MetadataCopier.HEIC_NOTE
            else MetadataCopier.copy(cr, req.uri, part, bmp.width, bmp.height, req.options.stripGps, req.options.keepDetails)?.let { notes += it }

            // validate the file that will actually be delivered
            val v = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeFile(part.absolutePath, v) }
            // A device that can encode HEIC but not decode its bounds: skip the check rather than fail the item.
            val unreadableHeic = isHeic && (v.outWidth <= 0 || v.outHeight <= 0)
            if (!unreadableHeic && (v.outWidth != bmp.width || v.outHeight != bmp.height))
                throw ProcessingException(ErrorKind.ENCODE, "output validation failed: ${v.outWidth}x${v.outHeight}")
            if (req.options.stripGps && MetadataCopier.hasGps(part)) throw ProcessingException(ErrorKind.ENCODE, "GPS tags present in output")

            finalFile.delete()
            if (!part.renameTo(finalFile)) throw ProcessingException(ErrorKind.STORAGE_FULL, "could not finalise file")
            if (info.dateMs > 0) finalFile.setLastModified(info.dateMs)
            val outBytes = finalFile.length()
            val reached = req.options.targetBytes?.let { outBytes <= it }
            val allNotes = notes + outcome.notes + if (outBytes >= info.bytes && info.bytes > 0)
                listOf("Result is not smaller than the original (${fmt(info.bytes)}). Try a smaller size preset or Maximum mode.") else emptyList()
            onProgress("Done", 100)
            return ProcessResult(
                finalFile, bmp.width, bmp.height, outcome.format, outBytes, outcome.quality, outcome.score.meanSsim,
                outcome.score.minTileSsim, outcome.passed, reached,
                allNotes, info.width, info.height, info.bytes, SystemClock.elapsedRealtime() - t0, info.dateMs,
            )
        } catch (e: OutOfMemoryError) {
            throw ProcessingException(ErrorKind.TOO_LARGE, cause = e)
        } finally {
            bmp?.let { if (!it.isRecycled) it.recycle() }
            part?.delete()
        }
    }

    /** Centres [src] on a 3:4 canvas (no scaling) over a blurred, slightly darkened copy of itself. */
    private fun padToGrid(src: Bitmap): Bitmap {
        val (cw, ch) = Geometry.gridCanvas(src.width, src.height)
        if (cw == src.width && ch == src.height) return src
        val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        // cover-crop the source to the canvas aspect, shrink hard, then stretch back with filtering = cheap blur
        val scale = maxOf(cw.toFloat() / src.width, ch.toFloat() / src.height)
        val cropW = (cw / scale).toInt().coerceIn(1, src.width); val cropH = (ch / scale).toInt().coerceIn(1, src.height)
        val crop = Bitmap.createBitmap(src, (src.width - cropW) / 2, (src.height - cropH) / 2, cropW, cropH)
        val small = Bitmap.createScaledBitmap(crop, maxOf(4, cw / 48), maxOf(4, ch / 48), true)
        val mid = Bitmap.createScaledBitmap(small, maxOf(8, cw / 12), maxOf(8, ch / 12), true)
        val p = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(mid, null, Rect(0, 0, cw, ch), p)
        c.drawColor(0x40000000)
        if (crop !== src) crop.recycle(); small.recycle(); mid.recycle()
        c.drawBitmap(src, ((cw - src.width) / 2).toFloat(), ((ch - src.height) / 2).toFloat(), android.graphics.Paint())
        return out
    }

    private fun fmt(b: Long) = if (b >= 1_048_576) String.format(java.util.Locale.US, "%.1f MB", b / 1_048_576.0) else "${b / 1024} KB"

    private fun storage(e: IOException) =
        if (e.message?.contains("ENOSPC") == true || e.message?.contains("space", true) == true) ProcessingException(ErrorKind.STORAGE_FULL, cause = e)
        else ProcessingException(ErrorKind.STORAGE_FULL, e.message, e)

    // --------------------------------------------------------------- decode

    private fun decode(uri: Uri, rawRect: IRect, sample: Int, info: SourceInfo): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (Build.VERSION.SDK_INT >= 26) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val full = rawRect.left == 0 && rawRect.top == 0 && rawRect.right == info.width && rawRect.bottom == info.height
        if (!full) {
            // Region decode reads only the needed tiles – cheap for big photos.
            val region = runCatching {
                cr.openFileDescriptor(uri, "r")?.use { pfd ->
                    @Suppress("DEPRECATION")
                    val d = BitmapRegionDecoder.newInstance(pfd.fileDescriptor, false)
                    try { d?.decodeRegion(Rect(rawRect.left, rawRect.top, rawRect.right, rawRect.bottom), opts) } finally { d?.recycle() }
                }
            }.getOrNull() ?: runCatching {
                cr.openInputStream(uri)?.use { s ->
                    @Suppress("DEPRECATION")
                    val d = BitmapRegionDecoder.newInstance(s, false)
                    try { d?.decodeRegion(Rect(rawRect.left, rawRect.top, rawRect.right, rawRect.bottom), opts) } finally { d?.recycle() }
                }
            }.getOrNull()
            if (region != null) return region
        }
        // Fallback: sampled full decode (+ crop).
        val whole = try {
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (e: FileNotFoundException) { throw ProcessingException(ErrorKind.MISSING, cause = e)
        } catch (e: SecurityException) { throw ProcessingException(ErrorKind.PERMISSION, cause = e) }
            ?: throw ProcessingException(ErrorKind.CORRUPT, "decoder returned no image")
        if (full) return whole
        val l = (rawRect.left / sample).coerceIn(0, whole.width - 1); val tp = (rawRect.top / sample).coerceIn(0, whole.height - 1)
        val w = (rawRect.width / sample).coerceIn(1, whole.width - l); val h = (rawRect.height / sample).coerceIn(1, whole.height - tp)
        val cropped = Bitmap.createBitmap(whole, l, tp, w, h)
        if (cropped !== whole) whole.recycle()
        return cropped
    }

    private fun ensureSrgb(b: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 26) return b
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val cs = b.colorSpace
        if (cs == null || cs == srgb) return b
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888, b.hasAlpha(), srgb)
        Canvas(out).drawBitmap(b, 0f, 0f, null)
        b.recycle()
        return out
    }

    private fun flattenOnWhite(b: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        out.setHasAlpha(false)
        val c = Canvas(out); c.drawColor(Color.WHITE); c.drawBitmap(b, 0f, 0f, null)
        return out
    }
}
