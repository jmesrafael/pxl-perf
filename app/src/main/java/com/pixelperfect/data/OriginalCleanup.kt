package com.pixelperfect.data

import android.app.PendingIntent
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * "Free up space": deletes the ORIGINAL photos after their optimized copies are safely in the gallery.
 *
 * Deleting the wrong photo is the worst possible bug, so every rule here errs on the side of NOT deleting:
 *  - the gallery copy must exist and be readable right now (the savedUri column is not trusted on its own);
 *  - the original must map to a MediaStore row, and that row must be proven to be the same photo
 *    (same size + same name when we can read it; otherwise only a direct/OS-resolved mapping is accepted);
 *  - photo-picker items from a cloud provider are never mapped (their trailing id is NOT a MediaStore id);
 *  - the actual deletion is done by Android ([MediaStore.createDeleteRequest]) after the system's own confirmation.
 */

/** One original to delete: [uri] is the MediaStore row of [item]'s original (never its gallery copy). */
data class DeleteTarget(val item: ItemEntity, val uri: Uri)

/**
 * Result of [prepareOriginalDelete]. [request] (non-null only when [targets] is non-empty) must be launched with
 * StartIntentSenderForResult; Android shows its own confirmation. [skipped] items were left alone; [reasons] are
 * their distinct reasons, most frequent first.
 */
data class DeletePrep(val request: PendingIntent?, val targets: List<DeleteTarget>, val skipped: Int, val reasons: List<String>)

object CleanupReason {
    const val OLD_ANDROID = "needs Android 11 or newer"
    const val NOT_IN_GALLERY = "not in your gallery (cloud or private photo)"
    const val UNVERIFIED = "can't be verified"
    const val MISMATCH = "can't be verified (the photo on your phone doesn't match the one that was optimized)"
    const val NO_COPY = "the optimized copy isn't in your gallery"
    const val IS_COPY = "it is the optimized copy itself"
    const val NOT_DONE = "not optimized"
    const val NO_GAIN = "kept: optimizing didn't make it smaller"
    const val ALREADY = "already deleted"
    const val DUPLICATE = "same photo listed twice"
    const val GONE_FROM_APP = "no longer in the app"
    const val TOO_MANY = "too many at once; run it again for the rest"
    const val FAILED = "Android couldn't prepare the delete request"
}

/** Max originals per system dialog (keeps the PendingIntent well below the Binder limit). */
private const val MAX_BATCH = 500
private const val MEDIA_AUTHORITY = "media" // == MediaStore.AUTHORITY
/** Authority of the photo picker's LOCAL provider; its ids are MediaStore ids. Cloud providers use other authorities. */
internal const val LOCAL_PICKER_PROVIDER = "com.android.providers.media.photopicker"

// ------------------------------------------------------------------ pure logic (JVM unit-tested)

/** How the original's MediaStore uri was obtained. Only DIRECT and OS_RESOLVED are trusted without a readable row. */
internal enum class MappingKind { DIRECT, OS_RESOLVED, PICKER_ID }

internal data class StoreRow(val name: String?, val size: Long)

/** True when the MediaStore row is the photo that was optimized: same positive size and (if we know it) same name. */
internal fun sameMedia(sizeInDb: Long, sizeInStore: Long, nameA: String?, nameB: String?): Boolean {
    if (sizeInDb <= 0 || sizeInStore <= 0 || sizeInDb != sizeInStore) return false
    if (!nameA.isNullOrBlank()) {
        if (nameB.isNullOrBlank() || !nameA.trim().equals(nameB.trim(), ignoreCase = true)) return false
    }
    return true
}

/**
 * Identity decision for one original. null = OK to include; otherwise the skip reason.
 * [row] is the queried MediaStore row (null when nothing could be read, e.g. no media permission).
 * [originalReadable]: the item's own picked uri still opens (proves the photo still exists).
 */
internal fun identityVerdict(row: StoreRow?, srcBytes: Long, name: String?, kind: MappingKind, originalReadable: Boolean): String? = when {
    row != null -> if (sameMedia(srcBytes, row.size, name, row.name)) null else CleanupReason.MISMATCH
    kind == MappingKind.PICKER_ID -> CleanupReason.UNVERIFIED // id guessed from the picker uri, nothing confirms it
    originalReadable -> null
    else -> CleanupReason.UNVERIFIED
}

