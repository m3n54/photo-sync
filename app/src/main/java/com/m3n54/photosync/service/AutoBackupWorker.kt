package com.m3n54.photosync.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.PendingQueueFilter

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val authManager: GoogleAuthManager,
    private val syncItemDao: SyncItemDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val syncRunCoordinator: SyncRunCoordinator
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        BackupNotificationHelper.createChannel(applicationContext)
        val notification = BackupNotificationHelper.buildProgressNotification(
            context = applicationContext,
            text = "Auto-backup berjalan...",
            progress = 0,
            max = 0,
            isRunning = true
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                BackupNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(BackupNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        if (!authManager.isSignedIn()) return Result.success()
        if (!MediaPermissionsHelper.hasMediaPermissions(applicationContext)) return Result.success()

        if (!BackupProgressBus.tryAcquire()) {
            return if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
        }

        var handedOffToCoordinator = false
        return try {
            val settings = prefsStore.currentSettings()
            val media = mediaCacheRepo.refresh(force = true)
            val records = syncItemDao.getAll()
            val queue = PendingQueueFilter.selectPendingItems(media, records, settings)
            if (queue.isEmpty()) {
                return Result.success()
            }

            runCatching { setForeground(getForegroundInfo()) }
            handedOffToCoordinator = true
            val lastProgress = syncRunCoordinator.runWithExistingLock(queue)

            when {
                lastProgress.stoppedByUser -> Result.success()
                lastProgress.authRequired -> Result.success()
                lastProgress.failedCount > 0 && lastProgress.completedCount == 0 -> {
                    if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
                }
                else -> Result.success()
            }
        } finally {
            if (!handedOffToCoordinator) {
                BackupProgressBus.release()
            }
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 3
    }
}
