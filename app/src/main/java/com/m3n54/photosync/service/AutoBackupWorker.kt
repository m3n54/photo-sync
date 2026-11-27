package com.m3n54.photosync.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.SyncEngineFactory
import com.m3n54.photosync.domain.SyncProgress

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val authManager = GoogleAuthManager(applicationContext, EncryptedAuthStore(applicationContext))
        if (!authManager.isSignedIn()) return Result.success()
        if (!MediaPermissionsHelper.hasMediaPermissions(applicationContext)) return Result.success()

        val settings = SyncPreferencesStore.getInstance(applicationContext).currentSettings()
        val media = MediaStoreRepository(applicationContext.contentResolver).loadAllMedia()
        val records = SyncDatabase.getInstance(applicationContext).syncItemDao().getAll()
        val queue = PendingQueueFilter.selectPendingItems(media, records, settings)
        if (queue.isEmpty()) return Result.success()

        if (!BackupProgressBus.tryAcquire()) {
            return Result.retry()
        }

        var lastProgress = SyncProgress()
        return try {
            val engine = SyncEngineFactory.create(applicationContext)
            engine.syncItems(queue) { progress ->
                lastProgress = progress
                BackupProgressBus.update(progress)
                BackupNotificationHelper.notifyProgressIfPermitted(applicationContext, progress)
            }
            when {
                lastProgress.authRequired -> Result.success()
                lastProgress.failedCount > 0 && lastProgress.completedCount == 0 -> Result.retry()
                else -> Result.success()
            }
        } finally {
            BackupProgressBus.release()
        }
    }
}
