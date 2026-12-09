package com.pixelperfect.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pixelperfect.PixelPerfectApp
import com.pixelperfect.data.SelectedImage
import com.pixelperfect.engine.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val papp = app as PixelPerfectApp
    val repo get() = papp.repo
    val settings get() = papp.settings
    private val processor = ImageProcessor(app)

    val images = MutableStateFlow<List<SelectedImage>>(emptyList())
    val loading = MutableStateFlow(false)
    /** One-line status shown on the selection screen (e.g. "Skipped 3 videos"). */
    val notice = MutableStateFlow<String?>(null)
    /** Set when images arrive through the system Share sheet; the UI then jumps to the selection screen. */
    val openSelection = MutableStateFlow(false)
    /** Set when the user taps the "finished" notification; the UI then opens that job's results. */
    val openJob = MutableStateFlow<Long?>(null)
    val options: StateFlow<ProcessOptions> = settings.options.stateIn(viewModelScope, SharingStarted.Eagerly, ProcessOptions())
    val recent = repo.recentJobs()

    fun addUris(uris: List<Uri>) {
        val known = images.value.map { it.uri }.toSet()
        val fresh = uris.filter { it !in known }
        if (fresh.isEmpty()) return
        viewModelScope.launch {
            loading.value = true
            val all = withContext(Dispatchers.IO) { fresh.map { it to resolveOrSkip(it) } }
            val skipped = all.count { it.second == null }
            images.value = images.value + all.mapNotNull { it.second }
            notice.value = if (skipped > 0) "Ignored $skipped non-image file${if (skipped == 1) "" else "s"} (videos etc.)" else null
            loading.value = false
        }
    }

    /** Null for anything that is not an image (e.g. video) – such files are ignored instead of failing the selection. */
    private fun resolveOrSkip(uri: Uri): SelectedImage? {
        val type = runCatching { getApplication<Application>().contentResolver.getType(uri) }.getOrNull()
        if (type != null && !type.startsWith("image/")) return null
        return resolve(uri)
    }

    fun clearNotice() { notice.value = null }

    /** Photos shared into PixelPerfect from another app (Gallery, Lightroom, Snapseed…). */
    fun addShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        addUris(uris)
        openSelection.value = true
    }

    /** Number of selected photos whose final crop is outside Instagram's 1.91:1 – 3:4 range. */
    fun instagramOutOfRange(): Int = images.value.count { img ->
        if (img.problem != null) false else {
            val (w, h) = img.displaySize
            val c = img.edit.crop
            val cw = if (c != null) w * c.w else w.toFloat(); val ch = if (c != null) h * c.h else h.toFloat()
            !Geometry.isInstagramRatio(Math.round(cw), Math.round(ch))
        }
    }

    /** Centre-crops only the photos that are outside Instagram's range to the nearest allowed ratio (3:4 or 1.91:1). */
    fun fitInstagramRange() {
        images.value = images.value.map { img ->
            if (img.problem != null) img else {
                val (w, h) = img.displaySize
                val c = img.edit.crop
                val cw = if (c != null) w * c.w else w.toFloat(); val ch = if (c != null) h * c.h else h.toFloat()
                if (Geometry.isInstagramRatio(Math.round(cw), Math.round(ch))) img else {
                    val target = if (cw / ch > 1f) Geometry.IG_MAX_RATIO else Geometry.IG_MIN_RATIO
                    val base = c ?: NormRect(0f, 0f, 1f, 1f)
                    // largest centred sub-rect of the current crop with the target pixel ratio
                    val (nw, nh) = if (target >= cw / ch) 1f to (cw / ch / target) else (target / (cw / ch)) to 1f
                    val r = NormRect(base.cx - base.w * nw / 2, base.cy - base.h * nh / 2, base.cx + base.w * nw / 2, base.cy + base.h * nh / 2)
                    img.copy(edit = img.edit.copy(crop = r))
                }
            }
        }
    }

    private fun resolve(uri: Uri): SelectedImage {
        val cr = getApplication<Application>().contentResolver
        runCatching { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: "photo"
        return try {
            val i = processor.probe(uri)
            SelectedImage(uri, name, i.bytes, i.width, i.height, i.orientation, i.isHeif, folder = repo.sourceFolder(uri))
        } catch (e: ProcessingException) {
            SelectedImage(uri, name, processor.sizeOf(uri), 0, 0, problem = e.kind.message)
        } catch (e: Exception) {
            SelectedImage(uri, name, 0, 0, 0, problem = ErrorKind.CORRUPT.message)
        }
    }

    fun remove(uri: Uri) { images.value = images.value.filterNot { it.uri == uri } }
    fun clear() { images.value = emptyList() }
    fun setEdit(uri: Uri, e: EditSpec) { images.value = images.value.map { if (it.uri == uri) it.copy(edit = e) else it } }

    /** Centre-crops every photo to the same aspect ratio (keeps each photo's rotation). */
    fun applyRatioToAll(choice: AspectChoice) {
        images.value = images.value.map { img ->
            if (img.problem != null) img else {
                val (w, h) = img.displaySize
                val crop = choice.ratio(w, h)?.let { CropMath.initial(it, w, h) }?.takeIf { it.w < 0.999f || it.h < 0.999f }
                img.copy(edit = img.edit.copy(crop = crop))
            }
        }
    }

    fun saveOptions(o: ProcessOptions) { viewModelScope.launch { settings.save(o) } }

    suspend fun startJob(o: ProcessOptions): Long {
        val id = repo.createJob(images.value, o)
        settings.save(o)
        images.value = emptyList()
        return id
    }
}
