package com.pixelperfect.engine

import org.json.JSONObject

enum class OutputFormat(val label: String) {
    JPEG("JPEG"), WEBP("WebP"), HEIC("HEIC"), AUTO("Auto (smallest)")
}

/**
 * Quality presets. SSIM thresholds are on a luma, 8x8-window scale (see [Ssim]); they are
 * engineering starting points, not guarantees of visual transparency.
 *
 * @param ssimThreshold  minimum mean SSIM the chosen encode must reach
 * @param minTileSsim    worst-tile SSIM floor: catches local damage (faces, text) that a mean hides
 * @param qualityFloor   lowest encoder quality the quality-first search may use
 * @param hardSsim       absolute SSIM floor target-size mode will never go below
 */
enum class CompressionMode(
    val label: String,
    val blurb: String,
    val ssimThreshold: Double,
    val minTileSsim: Double,
    val qualityFloor: Int,
    val hardSsim: Double,
) {
    // Order = order shown in the UI (smallest file first). Enum names are persisted, so don't rename them.
    MAXIMUM("Smallest file", "Smallest size. Fine detail can look slightly softer if you zoom in.", 0.960, 0.900, 70, 0.940),
    BALANCED("Balanced", "Medium size. Looks almost the same as the original.", 0.975, 0.930, 78, 0.955),
    HIGH("Best quality", "Bigger files. Looks the same as the original.", 0.985, 0.950, 84, 0.970);

    companion object {
        const val QUALITY_CEIL = 95
        const val QUALITY_MAX = 98
    }
}

/** Where saved copies go in the gallery. */
enum class SaveLocation(val label: String, val blurb: String) {
    APP_FOLDER("PixelPerfect folder", "A separate \"PixelPerfect\" album, so the new photos are easy to find."),
    SAME_FOLDER("Same folder as the original", "Next to the original photo. If that folder can't be used, the PixelPerfect folder is used instead.")
}

/** How the saved file is named. */
enum class NamePattern(val label: String, val example: String) {
    SUFFIX("Add \"_pp\" to the name", "photo_pp.jpg"),
    KEEP("Keep the original name", "photo.jpg"),
    DATE("Add today's date", "photo_2026-12-09.jpg")
}

enum class ResizePreset(val label: String, val maxDim: Int?) {
    INSTAGRAM("Instagram (1080 px)", 1080),
    FACEBOOK_X("Facebook / X (2048 px)", 2048),
    WHATSAPP("WhatsApp (1600 px)", 1600),
    ORIGINAL("Original dimensions", null),
    CUSTOM("Custom", null)
}