private fun segmentsOf(uri: String): List<String> =
    uri.substringAfter("://", "").substringBefore('?').substringBefore('#').split('/').filter { it.isNotEmpty() }

/** The provider authority inside a photo-picker uri (content://media/picker/<user>/<provider>/media/<id>), else null. */
internal fun pickerProviderOf(uri: String): String? {
    val s = segmentsOf(uri)
    if (s.firstOrNull() != MEDIA_AUTHORITY) return null
    val i = s.indexOfFirst { it.startsWith("picker") }
    if (i < 1) return null
    return s.getOrNull(i + 2)
}

internal fun isPickerUri(uri: String) = uri.contains("/picker")

/** MediaStore row id of a content://media/... uri (ids are unique across the external volumes), else null. */
internal fun mediaIdOf(uri: String): Long? {
    val s = segmentsOf(uri)
    if (s.firstOrNull() != MEDIA_AUTHORITY || s.size < 2 || isPickerUri(uri)) return null
    return s.last().toLongOrNull()
}

/** Sorts reason counts, most frequent first (ties: first seen first). */
internal fun orderedReasons(counts: Map<String, Int>): List<String> =
    counts.entries.sortedByDescending { it.value }.map { it.key } // stable sort keeps insertion order on ties

// ------------------------------------------------------------------ Android side

private sealed interface Eval {
    data class Ok(val uri: Uri, val id: Long) : Eval
    data class Skip(val reason: String) : Eval
}

/**
 * Works out which originals of [items] can be safely deleted and builds Android's delete request for them.
 * Runs on IO; never throws (except coroutine cancellation): problems come back as skipped items with reasons.
 */
suspend fun Repository.prepareOriginalDelete(items: List<ItemEntity>): DeletePrep = withContext(Dispatchers.IO) {
    if (items.isEmpty()) return@withContext DeletePrep(null, emptyList(), 0, emptyList())
    if (Build.VERSION.SDK_INT < 30) return@withContext DeletePrep(null, emptyList(), items.size, listOf(CleanupReason.OLD_ANDROID))
    try {
        prepareApi30(items)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        DeletePrep(null, emptyList(), items.size, listOf(CleanupReason.FAILED))
    }
}

@RequiresApi(30)
private suspend fun Repository.prepareApi30(items: List<ItemEntity>): DeletePrep {
    val cr = context.contentResolver
    val dao = db.dao()
    val counts = LinkedHashMap<String, Int>()
    fun skip(r: String) { counts[r] = (counts[r] ?: 0) + 1 }
    val targets = ArrayList<DeleteTarget>()
    val seenIds = HashSet<Long>()
    val seenItems = HashSet<Long>()
    for (given in items) {
        if (!seenItems.add(given.id)) continue // the same row passed twice: not a separate photo
        val item = dao.item(given.id) // fresh row: savedUri / origDeleted may have changed
        if (item == null) { skip(CleanupReason.GONE_FROM_APP); continue }
        val r = try { evaluate(cr, item) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Eval.Skip(CleanupReason.UNVERIFIED) }
        when (r) {
            is Eval.Skip -> skip(r.reason)
            is Eval.Ok -> when {
                !seenIds.add(r.id) -> skip(CleanupReason.DUPLICATE)
                targets.size >= MAX_BATCH -> skip(CleanupReason.TOO_MANY)
                else -> targets.add(DeleteTarget(item, r.uri))
            }
        }
    }
    var request: PendingIntent? = null
    if (targets.isNotEmpty()) {
        request = try { MediaStore.createDeleteRequest(cr, targets.map { it.uri }) } catch (e: Exception) { null }
        if (request == null) {
            counts[CleanupReason.FAILED] = (counts[CleanupReason.FAILED] ?: 0) + targets.size
            targets.clear()
        }
    }
    return DeletePrep(request, targets.toList(), counts.values.sum(), orderedReasons(counts))
}

