package com.pixelperfect.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.pixelperfect.PixelPerfectApp
import com.pixelperfect.data.ItemEntity
import com.pixelperfect.data.Status
import com.pixelperfect.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Durable batch processor. One worker per job; images are processed individually with controlled
 * concurrency (2 workers; images above [BIG_PIXELS] take both slots so two huge bitmaps never coexist).
 * A failure of one image is recorded and the batch continues.
 */
class ProcessWorker(private val ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        const val KEY_JOB = "jobId"
        private const val CHANNEL = "processing"
        private const val CONCURRENCY = 2
        private const val BIG_PIXELS = 24_000_000L
        /** A result bigger than this share of the source (i.e. under 5% saved) counts as "no gain". */
        const val NO_GAIN_RATIO = 0.95
        private const val RESULT_CHANNEL = "results"
    }

    private val app get() = ctx.applicationContext as PixelPerfectApp
    private val dao get() = app.repo.db.dao()

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground("Optimizing photos…", 0, 0)

    private fun foreground(text: String, done: Int, total: Int): ForegroundInfo {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Photo processing", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("PixelPerfect").setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (total > 0) setProgress(total, done, false) }.build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(1001, n)
    }

    override suspend fun doWork(): Result {
        val jobId = inputData.getLong(KEY_JOB, -1)
        val job = dao.job(jobId) ?: return Result.failure()
        val options = ProcessOptions.fromJson(job.optionsJson)
        runCatching { setForeground(foreground("Optimizing photos…", 0, 0)) } // may be refused when started from background
        dao.resetRunning(jobId)
        dao.setJobStatus(jobId, Status.RUNNING)
        val all = dao.items(jobId)
        val queued = dao.queued(jobId)
        val processor = ImageProcessor(ctx)
        val sem = Semaphore(CONCURRENCY)
        val gate = Mutex()
        var finished = all.count { it.status == Status.DONE || it.status == Status.FAILED }
        val counter = Mutex()
        try {
            coroutineScope {
                queued.map { item ->
                    async(Dispatchers.Default) {
                        val big = item.srcW.toLong() * item.srcH > BIG_PIXELS
                        if (big) { gate.withLock { sem.acquire(); sem.acquire() } } else gate.withLock { sem.acquire() }
                        try { processItem(processor, item, options) }
                        finally { if (big) { sem.release(); sem.release() } else sem.release() }
                        counter.withLock { finished++ }
                        runCatching { setForeground(foreground("Optimized $finished of ${all.size}", finished, all.size)) }
                    }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { dao.cancelPending(jobId); dao.setJobStatus(jobId, Status.CANCELLED) }
            throw e
        }
        dao.setJobStatus(jobId, Status.DONE)
        runCatching { notifyFinished(jobId) }
        return Result.success()
    }

    /** "12 photos saved · 340 MB freed" – tapping it opens the results. Skipped silently if notifications are off. */
    private suspend fun notifyFinished(jobId: Long) {
        val items = dao.items(jobId)
        val done = items.filter { it.status == Status.DONE }
        if (done.isEmpty()) return
        val saved = done.count { it.savedUri != null }
        val small = done.count { it.noGain }
        val failed = items.count { it.status == Status.FAILED }
        val freed = done.filter { !it.noGain }.sumOf { (it.srcBytes - it.outBytes).coerceAtLeast(0) }
        val text = buildString {
            append(if (saved == 1) "1 photo saved" else "$saved photos saved")
            if (freed > 0) append(" · ${fmtSize(freed)} freed")
            if (small > 0) append(" · $small already small")
            if (failed > 0) append(" · $failed failed")
        }
        val nm = androidx.core.app.NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val sys = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && sys.getNotificationChannel(RESULT_CHANNEL) == null)
            sys.createNotificationChannel(NotificationChannel(RESULT_CHANNEL, "Finished batches", NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.content.Intent(ctx, com.pixelperfect.MainActivity::class.java)
            .putExtra(com.pixelperfect.MainActivity.EXTRA_OPEN_JOB, jobId)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = android.app.PendingIntent.getActivity(ctx, (jobId % 100000).toInt(), open, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, RESULT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("PixelPerfect finished").setContentText(text)
            .setContentIntent(pi).setAutoCancel(true).build()
        runCatching { nm.notify(2000 + (jobId % 1000).toInt(), n) } // SecurityException if the permission was revoked meanwhile
    }

    private fun fmtSize(b: Long) = when {
        b >= 1_048_576 -> "%.1f MB".format(java.util.Locale.US, b / 1_048_576.0)
        else -> "${(b / 1024).coerceAtLeast(1)} KB"
    }

    private suspend fun processItem(processor: ImageProcessor, item: ItemEntity, options: ProcessOptions) {
        dao.setItemState(item.id, Status.RUNNING, 1, "Starting")
        var lastPct = -1; var lastStage = ""
        var done = false
        try {
            val crop = if (item.cropL != null && item.cropT != null && item.cropR != null && item.cropB != null)
                NormRect(item.cropL, item.cropT, item.cropR, item.cropB) else null
            val req = ProcessRequest(android.net.Uri.parse(item.uri), EditSpec(item.rotation, crop), options, app.repo.outDirFor(item.jobId), item.outBase)
            val scope = CoroutineScope(currentCoroutineContext())
            val r = processor.process(req) { stage, pct ->
                if (pct != lastPct && (pct - lastPct >= 4 || stage != lastStage || pct >= 95)) {
                    lastPct = pct; lastStage = stage
                    scope.launch(NonCancellable) { dao.setProgress(item.id, pct, stage) }
                }
            }
            withContext(NonCancellable) {
                dao.updateItem(item.copy(
                    status = Status.DONE, progress = 100, stage = "Done", error = null,
                    outPath = r.file.absolutePath, outBytes = r.bytes, outW = r.width, outH = r.height,
                    outMime = r.format.mime, outFormat = r.format.label, quality = r.quality, ssim = r.ssim,
                    minTileSsim = r.minTileSsim, qualityPassed = r.qualityPassed,
                    targetReached = when (r.targetReached) { null -> -1; true -> 1; false -> 0 },
                    notes = r.notes.joinToString("\n"), durationMs = r.durationMs, dateMs = r.dateMs,
                    srcBytes = if (r.srcBytes > 0) r.srcBytes else item.srcBytes, srcW = r.srcWidth, srcH = r.srcHeight,
                ))
            }
            done = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProcessingException) {
            withContext(NonCancellable) { dao.updateItem(item.copy(status = Status.FAILED, stage = "Failed", error = e.message, progress = 0)) }
        } catch (e: Throwable) {
            val msg = if (e is OutOfMemoryError) ErrorKind.TOO_LARGE.message else "${ErrorKind.UNKNOWN.message} (${e.javaClass.simpleName}: ${e.message})"
            withContext(NonCancellable) { dao.updateItem(item.copy(status = Status.FAILED, stage = "Failed", error = msg, progress = 0)) }
        }
        // Outside the try above: a failed auto-save must never turn a good item into FAILED.
        if (done) {
            if (isNoGain(item)) withContext(NonCancellable) { dao.setNoGain(item.id, true) }
            else autoSave(item.id, options.saveTo)
        }
    }

    /**
     * True when optimizing gained (almost) nothing and the user asked for no change that makes the file different on
     * purpose: no crop/rotation, same pixel size, and under 5% smaller. Such results are kept in the app but not
     * added to the gallery, so the library doesn't fill with near-identical duplicates.
     */
    private suspend fun isNoGain(item: ItemEntity): Boolean = runCatching {
        val r = dao.item(item.id) ?: return@runCatching false
        val edited = item.rotation % 360 != 0 || item.cropL != null
        val sameSize = r.outW == r.srcW && r.outH == r.srcH
        !edited && sameSize && r.srcBytes > 0 && r.outBytes >= r.srcBytes * NO_GAIN_RATIO
    }.getOrDefault(false)

    /** Best effort: copies a finished item to the gallery. On failure savedUri stays null and the user can tap Save. */
    private suspend fun autoSave(itemId: Long, saveTo: SaveLocation) {
        try {
            withContext(NonCancellable) {
                val fresh = dao.item(itemId) ?: return@withContext
                app.repo.saveToGallery(listOf(fresh), saveTo)
                Unit
            }
        } catch (e: Throwable) {
            // swallowed (e.g. SecurityException on API <= 28 without storage permission)
        }
    }
}
