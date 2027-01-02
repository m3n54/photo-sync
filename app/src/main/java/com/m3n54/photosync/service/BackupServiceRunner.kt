package com.m3n54.photosync.service

import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

interface BackupServiceRunner {
    val dispatcher: CoroutineDispatcher

    suspend fun execute(
        targetIds: Set<Long>,
        acquiredGeneration: Long,
        albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder,
        requestedEpoch: Long? = null,
        onBeforeCoordinator: () -> Unit,
        onRunningProgress: () -> Unit
    ): Boolean
}

interface BackupServiceHost {
    fun backupProgressBus(): BackupProgressBus
    fun backupServiceRunner(): BackupServiceRunner
}

class DefaultBackupServiceRunner(
    private val accountDataCleaner: AccountDataCleaner,
    private val authManager: GoogleAuthManager,
    private val mediaRepo: MediaStoreRepository,
    private val syncItemDao: SyncItemDao,
    private val syncRunCoordinator: SyncRunCoordinator,
    private val progressBus: BackupProgressBus,
    override val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : BackupServiceRunner {

    override suspend fun execute(
        targetIds: Set<Long>,
        acquiredGeneration: Long,
        albumTarget: BackupAlbumTarget,
        requestedEpoch: Long?,
        onBeforeCoordinator: () -> Unit,
        onRunningProgress: () -> Unit
    ): Boolean {
        accountDataCleaner.awaitStartupClean(heldBusGeneration = acquiredGeneration)
        val currentEpoch = authManager.currentEpoch()
        if ((requestedEpoch != null && currentEpoch != requestedEpoch) ||
            !authManager.isSignedIn() ||
            progressBus.currentGeneration() != acquiredGeneration
        ) {
            return false
        }
        val selectedMedia = mediaRepo.loadMediaByIds(targetIds)
        if (authManager.currentEpoch() != currentEpoch ||
            !authManager.isSignedIn() ||
            progressBus.currentGeneration() != acquiredGeneration
        ) {
            return false
        }
        val index = DuplicateIndex.from(
            records = syncItemDao.getByIds(targetIds.toList()),
            extraSyncedBucketFingerprints = syncItemDao.getSyncedBucketFingerprints()
        )
        val queue = selectedMedia.filter {
            !DuplicateChecker.isAlreadySynced(it, index)
        }
        onBeforeCoordinator()
        syncRunCoordinator.runWithExistingLock(
            queue = queue,
            expectedEpoch = currentEpoch,
            expectedBusGeneration = acquiredGeneration,
            albumTarget = albumTarget,
            onProgressUpdate = { progress ->
                if (progress.isRunning) {
                    onRunningProgress()
                }
            }
        )
        return queue.isNotEmpty()
    }
}
