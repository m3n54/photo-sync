package com.m3n54.photosync.service

import android.content.Context
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AlbumResolver
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.SyncEngine
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class SyncRunCoordinator(
    private val appContext: Context,
    private val tokenProvider: AuthTokenProvider,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosRemoteGateway
) {
    suspend fun recoverStaleUploadingRows() {
        syncItemDao.resetStaleStatus(
            fromStatus = SyncStatus.UPLOADING,
            toStatus = SyncStatus.PENDING,
            updatedAt = System.currentTimeMillis()
        )
    }

    /**
     * Executes a sync run assuming the caller already holds [BackupProgressBus.tryAcquire].
     * Always recovers stale uploading rows and releases [BackupProgressBus] in `finally`.
     */
    suspend fun runWithExistingLock(
        queue: List<LocalMediaItem>,
        onProgressUpdate: (SyncProgress) -> Unit = {}
    ): SyncProgress {
        val startEpoch = tokenProvider.currentEpoch()
        val busGeneration = BackupProgressBus.currentGeneration()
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
            apiClient = apiClient
        )
        try {
            if (queue.isNotEmpty()) {
                engine.syncItems(queue) { progress ->
                    if (tokenProvider.currentEpoch() == startEpoch) {
                        lastProgress = progress
                        BackupProgressBus.update(progress)
                        BackupNotificationHelper.notifyProgressIfPermitted(appContext, progress)
                        onProgressUpdate(progress)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    if (tokenProvider.currentEpoch() == startEpoch) {
                        runCatching { recoverStaleUploadingRows() }
                    }
                } finally {
                    BackupProgressBus.releaseIfGeneration(busGeneration)
                }
            }
        }
        return lastProgress
    }
}
