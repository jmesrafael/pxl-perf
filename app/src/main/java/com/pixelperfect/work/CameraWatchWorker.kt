package com.pixelperfect.work

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.pixelperfect.PixelPerfectApp
import com.pixelperfect.data.SelectedImage
import com.pixelperfect.engine.ImageProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Duration

/**
 * "Auto-optimize new camera photos" (opt-in). Woken by a MediaStore content-URI trigger, it finds new camera photos
 * (DCIM/, added after the feature was enabled) and hands them to the normal pipeline ([com.pixelperfect.data.Repository.createJob]),
 * which optimizes them with the saved default options and saves the copies to the gallery. Originals are never touched.
 *
 * Content-URI-trigger work is one-shot, so each run re-arms the watcher. Two alternating unique names (slot a/b) are
 * used so the next trigger can be armed at the *start* of a run (no window where new photos go unnoticed) without
 * REPLACE cancelling the run itself. A process-wide [Mutex] serialises runs; the DataStore scan position + submitted-id
 * list make a repeated scan harmless.
 *
 * Loop prevention (the app itself writes new images to MediaStore, possibly into DCIM/Camera): see [CameraWatchFilter].
 */
class CameraWatchWorker(private val ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        private const val KEY_SLOT = "slot"
        private const val SLOT_A = "a"
        private const val SLOT_B = "b"
        private const val SLOT_KICK = "kick"
        private const val NAME_PREFIX = "camera-watch-"
        private const val TAG = "camera-watch"
        /** Max photos handed to the pipeline per run; the rest are picked up by the next run. */
        const val MAX_PER_RUN = 30
        private val runLock = Mutex()

        private val IMAGE_MIMES = arrayOf("image/jpeg", "image/heic", "image/heif", "image/webp", "image/png")

        /** The runtime permission needed to see other apps' (the camera's) photos. */
        val readPermission: String
            get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

        fun hasPermission(ctx: Context): Boolean =
            ContextCompat.checkSelfPermission(ctx, readPermission) == PackageManager.PERMISSION_GRANTED

        /** Call after the setting was switched on (and permission granted): arms the watcher and runs one scan now. */
        fun enable(ctx: Context) {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            wm.enqueueUniqueWork(NAME_PREFIX + SLOT_KICK, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<CameraWatchWorker>().setInputData(workDataOf(KEY_SLOT to SLOT_KICK)).addTag(TAG).build())
            ensureScheduled(ctx)
        }

        /** Cancels every pending/running watcher run. Jobs already handed to the pipeline keep running. */
        fun disable(ctx: Context) {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            listOf(SLOT_A, SLOT_B, SLOT_KICK).forEach { wm.cancelUniqueWork(NAME_PREFIX + it) }
        }

        /**
         * Idempotent: arms the content trigger (slot a) unless a slot is already waiting or running. Blocking WorkManager
         * query: call it off the main thread. Does not check the setting/permission (callers do; the worker re-checks).
         */
        fun ensureScheduled(ctx: Context) {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            val armed = listOf(SLOT_A, SLOT_B).any { slot ->
                runCatching { wm.getWorkInfosForUniqueWork(NAME_PREFIX + slot).get() }.getOrNull().orEmpty()
                    .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
            }
            if (!armed) arm(ctx, SLOT_A, ExistingWorkPolicy.KEEP)
        }

        private fun arm(ctx: Context, slot: String, policy: ExistingWorkPolicy) {
            val constraints = Constraints.Builder()
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(Duration.ofSeconds(30)) // batch bursts; lets the camera finish writing
                .setTriggerContentMaxDelay(Duration.ofMinutes(2))
                .setRequiresBatteryNotLow(true)
                .build()
            val req = OneTimeWorkRequestBuilder<CameraWatchWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_SLOT to slot))
                .addTag(TAG)
                .build()
            WorkManager.getInstance(ctx.applicationContext).enqueueUniqueWork(NAME_PREFIX + slot, policy, req)
        }
    }

    private val app get() = ctx.applicationContext as PixelPerfectApp

    override suspend fun doWork(): Result {
        val settings = app.settings
        // Off or no permission: do nothing and do NOT re-arm (the chain ends here).
        if (!settings.autoOptimize.first() || !hasPermission(ctx)) return Result.success()

        // Re-arm first so photos taken while this run works are not missed. The other slot is never the running one,
        // so REPLACE cannot cancel this run.
        val slot = inputData.getString(KEY_SLOT)
        when (slot) {
            SLOT_A -> arm(ctx, SLOT_B, ExistingWorkPolicy.REPLACE)
            SLOT_B -> arm(ctx, SLOT_A, ExistingWorkPolicy.REPLACE)
            else -> withContext(Dispatchers.IO) { runCatching { ensureScheduled(ctx) } }
        }

        return runLock.withLock {
            try {
                scan()
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.success() // never retry-loop; the next trigger scans again from the saved position
            }
        }
    }

    private suspend fun scan(): Unit = withContext(Dispatchers.IO) {
        val settings = app.settings
        val state = settings.autoState()
        if (!state.enabled) return@withContext
        val dao = app.repo.db.dao()
        val produced = (dao.allSavedUris() + dao.allSourceUris()).mapNotNull { CameraWatchFilter.mediaId(it) }.toHashSet()
        val submitted = state.submittedIds.toHashSet()
        val nowSec = System.currentTimeMillis() / 1000

        val rows = query(state.lastScanSec)
        val plan = CameraWatchFilter.plan(
            rows, lastScanSec = state.lastScanSec, enabledAtSec = state.enabledAtSec, nowSec = nowSec,
            ownPackage = ctx.packageName, producedIds = produced, submittedIds = submitted, limit = MAX_PER_RUN,
        )
        if (plan.selected.isEmpty()) {
            settings.recordAutoScan(plan.newLastScanSec, emptyList())
            return@withContext
        }

        val processor = ImageProcessor(ctx)
        val images = plan.selected.mapNotNull { r ->
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, r.id)
            try {
                val i = processor.probe(uri)
                SelectedImage(uri, r.name, i.bytes, i.width, i.height, i.orientation, i.isHeif, folder = r.folder)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null // unreadable/unsupported: skipped (and remembered below, so it is not retried every run)
            }
        }
        if (images.isNotEmpty()) {
            val options = settings.options.first()
            app.repo.createJob(images, options)
        }
        settings.recordAutoScan(plan.newLastScanSec, plan.selected.map { it.id })
    }

    /** MediaStore images added at/after [sinceSec] under DCIM/, oldest first, pending rows included (so the scan can wait for them). */
    @Suppress("DEPRECATION") // MediaColumns.DATA / setIncludePending: used only on the API levels that need them
    private fun query(sinceSec: Long): List<CameraWatchFilter.Row> {
        val cr = ctx.contentResolver
        val q = Build.VERSION.SDK_INT >= 29
        val proj = mutableListOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_ADDED,
        )
        if (q) {
            proj.add(MediaStore.MediaColumns.RELATIVE_PATH)
            proj.add(MediaStore.MediaColumns.IS_PENDING)
            proj.add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        } else {
            proj.add(MediaStore.Images.Media.DATA)
        }
        val pathSel = if (q) "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE 'DCIM/%'" else "${MediaStore.Images.Media.DATA} LIKE '%/DCIM/%'"
        val sel = "${MediaStore.Images.Media.DATE_ADDED} >= ? AND $pathSel AND ${MediaStore.Images.Media.MIME_TYPE} IN (${IMAGE_MIMES.joinToString(",") { "?" }})"
        val args = arrayOf(sinceSec.toString(), *IMAGE_MIMES)
        val sort = "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media._ID} ASC"
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

        val cursor: Cursor? = when {
            Build.VERSION.SDK_INT >= 30 -> cr.query(base, proj.toTypedArray(), Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sel)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sort)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }, null)
            q -> {
                val u: Uri = MediaStore.setIncludePending(base)
                cr.query(u, proj.toTypedArray(), sel, args, sort)
            }
            else -> cr.query(base, proj.toTypedArray(), sel, args, sort)
        }
        val out = ArrayList<CameraWatchFilter.Row>()
        cursor?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val iName = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val iMime = c.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val iAdded = c.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
            val iRel = if (q) c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
            val iPending = if (q) c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING) else -1
            val iOwner = if (q) c.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else -1
            val iData = if (!q) c.getColumnIndex(MediaStore.Images.Media.DATA) else -1
            fun str(i: Int): String? = if (i >= 0 && !c.isNull(i)) c.getString(i) else null
            // Hard cap on rows examined per run (the plan stops much earlier in practice).
            while (c.moveToNext() && out.size < 2000) {
                val id = c.getLong(iId)
                out += CameraWatchFilter.Row(
                    id = id,
                    name = str(iName) ?: "IMG_$id.jpg",
                    mime = str(iMime),
                    dateAddedSec = if (iAdded >= 0 && !c.isNull(iAdded)) c.getLong(iAdded) else 0L,
                    relativePath = str(iRel),
                    dataPath = str(iData),
                    pending = iPending >= 0 && !c.isNull(iPending) && c.getInt(iPending) != 0,
                    ownerPackage = str(iOwner),
                )
            }
        }
        return out
    }
}

