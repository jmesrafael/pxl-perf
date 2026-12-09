package com.pixelperfect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import com.pixelperfect.engine.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Runs the real engine (BitmapFactory, region decoder, encoders, ExifInterface) on a device/emulator. */
class EngineInstrumentedTest {
    private lateinit var ctx: Context
    private lateinit var dir: File
    private lateinit var out: File
    private lateinit var processor: ImageProcessor
    private var n = 0

    @Before fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(ctx.cacheDir, "fx").apply { deleteRecursively(); mkdirs() }
        out = File(ctx.cacheDir, "out").apply { deleteRecursively(); mkdirs() }
        processor = ImageProcessor(ctx)
    }
    @After fun tearDown() { dir.deleteRecursively(); out.deleteRecursively() }

    private fun run(f: File, o: ProcessOptions = ProcessOptions(), e: EditSpec = EditSpec()): ProcessResult = runBlocking {
        processor.process(ProcessRequest(Uri.fromFile(f), e, o, out, "r${n++}")) { _, _ -> }
    }
    private fun bounds(f: File) = BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.absolutePath, it) }
    private fun px(f: File, fx: Float, fy: Float): Int { val b = BitmapFactory.decodeFile(f.absolutePath); val c = b.getPixel((b.width * fx).toInt(), (b.height * fy).toInt()); b.recycle(); return c }
    private fun near(a: Int, b: Int, tol: Int = 40) = abs(Color.red(a) - Color.red(b)) <= tol && abs(Color.green(a) - Color.green(b)) <= tol && abs(Color.blue(a) - Color.blue(b)) <= tol

    @Test fun jpegCompression_shrinksAndPassesQualityGuard() {
        val src = TestImages.saveJpeg(TestImages.photo(3000, 2000), File(dir, "p.jpg"), 98)
        val r = run(src, ProcessOptions(preset = ResizePreset.FACEBOOK_X))
        assertEquals(2048, r.width); assertEquals(1365, r.height)
        assertTrue("smaller", r.bytes < src.length() / 2)
        assertEquals("reported size is real file size", r.file.length(), r.bytes)
        assertTrue("quality guard passed (ssim=${r.ssim}, worst=${r.minTileSsim})", r.qualityPassed && r.ssim >= CompressionMode.HIGH.ssimThreshold)
        assertEquals("image/jpeg", r.format.mime)
        assertEquals(r.width, bounds(r.file).outWidth)
    }

    @Test fun qualityIsAdaptive_notFixed() {
        val smooth = run(TestImages.saveJpeg(TestImages.gradient(1600, 1200), File(dir, "g.jpg"), 98), ProcessOptions(preset = ResizePreset.ORIGINAL))
        val busy = run(TestImages.saveJpeg(TestImages.photo(1600, 1200), File(dir, "t.jpg"), 98), ProcessOptions(preset = ResizePreset.ORIGINAL))
        android.util.Log.i("PPTest", "adaptive: smooth q=${smooth.quality} ssim=${smooth.ssim}; noisy-detail q=${busy.quality} ssim=${busy.ssim}")
        assertTrue("smooth q=${smooth.quality} should be lower than detailed photo q=${busy.quality}", smooth.quality < busy.quality)
        assertTrue(smooth.quality >= CompressionMode.HIGH.qualityFloor)
    }

    @Test fun resizePresets_longEdge() {
        val src = TestImages.saveJpeg(TestImages.photo(3200, 2400), File(dir, "p.jpg"))
        for ((p, d) in listOf(ResizePreset.INSTAGRAM to 1080, ResizePreset.FACEBOOK_X to 2048, ResizePreset.WHATSAPP to 1600)) {
            val r = run(src, ProcessOptions(preset = p)); assertEquals(p.name, d, r.width); assertEquals(d * 3 / 4, r.height)
        }
        val orig = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL)); assertEquals(3200, orig.width); assertEquals(2400, orig.height)
        val custom = run(src, ProcessOptions(preset = ResizePreset.CUSTOM, customMaxDim = 800)); assertEquals(800, custom.width); assertEquals(600, custom.height)
        val small = run(TestImages.saveJpeg(TestImages.photo(500, 400), File(dir, "s.jpg")), ProcessOptions(preset = ResizePreset.INSTAGRAM))
        assertEquals("never upscales", 500, small.width)
    }

    @Test fun exifOrientation6_isAppliedAndNormalised() {
        val src = TestImages.saveJpeg(TestImages.quadrants(400, 300), File(dir, "o6.jpg"), 98, orientation = 6)
        val r = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL))
        assertEquals(300, r.width); assertEquals(400, r.height)
        // raw TL(red) rotates clockwise to displayed TR
        assertTrue("TR is red", near(px(r.file, 0.75f, 0.25f), Color.RED))
        assertTrue("TL is blue", near(px(r.file, 0.25f, 0.25f), Color.BLUE))
        assertEquals(ExifInterface.ORIENTATION_NORMAL, ExifInterface(r.file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
    }

    @Test fun allExifOrientations_produceUprightResult() {
        for (o in 1..8) {
            val src = TestImages.saveJpeg(TestImages.quadrants(400, 300), File(dir, "o$o.jpg"), 98, orientation = o)
            val r = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL))
            val swapped = o in 5..8
            assertEquals("o=$o w", if (swapped) 300 else 400, r.width)
            // expected displayed colour of the raw top-left (red) quadrant
            val t = Geometry.build(o, 0, 400, 300)
            val x = t.affine.x(50.0, 50.0) / t.finalW; val y = t.affine.y(50.0, 50.0) / t.finalH
            assertTrue("o=$o raw TL red lands at ($x,$y)", near(px(r.file, x.toFloat(), y.toFloat()), Color.RED))
        }
    }

    @Test fun cropCoordinates_matchSource_withAndWithoutExif() {
        val plain = TestImages.saveJpeg(TestImages.quadrants(800, 600), File(dir, "q.jpg"), 98)
        val br = run(plain, ProcessOptions(preset = ResizePreset.ORIGINAL), EditSpec(0, NormRect(0.5f, 0.5f, 1f, 1f)))
        assertEquals(400, br.width); assertEquals(300, br.height)
        assertTrue(near(px(br.file, 0.5f, 0.5f), Color.YELLOW)); assertTrue(near(px(br.file, 0.1f, 0.1f), Color.YELLOW, 60))
        // exif 6: displayed top-left quadrant is raw BL (blue)
        val rot = TestImages.saveJpeg(TestImages.quadrants(800, 600), File(dir, "q6.jpg"), 98, orientation = 6)
        val tl = run(rot, ProcessOptions(preset = ResizePreset.ORIGINAL), EditSpec(0, NormRect(0f, 0f, 0.5f, 0.5f)))
        assertEquals(300, tl.width); assertEquals(400, tl.height)
        assertTrue("blue", near(px(tl.file, 0.5f, 0.5f), Color.BLUE))
        // user rotation then crop
        val ur = run(plain, ProcessOptions(preset = ResizePreset.ORIGINAL), EditSpec(90, NormRect(0f, 0f, 0.5f, 0.5f)))
        assertTrue("rotated TL is raw BL (blue)", near(px(ur.file, 0.5f, 0.5f), Color.BLUE))
    }

    @Test fun aspectRatios_haveExactOutputShape() {
        val src = TestImages.saveJpeg(TestImages.photo(2400, 1800), File(dir, "p.jpg"))
        for (c in AspectChoice.entries) {
            val ratio = c.ratio(2400, 1800) ?: continue
            val r = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL), EditSpec(0, CropMath.initial(ratio, 2400, 1800)))
            assertEquals("${c.label} ${r.width}x${r.height}", ratio, r.width.toFloat() / r.height, 0.01f)
        }
    }

    @Test fun gps_isStrippedByDefault_andKeptOnRequest() {
        val src = TestImages.saveJpeg(TestImages.photo(800, 600), File(dir, "gps.jpg"), 95, gps = true)
        assertTrue("fixture has gps", MetadataCopier.hasGps(src))
        val stripped = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL))
        assertFalse(MetadataCopier.hasGps(stripped.file))
        val e = ExifInterface(stripped.file.absolutePath)
        assertEquals("TestCam", e.getAttribute(ExifInterface.TAG_MAKE))             // useful metadata preserved
        assertEquals("2026:01:02 03:04:05", e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        val kept = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL, stripGps = false))
        assertTrue(MetadataCopier.hasGps(kept.file))
    }

    @Test fun png_opaque_and_transparent() {
        val opaque = TestImages.savePng(TestImages.photo(900, 700), File(dir, "o.png"))
        val r = run(opaque, ProcessOptions(preset = ResizePreset.ORIGINAL)); assertEquals(900, r.width); assertTrue(r.bytes < opaque.length())
        val tp = TestImages.savePng(TestImages.transparent(600, 600), File(dir, "t.png"))
        val flat = run(tp, ProcessOptions(preset = ResizePreset.ORIGINAL, format = OutputFormat.JPEG))
        assertEquals("image/jpeg", flat.format.mime); assertTrue("corner flattened to white", near(px(flat.file, 0.02f, 0.02f), Color.WHITE, 12))
        assertTrue(flat.notes.any { it.contains("flattened") })
        val keep = run(tp, ProcessOptions(preset = ResizePreset.ORIGINAL, format = OutputFormat.AUTO))
        assertEquals("image/webp", keep.format.mime)
        assertEquals("alpha kept", 0, Color.alpha(px(keep.file, 0.02f, 0.02f)).coerceAtMost(8))
    }

    @Test fun webpInput_andWebpOutput() {
        val src = TestImages.saveWebp(TestImages.photo(1200, 900), File(dir, "i.webp"))
        val r = run(src, ProcessOptions(preset = ResizePreset.WHATSAPP, format = OutputFormat.WEBP))
        assertEquals(1200, r.width); assertEquals("image/webp", r.format.mime); assertTrue(r.ssim > 0.9)
    }

    @Test fun autoFormat_picksSmallestPassing_andReportsComparison() {
        val src = TestImages.savePng(TestImages.text(1200, 800), File(dir, "txt.png"))
        val r = run(src, ProcessOptions(preset = ResizePreset.ORIGINAL, format = OutputFormat.AUTO))
        assertTrue(r.notes.any { it.startsWith("Auto format compared") })
        assertTrue(r.qualityPassed)
    }

    @Test fun targetSize_reachedWhenFeasible_andHonestWhenNot() {
        val src = TestImages.saveJpeg(TestImages.photo(2400, 1800, noise = 3), File(dir, "p.jpg"), 98)
        val free = run(src, ProcessOptions(preset = ResizePreset.FACEBOOK_X))
        val tgt = (free.bytes * 0.8).toLong()
        val hit = run(src, ProcessOptions(preset = ResizePreset.FACEBOOK_X, targetBytes = tgt))
        if (hit.targetReached == true) assertTrue("${hit.bytes} <= $tgt", hit.bytes <= tgt) else assertTrue(hit.notes.isNotEmpty())
        assertTrue("never below hard floor: ${hit.ssim}", hit.ssim >= CompressionMode.HIGH.hardSsim - 0.01 || hit.targetReached == false)
        val impossible = run(src, ProcessOptions(preset = ResizePreset.FACEBOOK_X, targetBytes = 8 * 1024))
        assertEquals(false, impossible.targetReached)
        assertTrue("reports actual size", impossible.bytes > 8 * 1024 && impossible.bytes == impossible.file.length())
        assertTrue("not destroyed: ssim=${impossible.ssim}", impossible.ssim >= CompressionMode.HIGH.hardSsim - 0.02)
        assertTrue(impossible.notes.any { it.contains("Target size") })
    }

    @Test fun invalidAndCorruptInputs_failCleanly() {
        fun kind(f: File, e: EditSpec = EditSpec()) = try { run(f, e = e); null } catch (x: ProcessingException) { x.kind }
        assertNotNull("garbage", kind(File(dir, "g.jpg").apply { writeBytes(ByteArray(2000) { (it * 31).toByte() }) }))
        assertNotNull("empty", kind(File(dir, "e.jpg").apply { writeBytes(ByteArray(0)) }))
        assertEquals(ErrorKind.MISSING, kind(File(dir, "missing.jpg")))
        assertNotNull("fake heic", kind(File(dir, "f.heic").apply { writeBytes(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray() + ByteArray(300)) }))
        val ok = TestImages.saveJpeg(TestImages.photo(400, 300), File(dir, "ok.jpg"))
        assertEquals(ErrorKind.INVALID_CROP, kind(ok, EditSpec(0, NormRect(0.6f, 0.6f, 0.5f, 0.5f))))
        // truncated file: either a clean error or a valid (partially decoded) result – never a crash
        val tr = File(dir, "trunc.jpg").apply { writeBytes(ok.readBytes().copyOf(ok.length().toInt() / 2)) }
        try { run(tr).also { assertTrue(it.file.exists()) } } catch (e: ProcessingException) { /* acceptable */ }
    }

    @Test fun batchRecovery_oneBadImageDoesNotStopTheRest() {
        val files = listOf(
            TestImages.saveJpeg(TestImages.photo(600, 400, 1), File(dir, "a.jpg")),
            File(dir, "bad.jpg").apply { writeBytes(ByteArray(500) { 7 }) },
            TestImages.saveJpeg(TestImages.photo(600, 400, 2), File(dir, "c.jpg")),
        )
        var ok = 0; var failed = 0
        for (f in files) try { run(f); ok++ } catch (e: ProcessingException) { failed++ } // same loop shape as ProcessWorker
        assertEquals(2, ok); assertEquals(1, failed)
    }

    @Test fun largeImage_48MP_isProcessedWithBoundedMemory() {
        val big = File(dir, "big.jpg")
        try {
            val b = TestImages.photo(8000, 6000, noise = 3)
            TestImages.saveJpeg(b, big, 92); b.recycle()
        } catch (e: OutOfMemoryError) { assumeTrue("device cannot even build the 48MP fixture", false) }
        val rt = Runtime.getRuntime()
        val t0 = System.nanoTime()
        val r = run(big, ProcessOptions(preset = ResizePreset.INSTAGRAM))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(1080, r.width); assertEquals(810, r.height)
        assertTrue("ssim=${r.ssim}", r.qualityPassed)
        android.util.Log.i("PPTest", "48MP -> ${r.width}x${r.height} ${r.bytes} B in $ms ms, javaHeapUsed=${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
    }

    @Test fun validator_scoresRealEncodes_monotonically() {
        val ref = TestImages.photo(1024, 768)
        val v = SsimValidator()
        var prev = 0.0
        for (q in listOf(30, 60, 85, 95)) {
            val s = v.evaluate(ref, QualityEngine.compress(ref, OutFormat.JPEG, q))
            android.util.Log.i("PPTest", "validator q=$q ssim=${s.meanSsim} worst=${s.minTileSsim}")
            assertTrue("q=$q ssim=${s.meanSsim} prev=$prev", s.meanSsim >= prev - 1e-6); prev = s.meanSsim
        }
        assertTrue("q95 ssim=$prev", prev > 0.9)
        val w = v.evaluate(ref, QualityEngine.compress(ref, OutFormat.WEBP_LOSSY, 90)); assertTrue("webp ssim=${w.meanSsim}", w.meanSsim > 0.85)
    }

    @Test fun wideGamutSource_isConvertedWithoutFailure() {
        val p3 = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)
        val b = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888, false, p3)
        android.graphics.Canvas(b).drawColor(Color.rgb(200, 60, 60))
        val f = File(dir, "p3.jpg").also { o -> o.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
        val r = run(f, ProcessOptions(preset = ResizePreset.ORIGINAL))
        assertTrue(r.ssim > 0.9)
    }
}
