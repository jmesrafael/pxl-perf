package com.pixelperfect.engine

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.Locale

/**
 * Whether this device can write HEIC through androidx HeifWriter: Android 9+ (MediaMuxer HEIF output) and a
 * hardware encoder for either the dedicated HEIC image MIME ("image/vnd.android.heic", tried first by
 * HeifWriter) or HEVC video ("video/hevc", HeifWriter's fallback). The probe result is cached; repeated runtime
 * encode failures switch it off for the rest of the process so a broken codec doesn't slow down every photo.
 * Never throws.
 */
object HeicSupport {
    private const val MIME_HEIC = "image/vnd.android.heic"
    private const val MIME_HEVC = "video/hevc"
    private const val MAX_FAILURES = 2

    @Volatile private var cached: Boolean? = null
    @Volatile private var failures = 0

    fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        if (failures >= MAX_FAILURES) return false
        cached?.let { return it }
        val ok = try { probe() } catch (t: Throwable) { false }
        cached = ok
        return ok
    }

    /** Called by the engine after a HEIC encode failed or timed out. */
    internal fun reportFailure() { failures++ }

    /** Called by the engine after a successful HEIC encode (failures must be consecutive to disable HEIC). */
    internal fun reportSuccess() { failures = 0 }

    @RequiresApi(28)
    private fun probe(): Boolean {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in infos) {
            if (!info.isEncoder || !isHardware(info)) continue
            for (type in info.supportedTypes) {
                val t = type.lowercase(Locale.US)
                if (t != MIME_HEIC && t != MIME_HEVC) continue
                val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: continue
                // HeifWriter needs the encoder to accept 512x512 grid tiles (or the full image for small ones).
                val video = caps.videoCapabilities
                if (video == null || video.isSizeSupported(512, 512)) return true
            }
        }
        return false
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isSoftwareOnly
        val n = info.name.lowercase(Locale.US)
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("omx.ffmpeg.") || n.contains(".sw."))
    }
}
