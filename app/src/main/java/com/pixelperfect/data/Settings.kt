package com.pixelperfect.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.pixelperfect.engine.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.store by preferencesDataStore("settings")

/** Persistent default options (DataStore). */
class Settings(private val ctx: Context) {
    private val PRESET = stringPreferencesKey("preset")
    private val CUSTOM = intPreferencesKey("custom")
    // "mode_v2": the default became MAXIMUM; the old "mode" value is deliberately ignored so everyone gets it once.
    private val MODE = stringPreferencesKey("mode_v2")
    private val FORMAT = stringPreferencesKey("format")
    private val TARGET_KB = longPreferencesKey("target_kb")
    private val STRIP = booleanPreferencesKey("strip_gps")
    private val KEEP = booleanPreferencesKey("keep_details")
    private val SAVE_TO = stringPreferencesKey("save_to")
    private val NAMING = stringPreferencesKey("naming")

    val options: Flow<ProcessOptions> = ctx.store.data.map { p ->
        val d = ProcessOptions()
        ProcessOptions(
            preset = ResizePreset.entries.firstOrNull { it.name == p[PRESET] } ?: d.preset,
            customMaxDim = p[CUSTOM] ?: d.customMaxDim,
            mode = CompressionMode.entries.firstOrNull { it.name == p[MODE] } ?: d.mode,
            format = OutputFormat.entries.firstOrNull { it.name == p[FORMAT] } ?: d.format,
            targetBytes = p[TARGET_KB]?.takeIf { it > 0 }?.times(1024),
            stripGps = p[STRIP] ?: d.stripGps,
            keepDetails = p[KEEP] ?: d.keepDetails,
            saveTo = SaveLocation.entries.firstOrNull { it.name == p[SAVE_TO] } ?: d.saveTo,
            naming = NamePattern.entries.firstOrNull { it.name == p[NAMING] } ?: d.naming,
        )
    }

    // ---- Auto-optimize new camera photos (opt-in). See work/CameraWatchWorker.
    private val AUTO = booleanPreferencesKey("auto_optimize")
    private val AUTO_ENABLED_AT = longPreferencesKey("auto_enabled_at_sec")
    private val AUTO_LAST_SCAN = longPreferencesKey("auto_last_scan_sec")
    private val AUTO_IDS = stringPreferencesKey("auto_submitted_ids")

    /** Watcher state read once per run. */
    data class AutoState(val enabled: Boolean, val enabledAtSec: Long, val lastScanSec: Long, val submittedIds: List<Long>)

    val autoOptimize: Flow<Boolean> = ctx.store.data.map { it[AUTO] ?: false }

    /**
     * Turns the camera watcher on/off. Turning it on (again) moves the scan start to "now", so neither the existing
     * library nor photos taken while it was off are processed. Scheduling the work is the caller's job
     * ([com.pixelperfect.work.CameraWatchWorker.enable] / disable). [restartScan] also moves the start to "now" when it
     * was already on (e.g. media access was revoked and given back: photos from the gap are not processed).
     */
    suspend fun setAutoOptimize(on: Boolean, restartScan: Boolean = false) {
        ctx.store.edit {
            val was = it[AUTO] ?: false
            it[AUTO] = on
            if (on && (!was || restartScan)) {
                val now = System.currentTimeMillis() / 1000
                it[AUTO_ENABLED_AT] = now
                it[AUTO_LAST_SCAN] = now
            }
        }
    }

    suspend fun autoState(): AutoState {
        val p = ctx.store.data.first()
        val enabledAt = p[AUTO_ENABLED_AT] ?: 0L
        return AutoState(
            enabled = p[AUTO] ?: false,
            enabledAtSec = enabledAt,
            lastScanSec = maxOf(p[AUTO_LAST_SCAN] ?: enabledAt, enabledAt),
            submittedIds = p[AUTO_IDS].orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() },
        )
    }

    /** Records a finished scan: [lastScanSec] never moves backwards; the id list keeps the newest [MAX_AUTO_IDS]. */
    suspend fun recordAutoScan(lastScanSec: Long, newIds: Collection<Long>) {
        ctx.store.edit {
            val cur = it[AUTO_LAST_SCAN] ?: 0L
            it[AUTO_LAST_SCAN] = maxOf(cur, lastScanSec)
            if (newIds.isNotEmpty()) {
                val old = it[AUTO_IDS].orEmpty().split(',').mapNotNull { s -> s.trim().toLongOrNull() }
                it[AUTO_IDS] = (old + newIds).distinct().takeLast(MAX_AUTO_IDS).joinToString(",")
            }
        }
    }

    companion object { const val MAX_AUTO_IDS = 500 }

    suspend fun save(o: ProcessOptions) {
        ctx.store.edit {
            it[PRESET] = o.preset.name; it[CUSTOM] = o.customMaxDim; it[MODE] = o.mode.name
            it[FORMAT] = o.format.name; it[TARGET_KB] = (o.targetBytes ?: 0) / 1024; it[STRIP] = o.stripGps; it[KEEP] = o.keepDetails; it[SAVE_TO] = o.saveTo.name; it[NAMING] = o.naming.name
        }
    }
}
