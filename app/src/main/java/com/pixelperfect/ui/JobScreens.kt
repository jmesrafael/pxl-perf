package com.pixelperfect.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.pixelperfect.data.ItemEntity
import com.pixelperfect.data.Status
import com.pixelperfect.engine.CompressionMode
import com.pixelperfect.engine.ProcessOptions
import com.pixelperfect.engine.SaveLocation
import com.pixelperfect.engine.EditSpec
import com.pixelperfect.engine.NormRect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

private fun ItemEntity.edit(): EditSpec {
    val c = if (cropL != null && cropT != null && cropR != null && cropB != null) NormRect(cropL, cropT, cropR, cropB) else null
    return EditSpec(rotation, c)
}

// ------------------------------------------------------------ Processing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProcessingScreen(vm: MainViewModel, jobId: Long, onFinished: () -> Unit, onHome: () -> Unit) {
    val dao = vm.repo.db.dao()
    val job by remember(jobId) { dao.jobFlow(jobId) }.collectAsStateWithLifecycle(null)
    val items by remember(jobId) { dao.itemsFlow(jobId) }.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    LaunchedEffect(job?.status) {
        val s = job?.status
        if (s == Status.DONE || s == Status.CANCELLED) onFinished()
    }
    val total = items.size.coerceAtLeast(1)
    val completed = items.count { it.status == Status.DONE || it.status == Status.FAILED || it.status == Status.CANCELLED }
    val overall = items.sumOf { if (it.status == Status.DONE || it.status == Status.FAILED || it.status == Status.CANCELLED) 100 else it.progress } / (100f * total)
    val current = items.filter { it.status == Status.RUNNING }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Optimizing") }, navigationIcon = { IconButton(onClick = onHome) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Home (keeps running)") } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            LinearProgressIndicator(progress = { overall }, Modifier.fillMaxWidth().height(8.dp))
            Text("${(overall * 100).roundToInt()}%  ·  $completed done  ·  ${items.size - completed} remaining", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
            Text(if (current.isEmpty()) "Waiting to start…" else "Now: " + current.joinToString { it.name }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text("You can leave the app – processing continues in the background. Each photo is saved to your gallery as soon as it is ready.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
            OutlinedButton(onClick = { scope.launch { vm.repo.cancel(jobId) } }, Modifier.padding(vertical = 8.dp)) { Icon(Icons.Default.Close, null); Spacer(Modifier.width(6.dp)); Text("Cancel processing") }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(items, key = { it.id }) { i ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp)) {
                            Text(i.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            when (i.status) {
                                Status.RUNNING -> { LinearProgressIndicator(progress = { i.progress / 100f }, Modifier.fillMaxWidth().padding(top = 4.dp)); Text("${i.stage} · ${i.progress}%", style = MaterialTheme.typography.labelSmall) }
                                Status.DONE -> Text("Done · ${fmtBytes(i.srcBytes)} → ${fmtBytes(i.outBytes)}", style = MaterialTheme.typography.labelSmall)
                                Status.FAILED -> Text(i.error ?: "Failed", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                Status.CANCELLED -> Text("Cancelled", style = MaterialTheme.typography.labelSmall)
                                else -> Text("Queued", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

// --------------------------------------------------------------- Results

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultsScreen(vm: MainViewModel, jobId: Long, onBack: () -> Unit, onCompare: (Long) -> Unit, onRetry: () -> Unit) {
    val dao = vm.repo.db.dao()
    val items by remember(jobId) { dao.itemsFlow(jobId) }.collectAsStateWithLifecycle(emptyList())
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val selected = remember { mutableStateListOf<Long>() }
    val done = items.filter { it.status == Status.DONE }
    val failed = items.filter { it.status == Status.FAILED }
    val counted = done.filter { !it.noGain }
    val smallCount = done.size - counted.size
    val srcSum = counted.sumOf { it.srcBytes }; val outSum = counted.sumOf { it.outBytes }

    val job by remember(jobId) { dao.jobFlow(jobId) }.collectAsStateWithLifecycle(null)
    val saveTo = job?.let { ProcessOptions.fromJson(it.optionsJson).saveTo } ?: SaveLocation.APP_FOLDER
    val save = rememberSaveAction(vm, saveTo)
    val savedCount = done.count { it.savedUri != null }
    val unsaved = counted.filter { it.savedUri == null }
    var confirmRemove by remember { mutableStateOf(false) }
    if (confirmRemove) AlertDialog(
        onDismissRequest = { confirmRemove = false },
        title = { Text("Remove saved copies?") },
        text = { Text("The $savedCount optimized photo${if (savedCount == 1) "" else "s"} will be removed from your gallery. Your original photos are not touched. PixelPerfect keeps its own copy for 7 days, so you can save them again from here.") },
        confirmButton = { TextButton(onClick = {
            confirmRemove = false
            scope.launch {
                val n = vm.repo.removeFromGallery(done.filter { it.savedUri != null })
                Toast.makeText(ctx, "Removed $n photo${if (n == 1) "" else "s"} from your gallery", Toast.LENGTH_LONG).show()
            }
        }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Keep them") } },
    )
    fun share(list: List<ItemEntity>) { vm.repo.shareIntent(list)?.let { ctx.startActivity(it) } }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Results") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Home") } },
            actions = { IconButton(onClick = { scope.launch { vm.repo.deleteJob(jobId); onBack() } }) { Icon(Icons.Default.Delete, "Remove from the app (gallery copies stay)") } })
    }) { pad ->
        LazyColumn(Modifier.padding(pad).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
            item {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("${counted.size} optimized" + (if (smallCount > 0) " · $smallCount already small" else "") + (if (failed.isNotEmpty()) " · ${failed.size} failed" else ""), style = MaterialTheme.typography.titleMedium)
                        if (done.isNotEmpty()) {
                            val saved = srcSum - outSum
                            Text("${fmtBytes(srcSum)} → ${fmtBytes(outSum)}")
                            Text("Saved ${fmtBytes(saved)} (${fmtPct(if (srcSum > 0) saved * 100.0 / srcSum else 0.0)})", style = MaterialTheme.typography.titleSmall)
                            Text("$savedCount of ${done.size} in your gallery · ${if (saveTo == SaveLocation.SAME_FOLDER) "original's folder" else "PixelPerfect folder"}", style = MaterialTheme.typography.bodySmall)
                        }
                        FlowRowButtons {
                            val toSave = if (selected.isEmpty()) unsaved else done.filter { it.id in selected && it.savedUri == null }
                            Button(onClick = { save(toSave) }, enabled = toSave.isNotEmpty()) {
                                Icon(if (done.isNotEmpty() && unsaved.isEmpty()) Icons.Default.Check else Icons.Default.SaveAlt, null); Spacer(Modifier.width(6.dp))
                                Text(when { done.isNotEmpty() && unsaved.isEmpty() -> "All saved"; selected.isEmpty() -> "Save all (${unsaved.size})"; else -> "Save ${toSave.size} selected" })
                            }
                            FilledTonalButton(onClick = { share(done.filter { selected.isEmpty() || it.id in selected }) }, enabled = done.isNotEmpty()) {
                                Icon(Icons.Default.Share, null); Spacer(Modifier.width(6.dp)); Text(if (selected.isEmpty()) "Share all" else "Share ${selected.size}")
                            }
                            if (savedCount > 0) OutlinedButton(onClick = { confirmRemove = true }) { Icon(Icons.Default.Undo, null); Spacer(Modifier.width(6.dp)); Text("Undo: remove saved") }
                            if (failed.isNotEmpty()) FilledTonalButton(onClick = { scope.launch { vm.repo.retryFailed(jobId); onRetry() } }) { Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Retry ${failed.size} failed") }
                        }
                    }
                }
            }
            item { FreeUpSpaceCard(vm, jobId, items) }
            items(items, key = { it.id }) { i -> ResultCard(i, selected, onCompare, { save(listOf(i)) }, { share(listOf(i)) }) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowButtons(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) { content() }
}

@Composable
private fun ResultCard(i: ItemEntity, selected: MutableList<Long>, onCompare: (Long) -> Unit, onSave: () -> Unit, onShare: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (i.status == Status.DONE) Checkbox(i.id in selected, { if (it) selected.add(i.id) else selected.remove(i.id) })
                Text(i.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            }
            if (i.status != Status.DONE) {
                Text(if (i.status == Status.FAILED) (i.error ?: "Failed") else i.status.lowercase().replaceFirstChar { it.uppercase() }, color = if (i.status == Status.FAILED) MaterialTheme.colorScheme.error else Color.Unspecified)
                return@Column
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                Column(Modifier.weight(1f)) { Thumb(android.net.Uri.parse(i.uri), Modifier.fillMaxWidth().aspectRatio(1f), i.edit()); Text("Original", style = MaterialTheme.typography.labelSmall) }
                Column(Modifier.weight(1f)) { Thumb(File(i.outPath!!), Modifier.fillMaxWidth().aspectRatio(1f)); Text("Optimized", style = MaterialTheme.typography.labelSmall) }
            }
            if (i.noGain) Text("Already small – left as is. Optimizing would save less than 5%, so it was not added to your gallery.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
            val saved = i.srcBytes - i.outBytes
            val pct = if (i.srcBytes > 0) saved * 100.0 / i.srcBytes else 0.0
            Text("${fmtBytes(i.srcBytes)} → ${fmtBytes(i.outBytes)}   ·   ${if (saved >= 0) "saved ${fmtBytes(saved)}" else "larger by ${fmtBytes(-saved)}"} (${fmtPct(pct)})", style = MaterialTheme.typography.bodyMedium)
            Text("${i.srcW}×${i.srcH}  →  ${i.outW}×${i.outH}   ·   ${i.outFormat}${if (i.quality in 1..99 && i.outFormat != "WebP (lossless)") " q${i.quality}" else ""}", style = MaterialTheme.typography.bodySmall)
            if (i.ssim == 0.0 && i.minTileSsim == 0.0) Text("Quality check not available for this format on this phone · ${i.durationMs} ms", style = MaterialTheme.typography.bodySmall)
            else Text("SSIM ${"%.4f".format(i.ssim)} (worst area ${"%.3f".format(i.minTileSsim)}) · ${i.durationMs} ms", style = MaterialTheme.typography.bodySmall,
                color = if (i.qualityPassed) Color.Unspecified else MaterialTheme.colorScheme.error)
            if (i.targetReached == 1) Text("Target size reached", style = MaterialTheme.typography.bodySmall)
            if (i.targetReached == 0) Text("Target size NOT reached – see note", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (i.notes.isNotBlank()) i.notes.lines().forEach { Text("• $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onCompare(i.id) }) { Icon(Icons.Default.Compare, null); Spacer(Modifier.width(4.dp)); Text("Compare") }
                TextButton(onClick = onShare) { Icon(Icons.Default.Share, null); Spacer(Modifier.width(4.dp)); Text("Share") }
                if (i.savedUri != null) TextButton(onClick = {}, enabled = false) { Icon(Icons.Default.Check, null); Spacer(Modifier.width(4.dp)); Text("Saved") }
                else FilledTonalButton(onClick = onSave) { Icon(Icons.Default.SaveAlt, null); Spacer(Modifier.width(4.dp)); Text(if (i.noGain) "Save anyway" else "Save") }
            }
        }
    }
}

/**
 * Returns a function that copies the given results into the gallery (Pictures/PixelPerfect or the original's folder).
 * Items are normally saved automatically when they finish; this is the manual path (retry, or older Android that
 * needs the storage permission first). Already-saved items are skipped by the repository.
 */
@Composable
private fun rememberSaveAction(vm: MainViewModel, saveTo: SaveLocation): (List<ItemEntity>) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val where by rememberUpdatedState(saveTo)
    var pending by remember { mutableStateOf<List<ItemEntity>?>(null) }
    fun doSave(list: List<ItemEntity>) {
        scope.launch {
            val r = runCatching { vm.repo.saveToGallery(list, where) }
            val msg = r.fold({ n ->
                when {
                    n >= list.size -> if (list.size == 1) "Saved to your gallery" else "Saved ${list.size} photos to your gallery"
                    n == 0 -> "Could not save. Please try again."
                    else -> "Saved $n of ${list.size} photos"
                }
            }, { "Save failed: ${it.message}" })
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) pending?.let { doSave(it) } else Toast.makeText(ctx, "Storage permission is needed on this Android version", Toast.LENGTH_LONG).show()
        pending = null
    }
    return { list ->
        if (list.isNotEmpty()) {
            if (Build.VERSION.SDK_INT <= 28 && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pending = list; perm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else doSave(list)
        }
    }
}

// --------------------------------------------------------------- Compare

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompareScreen(vm: MainViewModel, itemId: Long, onBack: () -> Unit, onRedo: (Long) -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val item by remember(itemId) { vm.repo.db.dao().itemFlow(itemId) }.collectAsStateWithLifecycle(null)
    val i = item
    val job by remember(i?.jobId) { vm.repo.db.dao().jobFlow(i?.jobId ?: -1L) }.collectAsStateWithLifecycle(null)
    val save = rememberSaveAction(vm, job?.let { ProcessOptions.fromJson(it.optionsJson).saveTo } ?: SaveLocation.APP_FOLDER)
    val jobMode = job?.let { ProcessOptions.fromJson(it.optionsJson).mode }
    Scaffold(bottomBar = {
        if (i?.status == Status.DONE) Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp)) {
                Text("Photo looks too soft? Redo just this one at best quality (bigger file).", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onBack, Modifier.weight(1f)) { Icon(Icons.Default.Check, null); Spacer(Modifier.width(6.dp)); Text("Keep this") }
                    Button(onClick = {
                        scope.launch {
                            val id = runCatching { vm.repo.redoWithBestQuality(i.id) }.getOrNull()
                            if (id != null) onRedo(id) else Toast.makeText(ctx, "Could not redo this photo. Select it again.", Toast.LENGTH_LONG).show()
                        }
                    }, Modifier.weight(1f), enabled = jobMode != CompressionMode.HIGH) { Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Redo: best quality") }
                }
            }
        }
    }, topBar = {
        TopAppBar(title = { Text("Compare") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (i?.outPath != null) {
                    if (i.savedUri != null) IconButton(onClick = {}, enabled = false) { Icon(Icons.Default.Check, "Saved to gallery") }
                    else IconButton(onClick = { save(listOf(i)) }) { Icon(Icons.Default.SaveAlt, "Save to gallery") }
                }
            })
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().background(Color.Black)) {
            if (i?.outPath == null) return@Box
            ComparePane(i)
        }
    }
}

@Composable
private fun ComparePane(i: ItemEntity) {
    val ctx = LocalContext.current
    var box by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var frac by remember { mutableFloatStateOf(0.5f) }
    val origReq = remember(i.id) {
        ImageRequest.Builder(ctx).data(android.net.Uri.parse(i.uri)).size(2400)
            .apply { val e = i.edit(); if (!e.isIdentity) transformations(CropTransformation(e.rotation, e.crop)) }.build()
    }
    val outReq = remember(i.id) { ImageRequest.Builder(ctx).data(File(i.outPath!!)).size(2400).build() }
    val layer: Modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
    Box(Modifier.fillMaxSize().onSizeChanged { box = it }.clipToBounds().pointerInput(Unit) {
        // Pinch to zoom, drag to pan. Both images share one transform, so they stay aligned.
        detectTransformGestures { centroid, pan, zoom, _ ->
            val ns = (scale * zoom).coerceIn(1f, 8f)
            val c = Offset(centroid.x - size.width / 2f, centroid.y - size.height / 2f)
            var o = c - (c - offset) * (ns / scale) + pan
            val mx = size.width * (ns - 1) / 2f; val my = size.height * (ns - 1) / 2f
            o = Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
            scale = ns; offset = if (ns == 1f) Offset.Zero else o
        }
    }) {
        AsyncImage(outReq, "Optimized", layer, contentScale = ContentScale.Fit)
        Box(Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * frac) { this@drawWithContent.drawContent() } }) {
            AsyncImage(origReq, "Original", layer, contentScale = ContentScale.Fit)
        }
        Text("Original  ${fmtBytes(i.srcBytes)}", color = Color.White, style = MaterialTheme.typography.labelMedium, modifier = Modifier.align(Alignment.TopStart).padding(8.dp).background(Color(0x99000000)).padding(4.dp))
        Text("Optimized  ${fmtBytes(i.outBytes)}", color = Color.White, style = MaterialTheme.typography.labelMedium, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).background(Color(0x99000000)).padding(4.dp))
        Text("Pinch to zoom · drag to pan · drag the handle to compare", color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp).background(Color(0x99000000)).padding(4.dp))
        if (box.width > 0) {
            val handleHalf = with(androidx.compose.ui.platform.LocalDensity.current) { 22.dp.roundToPx() }
            Box(
                Modifier.offset { IntOffset((box.width * frac).roundToInt() - handleHalf, 0) }.width(44.dp).fillMaxHeight()
                    .draggable(rememberDraggableState { d -> frac = ((frac * box.width + d) / box.width).coerceIn(0f, 1f) }, Orientation.Horizontal)
            ) {
                Box(Modifier.align(Alignment.Center).width(2.dp).fillMaxHeight().background(Color.White))
                Box(Modifier.align(Alignment.Center).size(36.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.SwapHoriz, null, tint = Color.DarkGray)
                }
            }
        }
    }
}