/** Pure decision logic of the camera watcher (unit-tested on the JVM; no Android types). */
object CameraWatchFilter {
    data class Row(
        val id: Long,
        val name: String,
        val mime: String?,
        val dateAddedSec: Long,
        /** API 29+: MediaStore RELATIVE_PATH, e.g. "DCIM/Camera/". */
        val relativePath: String?,
        /** API 26-28: absolute file path (MediaStore DATA). */
        val dataPath: String?,
        val pending: Boolean = false,
        val ownerPackage: String? = null,
    ) {
        /** RELATIVE_PATH normalised with a trailing slash, null when unknown (API < 29). */
        val folder: String? get() = relativePath?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }
    }

    data class Plan(val selected: List<Row>, val newLastScanSec: Long)

    private val MIMES = setOf("image/jpeg", "image/heic", "image/heif", "image/webp", "image/png")
    /** Pending rows younger than this hold the scan position back (the camera is still writing them). */
    const val PENDING_GRACE_SEC = 10 * 60L
    /** "photo_pp.jpg", "photo_pp_2.jpg": the default output name pattern of this app. */
    private val OWN_NAME = Regex("(?i).*_pp(_\\d+)?\\.[a-z0-9]{2,5}$")

    /** MediaStore id of a `content://media/...` URI string (last path segment), null otherwise. */
    fun mediaId(uri: String): Long? {
        if (!uri.startsWith("content://media/")) return null
        return uri.substringBefore('?').trimEnd('/').substringAfterLast('/').toLongOrNull()
    }

    fun isCameraPath(r: Row): Boolean {
        r.folder?.let { return it.startsWith("DCIM/", ignoreCase = true) }
        val d = r.dataPath?.replace('\\', '/') ?: return false
        return d.contains("/DCIM/", ignoreCase = true)
    }

    fun isOwnOutputPath(r: Row): Boolean {
        val p = (r.folder ?: r.dataPath?.replace('\\', '/') ?: return false)
        return p.contains("Pictures/PixelPerfect", ignoreCase = true) || p.contains("/PixelPerfect/", ignoreCase = true)
    }

    /** Should this row be optimized (ignoring pending state and the per-run limit)? */
    fun eligible(r: Row, enabledAtSec: Long, ownPackage: String, producedIds: Set<Long>, submittedIds: Set<Long>): Boolean {
        if (r.pending) return false
        if (r.dateAddedSec < enabledAtSec) return false
        val mime = r.mime?.lowercase() ?: return false
        if (mime !in MIMES) return false
        if (!isCameraPath(r) || isOwnOutputPath(r)) return false
        if (r.ownerPackage != null && r.ownerPackage == ownPackage) return false
        if (r.id in producedIds || r.id in submittedIds) return false
        if (OWN_NAME.matches(r.name)) return false
        return true
    }

    /**
     * Picks at most [limit] eligible rows ([rows] sorted by DATE_ADDED, id) and computes the new scan position:
     * it advances past every examined row, but never past a recent pending row (so it is seen once published) and never
     * past rows left over because of [limit]. Rows sharing the boundary second are re-examined next time; the
     * submitted-id list filters them out.
     */
    fun plan(
        rows: List<Row>, lastScanSec: Long, enabledAtSec: Long, nowSec: Long, ownPackage: String,
        producedIds: Set<Long>, submittedIds: Set<Long>, limit: Int,
    ): Plan {
        val selected = ArrayList<Row>()
        var newLast = lastScanSec
        var hold = false
        for (r in rows.sortedWith(compareBy<Row>({ it.dateAddedSec }, { it.id }))) {
            if (r.pending) {
                if (r.dateAddedSec >= nowSec - PENDING_GRACE_SEC) hold = true
                continue
            }
            val ok = eligible(r, enabledAtSec, ownPackage, producedIds, submittedIds)
            if (ok && selected.size >= limit) break
            if (ok) selected += r
            if (!hold) newLast = maxOf(newLast, r.dateAddedSec)
        }
        // Another app's pending rows are usually invisible to us, and a pending photo keeps its (earlier) DATE_ADDED when
        // it is published. So the position always stays PENDING_GRACE_SEC behind "now"; re-examined rows are filtered
        // out by the submitted-id list.
        newLast = minOf(newLast, nowSec - PENDING_GRACE_SEC).coerceAtLeast(lastScanSec)
        return Plan(selected, newLast)
    }
}
