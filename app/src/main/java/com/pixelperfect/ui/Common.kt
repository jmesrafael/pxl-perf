package com.pixelperfect.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import coil.transform.Transformation
import com.pixelperfect.engine.EditSpec
import com.pixelperfect.engine.Geometry
import com.pixelperfect.engine.NormRect
import java.util.Locale
import kotlin.math.roundToInt

fun fmtBytes(b: Long): String = when {
    b >= 1_048_576 -> String.format(Locale.US, "%.2f MB", b / 1_048_576.0)
    b >= 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
    else -> "$b B"
}

fun fmtPct(v: Double) = String.format(Locale.US, "%.1f%%", v)

/** Applies the user's rotation + crop to a Coil-decoded (already EXIF-upright) bitmap for previews. */
class CropTransformation(private val rotation: Int, private val crop: NormRect?) : Transformation {
    override val cacheKey: String = "crop-$rotation-$crop"
    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        var b = input
        if (rotation % 360 != 0) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        crop?.let {
            val l = (it.l * b.width).roundToInt().coerceIn(0, b.width - 1)
            val t = (it.t * b.height).roundToInt().coerceIn(0, b.height - 1)
            val r = (it.r * b.width).roundToInt().coerceIn(l + 1, b.width)
            val bt = (it.b * b.height).roundToInt().coerceIn(t + 1, b.height)
            b = Bitmap.createBitmap(b, l, t, r - l, bt - t)
        }
        return b
    }
}

@Composable
fun Thumb(model: Any, modifier: Modifier = Modifier, edit: EditSpec? = null, px: Int = 320, scale: ContentScale = ContentScale.Crop) {
    val ctx = LocalContext.current
    val req = ImageRequest.Builder(ctx).data(model).size(px)
        .apply { if (edit != null && !edit.isIdentity) transformations(CropTransformation(edit.rotation, edit.crop)) }
        .build()
    AsyncImage(req, null, modifier.clip(RoundedCornerShape(8.dp)), contentScale = scale)
}

/** Upright (EXIF-corrected) preview bitmap for the crop screen. */
object PreviewLoader {
    fun load(ctx: android.content.Context, uri: Uri, maxDim: Int, orientation: Int, isHeif: Boolean): Bitmap? {
        val cr = ctx.contentResolver
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= maxDim) s *= 2
        val raw = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) } ?: return null
        val a = Geometry.exifAffine(if (isHeif) 1 else orientation, raw.width, raw.height)
        if (a.a == 1.0 && a.d == 1.0 && a.b == 0.0 && a.c == 0.0) return raw
        val m = Matrix().apply { setValues(floatArrayOf(a.a.toFloat(), a.b.toFloat(), 0f, a.c.toFloat(), a.d.toFloat(), 0f, 0f, 0f, 1f)) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, false)
    }
}

@Composable
fun SectionTitle(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
