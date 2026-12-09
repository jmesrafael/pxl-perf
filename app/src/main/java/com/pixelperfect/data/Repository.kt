package com.pixelperfect.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.work.*
import com.pixelperfect.engine.*
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

data class SelectedImage(
    val uri: Uri,
    val name: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val orientation: Int = 1,
    val isHeif: Boolean = false,
    /** Non-null when the file cannot be processed (shown to the user, excluded from the batch). */
    val problem: String? = null,
    val edit: EditSpec = EditSpec(),
    /** MediaStore RELATIVE_PATH of the original (e.g. "DCIM/Camera/"), null if unknown. See [Repository.sourceFolder]. */
    val folder: String? = null,
) {
    /** Size of the displayed (upright, user-rotated) image. */
    val displaySize: Pair<Int, Int> get() {
        val t = Geometry.build(if (isHeif) 1 else orientation, edit.rotation, width, height)
        return t.finalW to t.finalH
    }
}

class Repository(private val ctx: Context, val db: AppDb) {
    companion object {
        /** App-private copies and job/item rows are kept this long, then purged by [purgeExpired]. */
        const val RETENTION_MS = 7L * 24 * 3600 * 1000
        private const val APP_REL = "Pictures/PixelPerfect"
        private const val FALLBACK_NOTE = "Saved to Pictures/PixelPerfect because the original's folder can't be used"
    }

    private val dao = db.dao()
    val context: Context get() = ctx
    /** Serialises gallery exports so the worker's auto-save and a manual Save never create duplicates. */
    private val saveLock = Mutex()
    suspend fun markSaved(id: Long, uri: String) = dao.setSaved(id, uri)
    private val wm get() = WorkManager.getInstance(ctx)
    val outputsRoot get() = File(ctx.filesDir, "outputs")

    /** Creates (or returns the already-active identical) job and enqueues durable background work. */
    suspend fun createJob(images: List<SelectedImage>, options: ProcessOptions): Long = withContext(Dispatchers.IO) {
        val usable = images.filter { it.problem == null }
        require(usable.isNotEmpty()) { "No processable images" }
        val key = jobKey(usable, options)
        dao.activeByKey(key)?.let { enqueue(it.id); return@withContext it.id }
        val jobId = dao.insertJob(JobEntity(key = key, createdAt = System.currentTimeMillis(), status = Status.QUEUED, optionsJson = options.toJson()))
        val used = HashSet<String>()
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val items = usable.mapIndexed { idx, img ->
            val suffix = when (options.naming) { NamePattern.SUFFIX -> "_pp"; NamePattern.KEEP -> ""; NamePattern.DATE -> "_$stamp" }
            var base = sanitize(img.name.substringBeforeLast('.', img.name)) + suffix
            if (!used.add(base)) { base += "_${idx + 1}"; used.add(base) }
            val c = img.edit.crop
            ItemEntity(
                jobId = jobId, uri = img.uri.toString(), name = img.name, outBase = base, srcBytes = img.bytes, srcW = img.width, srcH = img.height,
                rotation = img.edit.rotation, cropL = c?.l, cropT = c?.t, cropR = c?.r, cropB = c?.b,
                srcFolder = img.folder,
            )
        }
        dao.insertItems(items)
        enqueue(jobId)
        jobId
    }

