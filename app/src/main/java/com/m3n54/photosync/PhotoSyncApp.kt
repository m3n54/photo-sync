package com.m3n54.photosync

import android.app.Application
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.memory.MemoryCache
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.di.AppContainer
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupNotificationHelper
import com.m3n54.photosync.service.BackupProgressBus
import com.m3n54.photosync.service.BackupServiceHost
import com.m3n54.photosync.service.BackupServiceRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PhotoSyncApp : Application(), ImageLoaderFactory, Configuration.Provider, BackupServiceHost {

    val container: AppContainer by lazy { AppContainer(this) }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun backupProgressBus(): BackupProgressBus = container.progressBus

    override fun backupServiceRunner(): BackupServiceRunner = container.backupServiceRunner

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(container.workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        BackupNotificationHelper.createChannel(this)
        // Warm up SharedPreferences on IO in parallel with Activity launch.
        appScope.launch {
            runCatching { container.warmPreferences() }
        }
        appScope.launch {
            runCatching {
                container.authManager.refreshSession()
            }
            runCatching {
                container.accountDataCleaner.ensureStartupClean()
            }
            runCatching {
                ApkInstallerHelper.clearOrphanedPartFiles(
                    context = this@PhotoSyncApp,
                    minAgeMs = ORPHAN_PART_MIN_AGE_MS
                )
            }
            runCatching {
                val gen = container.progressBus.tryAcquireGeneration()
                if (gen != null) {
                    try {
                        container.syncRunCoordinator.recoverStaleUploadingRows()
                    } finally {
                        container.progressBus.releaseIfGeneration(gen)
                    }
                }
            }
            runCatching {
                val settings = container.currentSyncSettings()
                if (settings.autoBackupEnabled) {
                    AutoBackupScheduler.syncSchedule(this@PhotoSyncApp, settings)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            container.trimMediaCacheIfUnused(forceClear = level >= TRIM_MEMORY_BACKGROUND)
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    private companion object {
        const val ORPHAN_PART_MIN_AGE_MS = 10L * 60L * 1000L
    }
}
