package com.pixelperfect.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixelperfect.work.CameraWatchWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "Optimize new camera photos automatically" (opt-in) for the Default-settings screen. */
@Composable
fun AutoOptimizeSection(vm: MainViewModel) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val enabled by vm.settings.autoOptimize.collectAsStateWithLifecycle(initialValue = false)
    var hasPermission by remember { mutableStateOf(CameraWatchWorker.hasPermission(app)) }
    var denied by remember { mutableStateOf(false) }
    /** Starts watching from now (never the backlog), arms the watcher and runs one scan. */
    fun turnOn() {
        denied = false
        scope.launch {
            vm.settings.setAutoOptimize(true, restartScan = true)
            withContext(Dispatchers.IO) { CameraWatchWorker.enable(app) }
        }
    }

    // Re-check when coming back (e.g. from the system settings page). If access was just given back while the setting
    // is on, re-arm the watcher (it stops itself while access is missing).
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = CameraWatchWorker.hasPermission(app)
        if (now && !hasPermission && enabled) turnOn()
        hasPermission = now
    }

    fun turnOff() {
        scope.launch {
            vm.settings.setAutoOptimize(false)
            withContext(Dispatchers.IO) { CameraWatchWorker.disable(app) }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) turnOn() else denied = true
    }

    SectionTitle("New camera photos")
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("Optimize new camera photos automatically", modifier = Modifier.weight(1f))
        Switch(checked = enabled && hasPermission, onCheckedChange = { on ->
            when {
                !on -> turnOff()
                CameraWatchWorker.hasPermission(app) -> { hasPermission = true; turnOn() }
                else -> permLauncher.launch(CameraWatchWorker.readPermission)
            }
        })
    }
    Text(
        "Uses your saved settings. New photos from your camera are shrunk in the background and saved to your gallery. Originals are never changed.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "It only runs when Android allows background work (not on low battery), so photos may be processed a little while after you take them. Photos you already have are not touched.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary,
        modifier = Modifier.padding(top = 4.dp),
    )

    val needsAccess = denied || (enabled && !hasPermission)
    if (needsAccess) {
        Card(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(
                    "To find new camera photos, PixelPerfect needs access to all your photos. Without it, automatic optimizing stays off. " +
                        "If Android offers \"Select photos\", choose \"Allow all\" instead.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Text("Open app settings") }
            }
        }
    }
}
