package com.pixelperfect.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import com.pixelperfect.data.Status
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixelperfect.engine.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

// ------------------------------------------------------------------ Home

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel, onSelect: () -> Unit, onSettings: () -> Unit, onOpenJob: (Long, String) -> Unit) {
    val recent by vm.recent.collectAsStateWithLifecycle(emptyList())
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) { vm.addUris(uris); onSelect() }
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("PixelPerfect") }, actions = {
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
        })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Modifier.fillMaxWidth().height(56.dp)) {
                Icon(Icons.Default.AddPhotoAlternate, null); Spacer(Modifier.width(8.dp)); Text("Select Photos")
            }
            Text("Everything happens on this device. Your original photos are never changed or deleted. Finished photos are saved straight to your gallery. You can also share photos to PixelPerfect from any gallery or editor.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
            UpdateCard(manual = false)
            SectionTitle("Recent optimizations")
            if (recent.isEmpty()) Text("Nothing yet – select some photos to start.", style = MaterialTheme.typography.bodyMedium)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(recent, key = { it.id }) { j ->
                    Card(Modifier.fillMaxWidth().clickable { onOpenJob(j.id, j.status) }) {
                        Column(Modifier.padding(12.dp)) {
                            Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(j.createdAt)), style = MaterialTheme.typography.titleSmall)
                            val saved = j.srcBytes - j.outBytes
                            val state = when (j.status) { Status.RUNNING, Status.QUEUED -> "Processing…"; Status.CANCELLED -> "Cancelled"; else -> "" }
                            Text("${j.done} of ${j.total} optimized" + (if (j.failed > 0) ", ${j.failed} failed" else "") + (if (state.isNotEmpty()) " · $state" else ""))
                            if (j.done > 0) Text("${fmtBytes(j.srcBytes)} → ${fmtBytes(j.outBytes)}  (saved ${fmtBytes(saved)}, ${fmtPct(if (j.srcBytes > 0) saved * 100.0 / j.srcBytes else 0.0)})", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}


// ------------------------------------------------------------- Selection

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionScreen(vm: MainViewModel, onBack: () -> Unit, onCrop: (Int) -> Unit, onNext: () -> Unit) {
    val images by vm.images.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { vm.addUris(it) }
    val notice by vm.notice.collectAsStateWithLifecycle()
    val usable = images.filter { it.problem == null }
    var ratioMenu by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Selected photos") },
                navigationIcon = { IconButton(onClick = { vm.clear(); onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Icon(Icons.Default.AddPhotoAlternate, "Add more") }
                    Box {
                        IconButton(onClick = { ratioMenu = true }, enabled = usable.isNotEmpty()) { Icon(Icons.Default.Crop, "Crop all") }
                        DropdownMenu(ratioMenu, { ratioMenu = false }) {
                            AspectChoice.entries.filter { it != AspectChoice.FREE }.forEach { c ->
                                DropdownMenuItem(text = { Text(if (c == AspectChoice.ORIGINAL) "No crop (all)" else "Crop all to ${c.label}") },
                                    onClick = { ratioMenu = false; vm.applyRatioToAll(c) })
                            }
                        }
                    }
                })
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${usable.size} photo${if (usable.size == 1) "" else "s"} selected", style = MaterialTheme.typography.titleSmall)
                        Text("Original total: " + fmtBytes(usable.sumOf { it.bytes }), style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = onNext, enabled = usable.isNotEmpty() && !loading) { Text("Next") }
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            LazyVerticalGrid(GridCells.Adaptive(150.dp), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(images, key = { it.uri.toString() }) { img ->
                    val idx = images.indexOf(img)
                    Card {
                        Box {
                            if (img.problem == null) Thumb(img.uri, Modifier.fillMaxWidth().aspectRatio(1f).clickable { onCrop(idx) }, img.edit)
                            else Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) { Icon(Icons.Default.BrokenImage, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.error) }
                            IconButton(onClick = { vm.remove(img.uri) }, Modifier.align(Alignment.TopEnd)) {
                                Icon(Icons.Default.Close, "Remove", tint = Color.White, modifier = Modifier.background(Color(0x99000000), CircleShape).padding(2.dp))
                            }
                            if (!img.edit.isIdentity) Icon(Icons.Default.Crop, "Edited", tint = Color.White, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color(0x99000000), CircleShape).padding(3.dp).size(16.dp))
                        }
                        Column(Modifier.padding(8.dp)) {
                            Text(img.name, maxLines = 1, style = MaterialTheme.typography.bodySmall)
                            if (img.problem != null) Text(img.problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                            else Text("${fmtBytes(img.bytes)} · ${img.width}×${img.height}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            notice?.let { n ->
                Surface(Modifier.align(Alignment.BottomCenter).padding(12.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(n, Modifier.weight(1f, false), style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = { vm.clearNotice() }) { Icon(Icons.Default.Close, "Dismiss") }
                    }
                }
            }
            if (images.isEmpty() && !loading) Text("No photos selected", Modifier.align(Alignment.Center))
        }
    }
}


// --------------------------------------------------------------- Options

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun OptionsScreen(vm: MainViewModel, startMode: Boolean, onBack: () -> Unit, onStarted: (Long) -> Unit) {
    var o by remember { mutableStateOf(vm.options.value) }
    LaunchedEffect(Unit) { o = vm.settings.options.first() }
    var targetText by remember(o.targetBytes) { mutableStateOf(o.targetBytes?.let { (it / 1024).toString() } ?: "") }
    var customText by remember(o.customMaxDim) { mutableStateOf(o.customMaxDim.toString()) }
    val scope = rememberCoroutineScope()
    var starting by remember { mutableStateOf(false) }
    fun update(n: ProcessOptions) { o = n; vm.saveOptions(n) }
    // Rough size prediction (only while choosing settings for real photos)
    val usableImgs = remember(startMode) { if (startMode) vm.images.value.filter { it.problem == null } else emptyList() }
    fun estimate(opts: ProcessOptions): Long = usableImgs.sumOf { img ->
        val (w, h) = img.displaySize
        val c = img.edit.crop
        val cw = Math.round(if (c != null) w * c.w else w.toFloat()).coerceAtLeast(1)
        val ch = Math.round(if (c != null) h * c.h else h.toFloat()).coerceAtLeast(1)
        SizeEstimator.estimate(cw, ch, img.bytes, opts)
    }
    val heicOk = remember { HeicSupport.isAvailable() }
    val start = {
        starting = true
        scope.launch { runCatching { vm.startJob(o) }.onSuccess { onStarted(it) }.onFailure { starting = false } }
        Unit
    }
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    Scaffold(topBar = {
        TopAppBar(title = { Text(if (startMode) "Optimization settings" else "Default settings") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }, bottomBar = {
        if (startMode) Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp)) {
                if (usableImgs.isNotEmpty()) Text("${fmtBytes(usableImgs.sumOf { it.bytes })} now → about ${fmtBytes(estimate(o))} after", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
                Button(onClick = {
                    if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS) else start()
                }, enabled = !starting, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Optimize ${vm.images.value.count { it.problem == null }} photos") }
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
            SectionTitle("Resize")
            ResizePreset.entries.forEach { p ->
                Row(Modifier.fillMaxWidth().clickable { update(o.copy(preset = p)) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(o.preset == p, { update(o.copy(preset = p)) }); Text(p.label)
                }
            }
            if (o.preset == ResizePreset.CUSTOM) OutlinedTextField(customText, { t ->
                customText = t.filter(Char::isDigit).take(5); customText.toIntOrNull()?.let { update(o.copy(customMaxDim = it.coerceIn(16, 20000))) }
            }, label = { Text("Longest side (px)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            Text("Presets are starting points, not guaranteed platform requirements. Photos are never enlarged.", style = MaterialTheme.typography.bodySmall)
            if (o.preset == ResizePreset.INSTAGRAM) {
                val outside = if (startMode) vm.instagramOutOfRange() else 0
                Text("Instagram: width is limited to 1080 px (portraits keep the full 1080 px). Quality stays high (≥ ${ProcessOptions.INSTAGRAM_MIN_QUALITY}) because Instagram re-compresses every upload – lower quality only stacks on top of its own loss. For the best result upload from instagram.com / the Instagram web app, not the app's photo picker.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Column(Modifier.weight(1f)) { Text("Fit the 3:4 profile grid"); Text("Puts each photo on a 3:4 canvas with a blurred background so nothing is cut off in your grid.", style = MaterialTheme.typography.bodySmall) }
                    Switch(o.padGrid, { update(o.copy(padGrid = it)) })
                }
                if (outside > 0 && !o.padGrid) {
                    var fixed by remember { mutableStateOf(false) }
                    if (!fixed) Card(Modifier.fillMaxWidth().padding(top = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("$outside photo${if (outside == 1) " is" else "s are"} outside Instagram's 1.91:1 – 3:4 range, so Instagram would force a crop.", style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { vm.fitInstagramRange(); fixed = true }) { Text("Crop them to the nearest allowed ratio") }
                        }
                    }
                }
            }

            SectionTitle("File size vs. quality")
            Text("A smaller file uses less storage but may lose a little fine detail. A bigger file keeps more detail.", style = MaterialTheme.typography.bodySmall)
            CompressionMode.entries.forEach { m ->
                Row(Modifier.fillMaxWidth().clickable { update(o.copy(mode = m)) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(o.mode == m, { update(o.copy(mode = m)) })
                    Column {
                        Text(m.label)
                        Text(m.blurb, style = MaterialTheme.typography.bodySmall)
                        if (usableImgs.isNotEmpty()) Text("About ${fmtBytes(estimate(o.copy(mode = m)))} in total", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                    }
                }
            }
            if (usableImgs.isNotEmpty()) Text("Sizes are estimates. Detailed or grainy photos come out bigger, simple ones smaller.", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 2.dp))

            SectionTitle("Output format")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutputFormat.entries.filter { it != OutputFormat.HEIC || heicOk || o.format == OutputFormat.HEIC }.forEach { f -> FilterChip(o.format == f, { update(o.copy(format = f)) }, { Text(f.label) }) }
            }
            Text(when (o.format) {
                OutputFormat.JPEG -> "Works everywhere. Transparent areas become white."
                OutputFormat.WEBP -> "Smaller files than JPEG and keeps transparency. Works in all current apps."
                OutputFormat.HEIC -> if (heicOk) "Smallest files (about 40% less than JPEG). Some older apps and websites can't open HEIC, and camera details can't be kept." else "This phone can't create HEIC files, so JPEG is used instead."
                OutputFormat.AUTO -> "Tries each format for every photo and keeps the smallest one that still looks good."
            }, style = MaterialTheme.typography.bodySmall)

            SectionTitle("Target file size (optional)")
            OutlinedTextField(targetText, { t ->
                targetText = t.filter(Char::isDigit).take(6)
                update(o.copy(targetBytes = targetText.toLongOrNull()?.takeIf { it > 0 }?.times(1024)))
            }, label = { Text("Maximum size per photo (KB) – blank = quality first") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
            Text("If a photo can't get that small without looking bad, PixelPerfect keeps the best quality it can and tells you.", style = MaterialTheme.typography.bodySmall)

            SectionTitle("Privacy & colour")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Strip GPS location"); Text("Other camera info (model, exposure, date) is kept.", style = MaterialTheme.typography.bodySmall) }
                Switch(o.stripGps, { update(o.copy(stripGps = it)) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Keep original details & dates"); Text("Camera, lens, description, capture date. The saved copy keeps the original date.", style = MaterialTheme.typography.bodySmall) }
                Switch(o.keepDetails, { update(o.copy(keepDetails = it)) })
            }
            SectionTitle("File name")
            NamePattern.entries.forEach { n ->
                Row(Modifier.fillMaxWidth().clickable { update(o.copy(naming = n)) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(o.naming == n, { update(o.copy(naming = n)) })
                    Column { Text(n.label); Text("Example: ${n.example}", style = MaterialTheme.typography.bodySmall) }
                }
            }

            SectionTitle("Save to")
            SaveLocation.entries.forEach { l ->
                Row(Modifier.fillMaxWidth().clickable { update(o.copy(saveTo = l)) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(o.saveTo == l, { update(o.copy(saveTo = l)) })
                    Column { Text(l.label); Text(l.blurb, style = MaterialTheme.typography.bodySmall) }
                }
            }
            Text("Finished photos go straight to your gallery. Your originals are never changed or deleted. PixelPerfect also keeps its own copy for 7 days in case you change your mind, then removes it (the gallery copy stays).", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            if (!startMode) AutoOptimizeSection(vm)
            if (!startMode) { SectionTitle("App updates"); UpdateCard(manual = true) }
            Text("Wide-gamut photos are converted to sRGB. HDR / Ultra HDR photos are exported as standard (SDR) images.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
            Spacer(Modifier.height(24.dp))
        }
    }
}
