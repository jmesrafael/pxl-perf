package com.pixelperfect.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pixelperfect.update.InstallResult
import com.pixelperfect.update.UpdateConfig
import com.pixelperfect.update.UpdateInfo
import com.pixelperfect.update.Updater
import kotlinx.coroutines.launch

private const val PREFS = "updates"
private const val DAY_MS = 24L * 3600 * 1000

/**
 * App-update card. Checks quietly at most once a day when the app opens. [manual] = always show the version and a
 * "Check for updates" button (Home and Settings); otherwise the card only appears when a newer version exists.
 * The only thing sent is a plain GET of version.json – no data about you or your photos.
 */
@Composable
fun UpdateCard(manual: Boolean) {
    if (UpdateConfig.URL.isBlank()) return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val installed = remember { Updater.installedCode(ctx) }
    var info by remember { mutableStateOf<UpdateInfo?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }

    suspend fun doCheck(userAsked: Boolean) {
        busy = true; status = if (userAsked) "Checking…" else null
        val r = Updater.check()
        busy = false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("lastCheck", System.currentTimeMillis()).apply()
        info = r?.takeIf { Updater.isNewer(it, installed) }
        status = when {
            !userAsked -> null
            r == null -> "Couldn't check. Are you online?"
            info == null -> "You have the latest version."
            else -> null
        }
    }

    LaunchedEffect(Unit) {
        val last = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("lastCheck", 0)
        if (System.currentTimeMillis() - last > DAY_MS) doCheck(false)
    }

    val i = info
    if (i == null && !manual) return
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            if (i != null) {
                Text("Update available: version ${i.versionName}", style = MaterialTheme.typography.titleSmall)
                if (i.notes.isNotBlank()) Text(i.notes, style = MaterialTheme.typography.bodySmall)
                val p = progress
                if (p != null) LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().padding(top = 8.dp))
                Button(enabled = !busy, modifier = Modifier.padding(top = 8.dp), onClick = {
                    scope.launch {
                        busy = true; progress = 0f; status = null
                        try {
                            val f = Updater.download(ctx, i) { progress = it }
                            progress = null
                            if (Updater.install(ctx, f) == InstallResult.NeedsPermission)
                                Toast.makeText(ctx, "Allow PixelPerfect to install apps, then tap Update again.", Toast.LENGTH_LONG).show()
                        } catch (e: Exception) {
                            progress = null; status = "Update failed: ${e.message}"
                        }
                        busy = false
                    }
                }) { Text(if (busy) "Downloading…" else "Download & install") }
            } else {
                Text("Version ${runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""}", style = MaterialTheme.typography.titleSmall)
                OutlinedButton(enabled = !busy, onClick = { scope.launch { doCheck(true) } }, modifier = Modifier.padding(top = 8.dp)) { Text("Check for updates") }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
        }
    }
}