data class ProcessOptions(
    val preset: ResizePreset = ResizePreset.FACEBOOK_X,
    val customMaxDim: Int = 1920,
    val mode: CompressionMode = CompressionMode.MAXIMUM,
    val format: OutputFormat = OutputFormat.JPEG,
    /** Optional maximum output size in bytes. */
    val targetBytes: Long? = null,
    val stripGps: Boolean = true,
    /** Copy the original EXIF details (camera, lens, description, dates...) and keep the original date on the saved file. */
    val keepDetails: Boolean = true,
    /** Where the finished photos are saved in the gallery. Originals are never changed or deleted. */
    val saveTo: SaveLocation = SaveLocation.APP_FOLDER,
    val naming: NamePattern = NamePattern.SUFFIX,
    /** Place the photo on a 3:4 canvas (blurred background) so the whole photo shows in Instagram's 3:4 profile grid. */
    val padGrid: Boolean = false,
) {
    /** Instagram limits the *width* (1080 px) rather than the longest edge, so portraits keep the full 1080 px. */
    val limitByWidth: Boolean get() = preset == ResizePreset.INSTAGRAM

    /** Instagram re-compresses every upload, so its preset keeps quality high instead of chasing file size. */
    val qualityFloor: Int get() = if (preset == ResizePreset.INSTAGRAM) maxOf(mode.qualityFloor, INSTAGRAM_MIN_QUALITY) else mode.qualityFloor

    /** Longest-edge limit in pixels, or null for "no resizing". */
    val maxDimension: Int? get() = if (preset == ResizePreset.CUSTOM) customMaxDim.coerceIn(16, 20000) else preset.maxDim

    fun toJson(): String = JSONObject().apply {
        put("preset", preset.name); put("custom", customMaxDim); put("mode", mode.name)
        put("format", format.name); put("target", targetBytes ?: -1L); put("stripGps", stripGps); put("keep", keepDetails); put("saveTo", saveTo.name); put("naming", naming.name); put("pad", padGrid)
    }.toString()

    companion object {
        const val INSTAGRAM_MIN_QUALITY = 92

        fun fromJson(s: String): ProcessOptions = runCatching {
            val o = JSONObject(s)
            ProcessOptions(
                preset = enumOr(o.optString("preset"), ResizePreset.FACEBOOK_X),
                customMaxDim = o.optInt("custom", 1920),
                mode = enumOr(o.optString("mode"), CompressionMode.MAXIMUM),
                format = enumOr(o.optString("format"), OutputFormat.JPEG),
                targetBytes = o.optLong("target", -1L).takeIf { it > 0 },
                stripGps = o.optBoolean("stripGps", true),
                keepDetails = o.optBoolean("keep", true),
                saveTo = enumOr(o.optString("saveTo"), SaveLocation.APP_FOLDER),
                naming = enumOr(o.optString("naming"), NamePattern.SUFFIX),
                padGrid = o.optBoolean("pad", false),
            )
        }.getOrDefault(ProcessOptions())

        private inline fun <reified E : Enum<E>> enumOr(name: String, def: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: def
    }
}

/** Rectangle in normalised (0..1) coordinates of the *displayed* (EXIF-corrected, rotated) image. */
data class NormRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
}

/** User edits for one image. Applied only when exporting; originals are never touched. */
data class EditSpec(val rotation: Int = 0, val crop: NormRect? = null) {
    val isIdentity get() = rotation % 360 == 0 && crop == null
}

enum class ErrorKind(val message: String) {
    UNSUPPORTED("This image format is not supported on this device."),
    CORRUPT("The image is damaged or could not be decoded."),
    MISSING("The source photo is no longer available. Select it again."),
    PERMISSION("Access to this photo was lost. Select it again."),
    TOO_LARGE("The image is too large for this device's memory. Try a smaller size preset."),
    STORAGE_FULL("Not enough storage space to save the result."),
    ENCODE("Encoding the result failed."),
    INVALID_CROP("The crop area is invalid. Reset the crop and try again."),
    UNKNOWN("Unexpected error while processing this image.")
}

class ProcessingException(val kind: ErrorKind, detail: String? = null, cause: Throwable? = null) :
    Exception(detail?.let { "${kind.message} ($it)" } ?: kind.message, cause)

enum class OutFormat(val mime: String, val ext: String, val label: String) {
    JPEG("image/jpeg", "jpg", "JPEG"),
    WEBP_LOSSY("image/webp", "webp", "WebP"),
    WEBP_LOSSLESS("image/webp", "webp", "WebP (lossless)"),
    HEIC("image/heic", "heic", "HEIC")
}

data class SourceInfo(
    val mime: String?,
    val width: Int,
    val height: Int,
    val orientation: Int,
    val bytes: Long,
    val isHeif: Boolean,
    val ultraHdr: Boolean,
    val wideGamutOrHdr: Boolean,
    /** Best-known capture/modified time of the source in epoch ms (EXIF, then file metadata), 0 if unknown. */
    val dateMs: Long = 0,
) {
    /** EXIF orientation is trusted for JPEG/PNG/WebP; HEIF decoders already apply container rotation. */
    val effectiveOrientation get() = if (isHeif) 1 else orientation
}

data class ProcessResult(
    val file: java.io.File,
    val width: Int,
    val height: Int,
    val format: OutFormat,
    val bytes: Long,
    val quality: Int,
    val ssim: Double,
    val minTileSsim: Double,
    val qualityPassed: Boolean,
    val targetReached: Boolean?,
    val notes: List<String>,
    val srcWidth: Int,
    val srcHeight: Int,
    val srcBytes: Long,
    val durationMs: Long,
    val dateMs: Long = 0,
)
