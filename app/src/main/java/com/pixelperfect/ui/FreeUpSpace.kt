package com.pixelperfect.ui

import android.app.Activity
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixelperfect.data.DeleteTarget
import com.pixelperfect.data.ItemEntity
import com.pixelperfect.data.Status
import com.pixelperfect.data.markOriginalsDeleted
import com.pixelperfect.data.prepareOriginalDelete
import com.pixelperfect.engine.ProcessOptions
import com.pixelperfect.engine.SaveLocation
import kotlinx.coroutines.launch

/**
 * Optional "Free up space" action on the Results screen: deletes the ORIGINAL photos whose optimized copies are already
 * in the gallery. The repository re-checks every photo (see OriginalCleanup.kt) and Android asks for confirmation
 * itself. Renders nothing below Android 11 or when no candidate is left.
 */
@Composable
fun FreeUpSpaceCard(vm: MainViewModel, jobId: Long, items: List<ItemEntity>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = vm.repo.db.dao()
    val job by remember(jobId) { dao.jobFlow(jobId) }.collectAsStateWithLifecycle(null)
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    // "itemId|uri" of the targets handed to Android; saveable so a rotation during the system dialog doesn't lose them.
    var pending by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }

    // Registered unconditionally (before any early return) so a result can't arrive at an unregistered launcher.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val sent = pending
        pending = null
        if (res.resultCode != Activity.RESULT_OK) {
            Toast.makeText(ctx, "Originals kept", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            busy = true
            try {
                val targets = sent.orEmpty().mapNotNull { s ->
                    val id = s.substringBefore('|').toLongOrNull() ?: return@mapNotNull null
                    val item = dao.item(id) ?: return@mapNotNull null
                    DeleteTarget(item, android.net.Uri.parse(s.substringAfter('|')))
                }
                val n = vm.repo.markOriginalsDeleted(targets)
                val ids = targets.map { it.item.id }.toSet()
                val freed = dao.items(jobId).filter { it.id in ids && it.origDeleted }.sumOf { it.srcBytes }
                val msg = if (n > 0) "Deleted $n original${if (n == 1) "" else "s"} · freed ~${fmtBytes(freed)}"
                else "Couldn't confirm that the originals were deleted"
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    if (Build.VERSION.SDK_INT < 30) return
    val candidates = items.filter { it.status == Status.DONE && it.savedUri != null && !it.noGain && !it.origDeleted }
    if (candidates.isEmpty() && note == null) return

    val saveTo = job?.let { ProcessOptions.fromJson(it.optionsJson).saveTo } ?: SaveLocation.APP_FOLDER
    val folder = if (saveTo == SaveLocation.SAME_FOLDER) "the same folders (or Pictures/PixelPerfect)" else "Pictures/PixelPerfect"
    val n = candidates.size
    val photos = if (n == 1) "1 original photo" else "$n original photos"

    fun start() {
        busy = true
        note = null
        scope.launch {
            try {
                val prep = vm.repo.prepareOriginalDelete(candidates)
                val request = prep.request
                val skippedText = if (prep.skipped > 0 && prep.reasons.isNotEmpty())
                    "${prep.skipped} skipped: ${prep.reasons.first()}" else null
                if (request != null && prep.targets.isNotEmpty()) {
                    note = skippedText
                    pending = ArrayList(prep.targets.map { "${it.item.id}|${it.uri}" })
                    try {
                        launcher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                    } catch (e: Exception) {
                        pending = null
                        Toast.makeText(ctx, "Couldn't open Android's delete confirmation", Toast.LENGTH_LONG).show()
                    }
                    skippedText?.let { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() }
                } else {
                    val why = prep.reasons.firstOrNull() ?: "nothing to delete"
                    note = "Nothing was deleted: $why"
                    Toast.makeText(ctx, "Nothing was deleted: $why", Toast.LENGTH_LONG).show()
                }
            } finally {
                busy = false
            }
        }
    }

    if (candidates.isNotEmpty() || note != null) {
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
            Column(Modifier.padding(14.dp)) {
                if (candidates.isNotEmpty()) {
                    Text("Free up space — delete $photos", style = MaterialTheme.typography.titleMedium)
                    Text("Up to ~${fmtBytes(candidates.sumOf { it.srcBytes })}. The optimized copies stay in your gallery. Android will ask you to confirm.",
                        style = MaterialTheme.typography.bodySmall)
                }
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.padding(top = 4.dp)) }
                if (candidates.isNotEmpty()) {
                    OutlinedButton(onClick = { confirm = true }, enabled = !busy, modifier = Modifier.padding(top = 8.dp)) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Delete, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Delete originals")
                    }
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            icon = { Icon(Icons.Default.Delete, null) },
            title = { Text("Delete the originals?") },
            text = {
                Text("This removes the $photos from your phone. The smaller copies saved in $folder stay. " +
                    "Photos that only exist in the cloud can't be deleted. Any photo that can't be checked is left alone.")
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; start() }) { Text("Delete originals", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
