package com.pixelperfect

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Debug
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.pixelperfect.engine.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Benchmark (not a pass/fail test): prints one CSV-ish line per sample × configuration to logcat (tag PPBench).
 * Extra real photos can be placed in the device folder pp-bench (under /data/local/tmp) before running.
 */
class BenchmarkTest {
    private class Sample(val name: String, val file: File)

    @Test fun run() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "bench").apply { deleteRecursively(); mkdirs() }
        val out = File(ctx.cacheDir, "bench-out").apply { deleteRecursively(); mkdirs() }
        val samples = ArrayList<Sample>()
        File("/data/local/tmp/pp-bench").listFiles()?.filter { it.extension.lowercase() in listOf("jpg", "jpeg") }?.sorted()?.forEach { samples += Sample("real:" + it.name, it) }
        fun add(name: String, make: () -> android.graphics.Bitmap, q: Int = 95, png: Boolean = false) {
            try {
                val b = make(); val f = File(dir, "$name.${if (png) "png" else "jpg"}")
                if (png) TestImages.savePng(b, f) else TestImages.saveJpeg(b, f, q); b.recycle(); samples += Sample(name, f)
            } catch (e: OutOfMemoryError) { Log.w("PPBench", "skip $name (OOM building fixture)") }
        }
        add("synthetic-photo-12MP", { TestImages.photo(4000, 3000, noise = 2) })
        add("synthetic-texture-12MP", { TestImages.texture(4000, 3000) })
        add("synthetic-text-screenshot-2MP", { TestImages.text(1920, 1080) }, png = true)
        add("synthetic-gradient-12MP", { TestImages.gradient(4000, 3000) })
        add("synthetic-photo-48MP", { TestImages.photo(8000, 6000, noise = 2) }, q = 92)

        val configs = listOf(
            "IG1080/High/JPEG" to ProcessOptions(ResizePreset.INSTAGRAM, mode = CompressionMode.HIGH, format = OutputFormat.JPEG),
            "FB2048/High/JPEG" to ProcessOptions(ResizePreset.FACEBOOK_X, mode = CompressionMode.HIGH, format = OutputFormat.JPEG),
            "FB2048/Balanced/JPEG" to ProcessOptions(ResizePreset.FACEBOOK_X, mode = CompressionMode.BALANCED, format = OutputFormat.JPEG),
            "FB2048/Maximum/JPEG" to ProcessOptions(ResizePreset.FACEBOOK_X, mode = CompressionMode.MAXIMUM, format = OutputFormat.JPEG),
            "FB2048/High/WebP" to ProcessOptions(ResizePreset.FACEBOOK_X, mode = CompressionMode.HIGH, format = OutputFormat.WEBP),
            "FB2048/High/Auto" to ProcessOptions(ResizePreset.FACEBOOK_X, mode = CompressionMode.HIGH, format = OutputFormat.AUTO),
            "Original/High/JPEG" to ProcessOptions(ResizePreset.ORIGINAL, mode = CompressionMode.HIGH, format = OutputFormat.JPEG),
        )
        val proc = ImageProcessor(ctx)
        Log.i("PPBench", "sample,config,srcDims,srcKB,outDims,outKB,saved%,fmt,q,ssim,worstTile,ms,peakMemMB,notes")
        var failures = 0; var runs = 0; var totalMs = 0L; var totalPx = 0L
        for (s in samples) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(s.file.absolutePath, o)
            val big = o.outWidth.toLong() * o.outHeight > 30_000_000
            for ((cn, opt) in configs) {
                if (big && opt.preset == ResizePreset.ORIGINAL) continue // original-size 48MP is covered in a separate memory note
                runs++
                val peak = PeakMemory().also { it.start() }
                try {
                    val t0 = System.nanoTime()
                    val r = runBlocking { proc.process(ProcessRequest(Uri.fromFile(s.file), EditSpec(), opt, out, "b$runs")) { _, _ -> } }
                    val ms = (System.nanoTime() - t0) / 1_000_000; totalMs += ms; totalPx += r.srcWidth.toLong() * r.srcHeight
                    Log.i("PPBench", String.format(Locale.US, "%s,%s,%dx%d,%d,%dx%d,%d,%.1f,%s,%d,%.4f,%.3f,%d,%d,\"%s\"",
                        s.name, cn, r.srcWidth, r.srcHeight, r.srcBytes / 1024, r.width, r.height, r.bytes / 1024,
                        (r.srcBytes - r.bytes) * 100.0 / r.srcBytes, r.format.label, r.quality, r.ssim, r.minTileSsim, ms, peak.finish(), r.notes.joinToString(" | ").take(120)))
                    r.file.delete()
                } catch (e: Throwable) { failures++; peak.finish(); Log.e("PPBench", "FAIL ${s.name} $cn: ${e.message}") }
            }
        }
        Log.i("PPBench", String.format(Locale.US, "SUMMARY runs=%d failures=%d totalMs=%d throughput=%.1f MP/s (source pixels)", runs, failures, totalMs, totalPx / 1e6 / (totalMs / 1000.0)))
    }

    /** Samples Java heap + native heap every 30 ms and keeps the maximum. */
    private class PeakMemory : Thread() {
        @Volatile private var run = true; @Volatile private var peak = 0L
        override fun run() { while (run) { val rt = Runtime.getRuntime(); peak = maxOf(peak, rt.totalMemory() - rt.freeMemory() + Debug.getNativeHeapAllocatedSize()); sleep(30) } }
        fun finish(): Long { run = false; join(200); return peak shr 20 }
    }
}