    private fun jobKey(images: List<SelectedImage>, o: ProcessOptions): String {
        val sb = StringBuilder(o.toJson())
        images.forEach { sb.append('|').append(it.uri).append(it.edit.rotation).append(it.edit.crop) }
        return MessageDigest.getInstance("SHA-1").digest(sb.toString().toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifEmpty { "image" }

    fun enqueue(jobId: Long) {
        val req = OneTimeWorkRequestBuilder<com.pixelperfect.work.ProcessWorker>()
            .setInputData(workDataOf(com.pixelperfect.work.ProcessWorker.KEY_JOB to jobId))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag("pixelperfect")
            .build()
        // KEEP => a job can never have two workers (prevents duplicate processing).
        wm.enqueueUniqueWork("job-$jobId", ExistingWorkPolicy.KEEP, req)
    }

    suspend fun retryFailed(jobId: Long) {
        dao.requeueFailed(jobId); dao.setJobStatus(jobId, Status.QUEUED); enqueue(jobId)
    }

    suspend fun cancel(jobId: Long) {
        wm.cancelUniqueWork("job-$jobId")
        dao.cancelPending(jobId); dao.setJobStatus(jobId, Status.CANCELLED)
    }

    /** Jobs of the retention window, newest first (max 20). The cutoff is computed when the flow is collected. */
    fun recentJobs(): Flow<List<JobSummary>> = flow { emitAll(dao.recent(System.currentTimeMillis() - RETENTION_MS)) }

    /** Resume work that was interrupted by process death / reboot; purge expired results. Never throws. */
    suspend fun recover() {
        runCatching { cleanTemp() }
        runCatching { purgeExpired() }
        runCatching { dao.activeJobs().forEach { enqueue(it.id) } }
    }

    /**
     * Deletes finished jobs older than [RETENTION_MS] (items cascade) with their app-private output folders, plus
     * orphan `job*` folders that have no DB row. Gallery copies are never touched. Never throws.
     */
    suspend fun purgeExpired() = withContext(Dispatchers.IO) {
        runCatching {
            dao.expiredJobIds(System.currentTimeMillis() - RETENTION_MS).forEach { id ->
                runCatching { dao.deleteJob(id); outDirFor(id).deleteRecursively() }
            }
        }
        runCatching {
            // List the folders BEFORE reading the ids: a job row always exists before its folder is created.
            val dirs = outputsRoot.listFiles()?.filter { it.isDirectory && it.name.startsWith("job") }.orEmpty()
            if (dirs.isNotEmpty()) {
                val known = dao.allJobIds().toHashSet()
                dirs.forEach { d ->
                    val id = d.name.removePrefix("job").toLongOrNull()
                    if (id != null && id !in known) runCatching { d.deleteRecursively() }
                }
            }
        }
        Unit
    }

    private fun cleanTemp() {
        outputsRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.forEach { it.delete() }
    }

    /** Deletes the job, its rows and its app-private files. Gallery copies are left alone. */
    suspend fun deleteJob(jobId: Long) = withContext(Dispatchers.IO) {
        wm.cancelUniqueWork("job-$jobId")
        dao.deleteJob(jobId)
        File(outputsRoot, "job$jobId").deleteRecursively()
    }

    fun outDirFor(jobId: Long) = File(outputsRoot, "job$jobId")

    // ------------------------------------------------------------- export

    /**
     * Best-effort MediaStore RELATIVE_PATH (e.g. "DCIM/Camera/") of a picked photo; null when unknown. Never throws.
     * Call it right after picking (on an IO thread) while the picker's URI grant is fresh.
     */
    fun sourceFolder(uri: Uri): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            relativePath(uri) ?: mediaStoreUri(uri)?.takeIf { it != uri }?.let { relativePath(it) }
        } catch (e: Throwable) { null }
    }

