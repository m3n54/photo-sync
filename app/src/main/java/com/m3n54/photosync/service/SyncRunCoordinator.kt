package com.m3n54.photosync.service

import android.content.Context
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AlbumResolver
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.SyncEngine
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncRunCoordinator(
    private val appContext: Context,
    private val tokenProvider: AuthTokenProvider,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosRemoteGateway,
    private val progressBus: BackupProgressBus
) {
    suspend fun recoverStaleUploadingRows() {
        syncItemDao.resetStaleStatus(
            fromStatus = SyncStatus.UPLOADING,
            toStatus = SyncStatus.PENDING,
            updatedAt = System.currentTimeMillis()
        )
    }

    /**
     * Executes a sync run assuming the caller already holds a generation from
     * [BackupProgressBus.tryAcquireForBackup] or [BackupProgressBus.tryAcquireGeneration].
     * Always recovers stale uploading rows and releases [BackupProgressBus] in `finally`.
     */
    suspend fun runWithExistingLock(
        queue: List<LocalMediaItem>,
        expectedEpoch: Long = tokenProvider.currentEpoch(),
        expectedBusGeneration: Long = progressBus.currentGeneration(),
        albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder,
        onProgressUpdate: (SyncProgress) -> Unit = {}
    ): SyncProgress {
        val startEpoch = expectedEpoch
        val busGeneration = expectedBusGeneration
        var lastProgress = SyncProgress()
        val resolver = AlbumResolver(
            folderAlbumDao = folderAlbumDao,
            apiClient = apiClient,
            canPersist = { tokenProvider.currentEpoch() == startEpoch }
        )
        val engine = SyncEngine(
            tokenProvider = tokenProvider,
            syncItemDao = syncItemDao,
            albumResolver = resolver,
            apiClient = apiClient,
            shouldCommitPartialBatchOnCancel = { tokenProvider.currentEpoch() == startEpoch }
        )
        try {
            if (queue.isNotEmpty() &&
                tokenProvider.currentEpoch() == startEpoch &&
                progressBus.currentGeneration() == busGeneration
            ) {
                if (progressBus.isStopRequested()) {
                    lastProgress = SyncProgress(
                        isRunning = false,
                        totalCount = queue.size,
                        stoppedByUser = true
                    )
                    if (progressBus.updateIfGeneration(busGeneration, lastProgress)) {
                        BackupNotificationHelper.notifyProgressIfPermitted(appContext, lastProgress)
                        onProgressUpdate(lastProgress)
                    }
                } else {
                    val initialRunning = SyncProgress(
                        isRunning = true,
                        totalCount = queue.size
                    )
                    if (progressBus.updateIfGeneration(busGeneration, initialRunning)) {
                        lastProgress = initialRunning
                        onProgressUpdate(initialRunning)
                    }
                    coroutineScope {
                        val syncJob = launch {
                            engine.syncItems(queue, albumTarget = albumTarget) { progress ->
                                if (tokenProvider.currentEpoch() == startEpoch) {
                                    val adjusted = if (!progress.isRunning && progressBus.isStopRequested()) {
                                        progress.copy(stoppedByUser = true)
                                    } else {
                                        progress
                                    }
                                    if (progressBus.updateIfGeneration(busGeneration, adjusted)) {
                                        lastProgress = adjusted
                                        BackupNotificationHelper.notifyProgressIfPermitted(appContext, adjusted)
                                        onProgressUpdate(adjusted)
                                    }
                                }
                            }
                        }
                        progressBus.registerStopTarget(syncJob)
                        try {
                            syncJob.join()
                        } finally {
                            progressBus.clearStopTarget(syncJob)
                        }
                    }
                    if (
                        progressBus.isStopRequested() &&
                        !lastProgress.stoppedByUser &&
                        tokenProvider.currentEpoch() == startEpoch
                    ) {
                        val stopped = lastProgress.copy(
                            isRunning = false,
                            totalCount = queue.size,
                            currentFileName = "",
                            currentBytesUploaded = 0L,
                            currentBytesTotal = 0L,
                            stoppedByUser = true
                        )
                        if (progressBus.updateIfGeneration(busGeneration, stopped)) {
                            lastProgress = stopped
                            BackupNotificationHelper.notifyProgressIfPermitted(appContext, stopped)
                            onProgressUpdate(stopped)
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    if (tokenProvider.currentEpoch() == startEpoch &&
                        progressBus.currentGeneration() == busGeneration
                    ) {
                        runCatching { recoverStaleUploadingRows() }
                    }
                } finally {
                    progressBus.releaseIfGeneration(busGeneration)
                }
            }
        }
        return lastProgress
    }
}
