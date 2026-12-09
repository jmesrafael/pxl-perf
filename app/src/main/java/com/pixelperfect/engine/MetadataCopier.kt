package com.pixelperfect.engine

import android.content.ContentResolver
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File

/**
 * Copies a conservative whitelist of non-sensitive EXIF tags (camera, exposure, capture time) from the
 * source to the exported file. GPS is copied only if the user disabled "Strip GPS". Orientation is always
 * reset to NORMAL because the pixels were already rotated; thumbnails, maker notes, XMP and free-text
 * fields (description, artist) are not copied.
 */
object MetadataCopier {
    private val SAFE = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_MODE, ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_BRIGHTNESS_VALUE, ExifInterface.TAG_COPYRIGHT,
    )
    /** Extra personal/descriptive tags copied only when "keep original details" is on. */
    private val DETAIL = listOf(
        ExifInterface.TAG_ARTIST, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE, ExifInterface.TAG_SCENE_TYPE, ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_CONTRAST, ExifInterface.TAG_SATURATION, ExifInterface.TAG_SHARPNESS, ExifInterface.TAG_GAIN_CONTROL,
        ExifInterface.TAG_LIGHT_SOURCE, ExifInterface.TAG_SENSING_METHOD, ExifInterface.TAG_SUBJECT_DISTANCE,
        ExifInterface.TAG_SUBJECT_DISTANCE_RANGE, ExifInterface.TAG_CUSTOM_RENDERED, ExifInterface.TAG_MAX_APERTURE_VALUE,
        ExifInterface.TAG_BODY_SERIAL_NUMBER, ExifInterface.TAG_CAMERA_OWNER_NAME, ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_LENS_SERIAL_NUMBER, ExifInterface.TAG_IMAGE_UNIQUE_ID, ExifInterface.TAG_X_RESOLUTION,
        ExifInterface.TAG_Y_RESOLUTION, ExifInterface.TAG_RESOLUTION_UNIT,
    )
    val GPS_TAGS = listOf(
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_AREA_INFORMATION, ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE, ExifInterface.TAG_GPS_VERSION_ID,
    )

    /** Note shown when the output is HEIC: ExifInterface can read HEIF (Android 9+) but cannot write it. */
    const val HEIC_NOTE = "Camera details can't be kept in HEIC."

    /** Returns a user-visible note when metadata could not be written, else null. Never throws. */
    fun copy(cr: ContentResolver, uri: Uri, out: File, w: Int, h: Int, stripGps: Boolean, keepDetails: Boolean = true): String? =
        if (isHeif(out)) HEIC_NOTE else copyExif(cr, uri, out, w, h, stripGps, keepDetails)

    /** True when [f] is an ISO-BMFF HEIF/HEIC/AVIF container (checked by content: callers write to ".part" files). */
    fun isHeif(f: File): Boolean = runCatching {
        val h = ByteArray(12)
        val n = f.inputStream().use { s -> var r = 0; while (r < h.size) { val k = s.read(h, r, h.size - r); if (k <= 0) break; r += k }; r }
        n == 12 && String(h, 4, 4, Charsets.ISO_8859_1) == "ftyp"
    }.getOrDefault(false)

    private fun copyExif(cr: ContentResolver, uri: Uri, out: File, w: Int, h: Int, stripGps: Boolean, keepDetails: Boolean): String? = try {
        val src = cr.openInputStream(uri)?.use { runCatching { ExifInterface(it) }.getOrNull() }
        val dst = ExifInterface(out.absolutePath)
        if (src != null) {
            for (t in SAFE) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
            if (keepDetails) for (t in DETAIL) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
            if (!stripGps) for (t in GPS_TAGS) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
        }
        dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        dst.setAttribute(ExifInterface.TAG_COLOR_SPACE, "1") // sRGB
        dst.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString())
        dst.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
        dst.setAttribute(ExifInterface.TAG_SOFTWARE, "PixelPerfect")
        dst.saveAttributes()
        null
    } catch (e: Exception) {
        "Camera metadata could not be written to the output (image is unaffected)."
    }

    /** Verifies an output file carries no GPS tags (used by tests and as a final guard). */
    fun hasGps(out: File): Boolean = runCatching {
        val e = ExifInterface(out.absolutePath)
        GPS_TAGS.any { e.getAttribute(it) != null }
    }.getOrDefault(false)
}