/** Every safety rule for one item. Blocking IO. */
@RequiresApi(30)
private fun Repository.evaluate(cr: ContentResolver, item: ItemEntity): Eval {
    if (item.status != Status.DONE) return Eval.Skip(CleanupReason.NOT_DONE)
    if (item.noGain) return Eval.Skip(CleanupReason.NO_GAIN)
    if (item.origDeleted) return Eval.Skip(CleanupReason.ALREADY)

    // 1. The optimized copy must really be in the gallery right now.
    val savedStr = item.savedUri ?: return Eval.Skip(CleanupReason.NO_COPY)
    val saved = Uri.parse(savedStr)
    if (!hasContent(cr, saved)) return Eval.Skip(CleanupReason.NO_COPY)

    // 2. The original must be a local MediaStore photo.
    val src = Uri.parse(item.uri)
    val picker = isPickerUri(item.uri)
    if (picker && pickerProviderOf(item.uri) != LOCAL_PICKER_PROVIDER) return Eval.Skip(CleanupReason.NOT_IN_GALLERY)
    val mapped = mediaStoreUri(src) ?: return Eval.Skip(CleanupReason.NOT_IN_GALLERY)
    val mappedStr = mapped.toString()
    val id = mediaIdOf(mappedStr) ?: return Eval.Skip(CleanupReason.NOT_IN_GALLERY)

    // 3. Never the gallery copy itself.
    if (mappedStr == savedStr || item.uri == savedStr || id == mediaIdOf(savedStr)) return Eval.Skip(CleanupReason.IS_COPY)

    // 4. Same photo? Mirror how mediaStoreUri() found the row to know how much to trust it.
    val kind = when {
        src.authority == MediaStore.AUTHORITY && !picker -> MappingKind.DIRECT
        Build.VERSION.SDK_INT >= 31 && runCatching { MediaStore.getMediaUri(context, src) }.getOrNull() == mapped -> MappingKind.OS_RESOLVED
        else -> MappingKind.PICKER_ID
    }
    val row = queryRow(cr, mapped)
    val readable = row == null && kind != MappingKind.PICKER_ID && canOpen(cr, src)
    identityVerdict(row, item.srcBytes, item.name, kind, readable)?.let { return Eval.Skip(it) }
    return Eval.Ok(mapped, id)
}

/** DISPLAY_NAME + SIZE of a MediaStore row; null when no row can be read (missing, or no media permission). */
private fun queryRow(cr: ContentResolver, uri: Uri): StoreRow? = try {
    cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
        if (!c.moveToFirst()) return@use null
        val n = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
        val s = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
        StoreRow(if (n >= 0 && !c.isNull(n)) c.getString(n) else null, if (s >= 0 && !c.isNull(s)) c.getLong(s) else -1L)
    }
} catch (e: Exception) { null }

private fun canOpen(cr: ContentResolver, uri: Uri): Boolean =
    try { cr.openInputStream(uri)?.use { true } ?: false } catch (e: Exception) { false }

/** Opens AND has at least one byte (an empty/pending file is not a safe copy). */
private fun hasContent(cr: ContentResolver, uri: Uri): Boolean =
    try { cr.openInputStream(uri)?.use { it.read() >= 0 } ?: false } catch (e: Exception) { false }

private fun rowExists(cr: ContentResolver, uri: Uri): Boolean = try {
    cr.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } ?: false
} catch (e: Exception) { false }

/**
 * Call after the system dialog returned RESULT_OK. Marks only the originals that are really gone (no MediaStore row,
 * and neither the mapped uri nor the picked uri opens anymore). Returns how many items were marked. Never throws
 * (except coroutine cancellation).
 */
suspend fun Repository.markOriginalsDeleted(targets: List<DeleteTarget>): Int = withContext(Dispatchers.IO) {
    if (targets.isEmpty()) return@withContext 0
    try {
        val cr = context.contentResolver
        val ids = targets.filter { t ->
            !rowExists(cr, t.uri) && !canOpen(cr, t.uri) && !canOpen(cr, Uri.parse(t.item.uri))
        }.map { it.item.id }.distinct()
        if (ids.isNotEmpty()) db.dao().setDeleted(ids)
        ids.size
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        0
    }
}
