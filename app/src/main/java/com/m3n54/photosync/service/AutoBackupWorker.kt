package com.m3n54.photosync.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.m3n54.photosync.R
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.PendingQueueFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val authManager: GoogleAuthManager,
    private val syncItemDao: SyncItemDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val syncRunCoordinator: SyncRunCoordinator,
    private val progressBus: BackupProgressBus,
    private val onBeforeReadDb: suspend () -> Unit = {},
    private val onBeforeReadDbWithGeneration: (suspend (Long) -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        BackupNotificationHelper.createChannel(applicationContext)
        val notification = BackupNotificationHelper.buildProgressNotification(
            context = applicationContext,
            text = applicationContext.getString(R.string.notif_auto_backup_running),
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
        if (!MediaPermissionsHelper.hasMediaPermissions(applicationContext)) return Result.success()

        val acquiredGeneration = progressBus.tryAcquireGeneration()
            ?: return if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
        val workerJob = currentCoroutineContext().job
        progressBus.registerStopTarget(workerJob)

        var handedOffToCoordinator = false
        return try {
            val genHook = onBeforeReadDbWithGeneration
            if (genHook != null) {
                genHook(acquiredGeneration)
            } else {
                onBeforeReadDb()
            }
            val expectedEpoch = authManager.currentEpoch()
            val isSignedIn = withContext(ioDispatcher) { authManager.isSignedIn() }
            if (!isSignedIn ||
                authManager.currentEpoch() != expectedEpoch ||
                progressBus.currentGeneration() != acquiredGeneration
            ) {
                return Result.success()
            }

            val settings = prefsStore.currentSettings()
            val media = mediaCacheRepo.refresh(force = true)
            if (authManager.currentEpoch() != expectedEpoch ||
                !withContext(ioDispatcher) { authManager.isSignedIn() } ||
                progressBus.currentGeneration() != acquiredGeneration
            ) {
                return Result.success()
            }
            val records = syncItemDao.getGalleryRecords()
            val queue = PendingQueueFilter.selectPendingItemsFromRecords(media, records, settings)
            if (queue.isEmpty()) {
                return Result.success()
            }

            progressBus.updateIfGeneration(
                acquiredGeneration,
                com.m3n54.photosync.domain.SyncProgress(isRunning = true, totalCount = queue.size)
            )
            try {
                setForeground(getForegroundInfo())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Foreground promotion may be denied in background; continue work
            }
            progressBus.clearStopTarget(workerJob)
            handedOffToCoordinator = true
            val lastProgress = syncRunCoordinator.runWithExistingLock(
                queue = queue,
                expectedEpoch = expectedEpoch,
                expectedBusGeneration = acquiredGeneration
            )

            when {
                lastProgress.stoppedByUser -> Result.success()
                lastProgress.authRequired -> Result.success()
                lastProgress.failedCount > 0 && lastProgress.completedCount == 0 -> {
                    if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
                }
                else -> Result.success()
            }
        } finally {
            progressBus.clearStopTarget(workerJob)
            if (!handedOffToCoordinator) {
                progressBus.releaseIfGeneration(acquiredGeneration)
            }
            mediaCacheRepo.clearIfUnused()
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 3
    }
}