    @RequiresApi(29)
    private fun relativePath(u: Uri): String? = runCatching {
        ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
            val i = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getString(i) else null
        }
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }

    /** The MediaStore row of a selected photo: the URI itself, MediaStore.getMediaUri, or the photo-picker id. */
    @RequiresApi(29)
    internal fun mediaStoreUri(src: Uri): Uri? {
        if (src.authority == MediaStore.AUTHORITY && !src.toString().contains("/picker")) return src
        if (Build.VERSION.SDK_INT >= 31) runCatching { MediaStore.getMediaUri(ctx, src) }.getOrNull()?.let { return it }
        // Photo-picker items (content://media/picker/<user>/<authority>/media/<id>) carry the MediaStore id last.
        if (src.toString().contains("/picker")) src.lastPathSegment?.toLongOrNull()?.let {
            return ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), it)
        }
        return null
    }

    /** MediaStore only accepts images under Pictures/ or DCIM/. */
    private fun usableFolder(rel: String) = rel.startsWith("Pictures/", ignoreCase = true) || rel.startsWith("DCIM/", ignoreCase = true)

    /**
     * Copies optimized files into the gallery ([saveTo]: Pictures/PixelPerfect or the original's folder, falling back to
     * Pictures/PixelPerfect). Items already saved (savedUri still readable) count as saved. One item's failure never
     * stops the others. Returns the number saved.
     */
    suspend fun saveToGallery(items: List<ItemEntity>, saveTo: SaveLocation): Int = withContext(Dispatchers.IO) {
        saveLock.withLock {
            var n = 0
            for (given in items) {
                try {
                    val it = dao.item(given.id) ?: given // fresh savedUri: avoids duplicate exports
                    val path = it.outPath ?: continue
                    val f = File(path); if (!f.exists()) continue
                    val prev = it.savedUri
                    if (prev != null && runCatching { ctx.contentResolver.openInputStream(Uri.parse(prev))?.use { true } ?: false }.getOrDefault(false)) { n++; continue }
                    val mime = it.outMime ?: "image/jpeg"
                    val wanted = if (saveTo == SaveLocation.SAME_FOLDER && Build.VERSION.SDK_INT >= 29) it.srcFolder?.takeIf { r -> usableFolder(r) } else null
                    var fellBack = saveTo == SaveLocation.SAME_FOLDER
                    var uri: Uri? = null
                    // e.g. IllegalArgumentException for a folder MediaStore rejects: retry once in Pictures/PixelPerfect
                    if (wanted != null) uri = try { exportOne(f, mime, it.dateMs, wanted) } catch (e: Exception) { null }
                    if (uri != null) fellBack = false else uri = exportOne(f, mime, it.dateMs, APP_REL)
                    if (uri == null) continue
                    dao.setSaved(it.id, uri.toString()); n++
                    if (fellBack) runCatching { addNote(it.id, FALLBACK_NOTE) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // skipped; the user can retry with Save
                }
            }
            n
        }
    }

    /**
     * Undo: removes the gallery copies PixelPerfect saved for these items (never the originals). Copies we created
     * can be deleted without any prompt on Android 10+. Returns how many are gone afterwards.
     */
    suspend fun removeFromGallery(items: List<ItemEntity>): Int = withContext(Dispatchers.IO) {
        saveLock.withLock {
            var n = 0
            for (given in items) {
                val it = dao.item(given.id) ?: continue
                val s = it.savedUri ?: continue
                val uri = Uri.parse(s)
                val gone = try {
                    ctx.contentResolver.delete(uri, null, null) > 0 ||
                        !runCatching { ctx.contentResolver.openInputStream(uri)?.use { true } ?: false }.getOrDefault(false)
                } catch (e: Exception) { false }
                if (gone) { dao.clearSaved(it.id); n++ }
            }
            n
        }
    }

    /** Re-runs one photo at "Best quality" as a new single-photo job (its old gallery copy is removed). Returns the new job id. */
    suspend fun redoWithBestQuality(itemId: Long): Long? = withContext(Dispatchers.IO) {
        val it = dao.item(itemId) ?: return@withContext null
        val job = dao.job(it.jobId) ?: return@withContext null
        val crop = if (it.cropL != null && it.cropT != null && it.cropR != null && it.cropB != null) NormRect(it.cropL, it.cropT, it.cropR, it.cropB) else null
        val img = SelectedImage(Uri.parse(it.uri), it.name, it.srcBytes, it.srcW, it.srcH, edit = EditSpec(it.rotation, crop), folder = it.srcFolder)
        val opts = ProcessOptions.fromJson(job.optionsJson).copy(mode = CompressionMode.HIGH)
        val id = createJob(listOf(img), opts)
        removeFromGallery(listOf(it))
        id
    }

    private suspend fun addNote(id: Long, note: String) {
        val cur = dao.item(id)?.notes ?: return
        if (cur.contains(note)) return
        dao.setNotes(id, if (cur.isBlank()) note else "$cur\n$note")
    }

    private fun exportOne(f: File, mime: String, dateMs: Long, relPath: String): Uri? {
        val cr = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, f.name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (dateMs > 0) { put(MediaStore.Images.Media.DATE_TAKEN, dateMs); put(MediaStore.Images.Media.DATE_MODIFIED, dateMs / 1000) }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
            cv.put(MediaStore.Images.Media.IS_PENDING, 1)
            val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            try {
                cr.openOutputStream(uri)?.use { o -> f.inputStream().use { it.copyTo(o) } } ?: error("no stream")
                cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0); if (dateMs > 0) put(MediaStore.Images.Media.DATE_MODIFIED, dateMs / 1000) }, null, null)
            } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
            return uri
        }
        // API < 29: no folder info, always Pictures/PixelPerfect.
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PixelPerfect").apply { mkdirs() }
        var dest = File(dir, f.name); var i = 1
        while (dest.exists()) dest = File(dir, f.nameWithoutExtension + "_${i++}." + f.extension)
        f.copyTo(dest)
        if (dateMs > 0) dest.setLastModified(dateMs)
        cv.put(MediaStore.Images.Media.DATA, dest.absolutePath)
        return cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
    }

    fun shareIntent(items: List<ItemEntity>): Intent? {
        val uris = items.mapNotNull { i -> i.outPath?.let { File(it) }?.takeIf { it.exists() }?.let { FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", it) } }
        if (uris.isEmpty()) return null
        val mimes = items.mapNotNull { it.outMime }.distinct()
        val type = if (mimes.size == 1) mimes[0] else "image/*"
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        send.type = type
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = android.content.ClipData.newRawUri("images", uris[0])
        uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
        send.clipData = clip
        return Intent.createChooser(send, "Share optimized photos").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
