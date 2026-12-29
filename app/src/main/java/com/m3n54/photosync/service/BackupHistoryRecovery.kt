package com.m3n54.photosync.service

import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteMediaMatcher
import com.m3n54.photosync.domain.RetryPolicy
import kotlinx.coroutines.CancellationException

sealed interface BackupRecoveryResult {
    data class Recovered(val remoteCount: Int, val recoveredCount: Int) : BackupRecoveryResult
    data object Busy : BackupRecoveryResult
    data object AuthRequired : BackupRecoveryResult
    data class Failed(val message: String?) : BackupRecoveryResult
}

/**
 * Rebuilds local backup status from media already uploaded by this app.
 *
 * Recovered rows are marked SYNCED with `contentSha256 = null`, so they are never
 * eligible for Free Up Space (no verified content proof) but are skipped by future backups.
 */
class BackupHistoryRecovery(
    private val tokenProvider: AuthTokenProvider,
    private val apiClient: PhotosRemoteGateway,
    private val loadLocalMedia: suspend () -> List<LocalMediaItem>,
    private val syncItemDao: SyncItemDao,
    private val progressBus: BackupProgressBus,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    suspend fun recover(): BackupRecoveryResult {
        val generation = progressBus.tryAcquireGeneration() ?: return BackupRecoveryResult.Busy
        try {
            val startEpoch = tokenProvider.currentEpoch()
            val remote = try {
                tokenProvider.withFreshAccessToken { token ->
                    retryPolicy.execute { apiClient.listAppMediaItems(token) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: AuthExpiredException) {
                return BackupRecoveryResult.AuthRequired
            } catch (err: Exception) {
                return BackupRecoveryResult.Failed(err.message)
            }
            if (tokenProvider.currentEpoch() != startEpoch) return BackupRecoveryResult.AuthRequired
            if (remote.isEmpty()) return BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0)

            val local = loadLocalMedia()
            val records = syncItemDao.getByIds(local.map { it.mediaStoreId })
            val index = DuplicateIndex.from(
                records = records,
                extraSyncedBucketFingerprints = syncItemDao.getSyncedBucketFingerprints()
            )
            val candidates = local.filter { !DuplicateChecker.isAlreadySynced(it, index) }
            val matches = RemoteMediaMatcher.findMatches(candidates, remote)
            if (matches.isEmpty()) {
                return BackupRecoveryResult.Recovered(remoteCount = remote.size, recoveredCount = 0)
            }
            if (tokenProvider.currentEpoch() != startEpoch) return BackupRecoveryResult.AuthRequired

            val now = nowMillis()
            val entities = candidates.mapNotNull { item ->
                val remoteItem = matches[item.mediaStoreId] ?: return@mapNotNull null
                SyncedItemEntity(
                    mediaStoreId = item.mediaStoreId,
                    fingerprint = item.fingerprint,
                    bucketName = item.bucketName,
                    mimeType = item.mimeType,
                    sizeBytes = item.sizeBytes,
                    status = SyncStatus.SYNCED,
                    googleMediaItemId = remoteItem.id,
                    googleAlbumId = null,
                    errorMessage = null,
                    updatedAt = now,
                    contentSha256 = null
                )
            }
            syncItemDao.upsertAll(entities)
            return BackupRecoveryResult.Recovered(remoteCount = remote.size, recoveredCount = entities.size)
        } finally {
            progressBus.releaseIfGeneration(generation)
        }
    }
}
