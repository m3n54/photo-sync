package com.m3n54.photosync.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.PendingQueueFilter
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val authManager: GoogleAuthManager,
    private val syncItemDao: SyncItemDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val syncRunCoordinator: SyncRunCoordinator,
    private val disposeAuthOnFinish: Boolean = false
) : CoroutineWorker(appContext, params) {

    // Temporary default WorkManager constructor removed once AppContainer.workerFactory is wired in Task 11.
    constructor(appContext: Context, params: WorkerParameters) : this(
        appContext = appContext,
        params = params,
        deps = DefaultWorkerDeps.create(appContext)
    )

    private constructor(
        appContext: Context,
        params: WorkerParameters,
        deps: DefaultWorkerDeps
    ) : this(
        appContext = appContext,
        params = params,
        authManager = deps.authManager,
        syncItemDao = deps.db.syncItemDao(),
        prefsStore = SyncPreferencesStore.getInstance(appContext),
        mediaCacheRepo = deps.mediaCacheRepo,
        syncRunCoordinator = deps.coordinator,
        disposeAuthOnFinish = true
    )

    private class DefaultWorkerDeps(
        val db: SyncDatabase,
        val authManager: GoogleAuthManager,
        val mediaCacheRepo: MediaCacheRepository,
        val coordinator: SyncRunCoordinator
    ) {
        companion object {
            fun create(context: Context): DefaultWorkerDeps {
                val app = context.applicationContext
                val db = SyncDatabase.getInstance(app)
                val http = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(180, TimeUnit.SECONDS)
                    .readTimeout(300, TimeUnit.SECONDS)
                    .build()
                val auth = GoogleAuthManager(app, EncryptedAuthStore(app), http)
                val mediaCache = MediaCacheRepository(MediaStoreRepository(app.contentResolver))
                val coordinator = SyncRunCoordinator(
                    appContext = app,
                    tokenProvider = auth,
                    syncItemDao = db.syncItemDao(),
                    folderAlbumDao = db.folderAlbumDao(),
                    apiClient = PhotosApiClient(http, app.contentResolver)
                )
                return DefaultWorkerDeps(db, auth, mediaCache, coordinator)
            }
        }
    }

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
        return try {
            if (!authManager.isSignedIn()) return Result.success()
            if (!MediaPermissionsHelper.hasMediaPermissions(applicationContext)) return Result.success()

            if (!BackupProgressBus.tryAcquire()) {
                return if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
            }

            var handedOffToCoordinator = false
            try {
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
        } finally {
            if (disposeAuthOnFinish) authManager.dispose()
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 3
    }
}
