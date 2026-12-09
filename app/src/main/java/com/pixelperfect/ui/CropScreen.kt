package com.pixelperfect.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixelperfect.engine.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.hypot

private const val HANDLE_DP = 32f

/** Crop: drag inside to move, drag a corner to resize, pinch to zoom the crop window. Coordinates are normalised to the upright image, so EXIF is respected. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CropScreen(vm: MainViewModel, index: Int, onClose: () -> Unit) {
    val images by vm.images.collectAsStateWithLifecycle()
    val img = images.getOrNull(index)
    if (img == null) { LaunchedEffect(Unit) { onClose() }; return }
    val ctx = LocalContext.current
    var base by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(img.uri) { base = withContext(Dispatchers.IO) { PreviewLoader.load(ctx, img.uri, 1600, img.orientation, img.isHeif) } }
    var rotation by remember { mutableIntStateOf(img.edit.rotation) }
    var choice by remember { mutableStateOf(if (img.edit.crop != null) AspectChoice.FREE else AspectChoice.ORIGINAL) }
    var rect by remember { mutableStateOf(img.edit.crop ?: NormRect(0f, 0f, 1f, 1f)) }
    val shown = remember(base, rotation) {
        base?.let { if (rotation % 360 == 0) it else Bitmap.createBitmap(it, 0, 0, it.width, it.height, Matrix().apply { postRotate(rotation.toFloat()) }, true) }
    }
    val dims = Geometry.build(if (img.isHeif) 1 else img.orientation, rotation, img.width, img.height).let { it.finalW to it.finalH }
    val ratio = choice.ratio(dims.first, dims.second)

    fun pick(c: AspectChoice, w: Int = dims.first, h: Int = dims.second) {
        choice = c
        rect = if (c == AspectChoice.FREE) rect else CropMath.initial(c.ratio(w, h), w, h)
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Crop  ${index + 1}/${images.size}") },
            navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Cancel") } },
            actions = {
                IconButton(onClick = {
                    rotation = (rotation + 90) % 360
                    val t = Geometry.build(if (img.isHeif) 1 else img.orientation, rotation, img.width, img.height)
                    pick(choice, t.finalW, t.finalH)
                    if (choice == AspectChoice.FREE) rect = NormRect(0f, 0f, 1f, 1f)
                }) { Icon(Icons.AutoMirrored.Filled.RotateRight, "Rotate 90°") }
                IconButton(onClick = {
                    rotation = 0; choice = AspectChoice.ORIGINAL; rect = NormRect(0f, 0f, 1f, 1f)
                }) { Icon(Icons.Default.Refresh, "Reset") }
            })
    }, bottomBar = {
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.navigationBarsPadding().padding(vertical = 8.dp)) {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AspectChoice.entries) { c -> FilterChip(choice == c, { pick(c) }, { Text(c.label) }) }
                }
                val px = "${(rect.w * dims.first).toInt()} × ${(rect.h * dims.second).toInt()} px"
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(px, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (images.size > 1 && choice != AspectChoice.FREE && choice != AspectChoice.ORIGINAL)
                        TextButton(onClick = { vm.applyRatioToAll(choice) }) { Text("Apply ratio to all") }
                    Button(onClick = {
                        val full = rect.l <= 0.002f && rect.t <= 0.002f && rect.r >= 0.998f && rect.b >= 0.998f
                        vm.setEdit(img.uri, EditSpec(rotation, if (full) null else rect)); onClose()
                    }) { Text("Done") }
                }
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            val bmp = shown
            if (bmp == null) CircularProgressIndicator(Modifier.align(Alignment.Center)) else {
                val handlePx = with(androidx.compose.ui.platform.LocalDensity.current) { HANDLE_DP.dp.toPx() }
                val curRatio by rememberUpdatedState(ratio)
                val curDims by rememberUpdatedState(dims)
                Canvas(Modifier.fillMaxSize().pointerInput(bmp) {
                    val area = fit(size, bmp)
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val corner = hitCorner(rect, area, down.position, handlePx)
                        do {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.size >= 2) {
                                val zoom = ev.calculateZoom(); val pan = ev.calculatePan()
                                var r = rect
                                if (zoom != 1f) r = CropMath.scale(r, 1f / zoom)
                                rect = CropMath.move(r, pan.x / area.width, pan.y / area.height)
                            } else if (pressed.size == 1) {
                                val c = pressed[0]
                                if (corner >= 0) {
                                    rect = CropMath.dragCorner(rect, corner, (c.position.x - area.left) / area.width, (c.position.y - area.top) / area.height, curRatio, curDims.first, curDims.second)
                                } else {
                                    val d = c.positionChange()
                                    rect = CropMath.move(rect, d.x / area.width, d.y / area.height)
                                }
                            }
                            ev.changes.forEach(PointerInputChange::consume)
                        } while (ev.changes.any { it.pressed })
                    }
                }) {
                    val a = fit(IntSize(size.width.toInt(), size.height.toInt()), bmp)
                    drawImage(bmp.asImageBitmap(), dstOffset = IntOffset(a.left.toInt(), a.top.toInt()), dstSize = IntSize(a.width.toInt(), a.height.toInt()))
                    val cl = a.left + rect.l * a.width; val ct = a.top + rect.t * a.height
                    val cr = a.left + rect.r * a.width; val cb = a.top + rect.b * a.height
                    val dim = Color(0x99000000)
                    drawRect(dim, Offset(a.left, a.top), Size(a.width, ct - a.top))
                    drawRect(dim, Offset(a.left, cb), Size(a.width, a.bottom - cb))
                    drawRect(dim, Offset(a.left, ct), Size(cl - a.left, cb - ct))
                    drawRect(dim, Offset(cr, ct), Size(a.right - cr, cb - ct))
                    drawRect(Color.White, Offset(cl, ct), Size(cr - cl, cb - ct), style = Stroke(2.dp.toPx()))
                    val g = Stroke(1.dp.toPx())
                    for (i in 1..2) {
                        val x = cl + (cr - cl) * i / 3; val y = ct + (cb - ct) * i / 3
                        drawLine(Color(0x88FFFFFF), Offset(x, ct), Offset(x, cb), g.width)
                        drawLine(Color(0x88FFFFFF), Offset(cl, y), Offset(cr, y), g.width)
                    }
                    for (p in listOf(Offset(cl, ct), Offset(cr, ct), Offset(cl, cb), Offset(cr, cb))) {
                        drawCircle(Color.White, 9.dp.toPx(), p); drawCircle(Color(0xFF1B4F72), 6.dp.toPx(), p)
                    }
                }
            }
        }
    }
}

/** Image rectangle fitted inside [size] with a small margin. */
private fun fit(size: IntSize, bmp: Bitmap): Rect {
    val m = 24f
    val aw = size.width - 2 * m; val ah = size.height - 2 * m
    val s = minOf(aw / bmp.width, ah / bmp.height)
    val w = bmp.width * s; val h = bmp.height * s
    val l = (size.width - w) / 2; val t = (size.height - h) / 2
    return Rect(l, t, l + w, t + h)
}

private fun hitCorner(r: NormRect, a: Rect, p: Offset, radius: Float): Int {
    val pts = listOf(
        Offset(a.left + r.l * a.width, a.top + r.t * a.height), Offset(a.left + r.r * a.width, a.top + r.t * a.height),
        Offset(a.left + r.l * a.width, a.top + r.b * a.height), Offset(a.left + r.r * a.width, a.top + r.b * a.height),
    )
    var best = -1; var bd = radius
    pts.forEachIndexed { i, c -> val d = hypot(c.x - p.x, c.y - p.y); if (d <= bd) { bd = d; best = i } }
    return best
}
