package com.pixelperfect.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Where the app looks for new versions (https only): the `version.json` attached to the LATEST release of the
 * public releases repo. GitHub redirects "latest/download/<file>" to that release's file. While this is blank the whole
 * update feature stays hidden. The releases repo only holds APKs + version.json; the source code repo stays private.
 */
object UpdateConfig {
    const val URL = "https://github.com/jmesrafael/pxl-perf-releases/releases/latest/download/version.json"
}

data class UpdateInfo(val versionCode: Int, val versionName: String, val apkUrl: String, val sha256: String, val notes: String)

sealed interface InstallResult {
    data object Started : InstallResult
    /** Android needs the user to allow "install unknown apps" for PixelPerfect once; the settings page was opened. */
    data object NeedsPermission : InstallResult
}

object Updater {
    /** Parses version.json. Returns null for anything incomplete, non-https, or malformed. */
    fun parse(json: String, baseUrl: String = UpdateConfig.URL): UpdateInfo? = runCatching {
        val o = JSONObject(json)
        val code = o.getInt("versionCode")
        val apk = o.getString("apkUrl").trim()
        // apkUrl may be relative to version.json ("PixelPerfect-debug.apk")
        val abs = if (baseUrl.isNotBlank()) URL(URL(baseUrl), apk).toString() else apk
        if (!abs.startsWith("https://")) return@runCatching null
        val sha = o.getString("sha256").trim().lowercase()
        if (!Regex("[0-9a-f]{64}").matches(sha)) return@runCatching null
        UpdateInfo(code, o.optString("versionName", code.toString()), abs, sha, o.optString("notes", ""))
    }.getOrNull()

    fun isNewer(info: UpdateInfo, installedCode: Long) = info.versionCode > installedCode

    fun installedCode(ctx: Context): Long =
        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    /** Fetches version.json. Null = no usable answer (offline, bad file); never throws. */
    suspend fun check(url: String = UpdateConfig.URL): UpdateInfo? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        runCatching {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 10_000; useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
            }
            try { if (c.responseCode != 200) null else parse(c.inputStream.bufferedReader().use { it.readText() }, url) } finally { c.disconnect() }
        }.getOrNull()
    }

    /** Downloads the APK into the app cache and verifies its SHA-256. Throws on any problem (the partial file is removed). */
    suspend fun download(ctx: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val out = File(dir, "PixelPerfect-${info.versionCode}.apk")
        val c = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 30_000 }
        try {
            if (c.responseCode != 200) error("Download failed (HTTP ${c.responseCode})")
            val total = c.contentLengthLong
            val md = MessageDigest.getInstance("SHA-256")
            var done = 0L
            c.inputStream.use { i -> out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = i.read(buf); if (n < 0) break
                    o.write(buf, 0, n); md.update(buf, 0, n); done += n
                    if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            } }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (got != info.sha256) error("The downloaded file is damaged (checksum mismatch)")
            out
        } catch (e: Throwable) { out.delete(); throw e } finally { c.disconnect() }
    }

    fun install(ctx: Context, apk: File): InstallResult {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return InstallResult.NeedsPermission
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return InstallResult.Started
    }
}
