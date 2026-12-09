package com.pixelperfect

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.pixelperfect.data.AppDb
import com.pixelperfect.data.Repository
import com.pixelperfect.data.Settings
import com.pixelperfect.work.CameraWatchWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class PixelPerfectApp : Application(), ImageLoaderFactory {
    lateinit var repo: Repository
    lateinit var settings: Settings

    override fun onCreate() {
        super.onCreate()
        repo = Repository(this, AppDb.create(this))
        settings = Settings(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { repo.recover() }
            // Auto-optimize camera photos: re-arm the watcher if it was lost (idempotent; no scan is started here).
            runCatching {
                if (settings.autoOptimize.first() && CameraWatchWorker.hasPermission(this@PixelPerfectApp))
                    CameraWatchWorker.ensureScheduled(this@PixelPerfectApp)
            }
        }
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this).crossfade(false).build()
}
