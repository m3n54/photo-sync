package com.m3n54.photosync.service

import android.net.Uri
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteMediaInfo
import com.m3n54.photosync.domain.RemoteMediaMatch
import com.m3n54.photosync.domain.RemoteMediaMatcher
import com.m3n54.photosync.domain.RetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

sealed interface BackupRecoveryResult {
    data class Recovered(
        val remoteCount: Int,
        val recoveredCount: Int,
        val freeUpReadyCount: Int = 0
    ) : BackupRecoveryResult
    data object Busy : BackupRecoveryResult
    data object AuthRequired : BackupRecoveryResult
    data class Failed(val message: String?) : BackupRecoveryResult
}

data class BackupRecoveryEvent(
    val id: Long,
    val manual: Boolean,
    val result: BackupRecoveryResult
)

/**
 * Rebuilds local backup status from media already uploaded by this app and computes
 * local SHA-256 content hashes for unambiguous, strong-metadata matches so they become
 * eligible for Free Up Space while staying protected against post-recovery edits.
 *
 * Safety invariants:
 * - Never overwrites an existing SYNCED row whose fingerprint changed (in-place edit)
 *   unless its local SHA-256 still matches the previously verified `contentSha256`.
 * - Checks all claimed remote IDs across both SYNCED and LOCAL_DELETED rows so newly
 *   arrived files cannot hijack a previously deleted remote ID.
 * - Streams remote pages against pre-indexed local candidates to bound memory on large libraries.
 * - Requires strong metadata (matching positive dimensions on both sides + primary dateTaken match)
 *   before authorizing `contentSha256` for Free Up Space.
 */
class BackupHistoryRecovery(
    private val tokenProvider: AuthTokenProvider,
    private val apiClient: PhotosRemoteGateway,
    private val loadLocalMedia: suspend () -> List<LocalMediaItem>,
    private val syncItemDao: SyncItemDao,
    private val progressBus: BackupProgressBus,
    private val hashContent: suspend (Uri, onChunkRead: () -> Unit) -> String,
    private val hasMediaPermission: () -> Boolean = { true },
    private val onBeforeReadDb: suspend (heldBusGeneration: Long) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val _isRecovering = MutableStateFlow(false)
    val isRecovering: StateFlow<Boolean> = _isRecovering.asStateFlow()

    private val _lastEvent = MutableStateFlow<BackupRecoveryEvent?>(null)
    val lastEvent: StateFlow<BackupRecoveryEvent?> = _lastEvent.asStateFlow()

    private val eventSeq = AtomicLong(0L)
    private val pendingAfterPermission = AtomicBoolean(false)

    fun hasPendingRecoveryAfterPermission(): Boolean = pendingAfterPermission.get()

    fun clearPendingRecoveryAfterPermission() {
        pendingAfterPermission.set(false)
    }

    fun clearLastEvent(eventId: Long? = null) {
        val current = _lastEvent.value
        if (eventId == null || current?.id == eventId) {
            _lastEvent.compareAndSet(current, null)
        }
    }

    fun launchRecovery(scope: CoroutineScope, manual: Boolean): Boolean {
        if (_isRecovering.value) return false
        scope.launch {
            val result = try {
                recover()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                BackupRecoveryResult.Failed(err.message)
            }
            _lastEvent.value = BackupRecoveryEvent(
                id = eventSeq.incrementAndGet(),
                manual = manual,
                result = result
            )
        }
        return true
    }

    suspend fun recover(): BackupRecoveryResult = withContext(ioDispatcher) {
        val generation = progressBus.tryAcquireGeneration() ?: return@withContext BackupRecoveryResult.Busy
        val currentJob = coroutineContext[Job]
        if (currentJob != null) {
            progressBus.registerStopTarget(currentJob)
        }
        _isRecovering.value = true
        try {
            val startEpoch = tokenProvider.currentEpoch()
            onBeforeReadDb(generation)
            if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired

            // Check media permissions & local media BEFORE making any Google Photos API calls.
            if (!hasMediaPermission()) {
                pendingAfterPermission.set(true)
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = 0,
                    recoveredCount = 0,
                    freeUpReadyCount = 0
                )
            }
            val local = try {
                loadLocalMedia()
            } catch (_: SecurityException) {
                pendingAfterPermission.set(true)
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = 0,
                    recoveredCount = 0,
                    freeUpReadyCount = 0
                )
            }
            if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
            pendingAfterPermission.set(false)
            if (local.isEmpty()) {
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = 0,
                    recoveredCount = 0,
                    freeUpReadyCount = 0
                )
            }

            val records = if (local.size > FULL_SCAN_DB_THRESHOLD) {
                syncItemDao.getAll()
            } else {
                syncItemDao.getByIds(local.map { it.mediaStoreId })
            }
            val existingById = records.associateBy { it.mediaStoreId }

            val candidates = ArrayList<LocalMediaItem>(local.size)
            val metadataTouchUpdates = ArrayList<SyncedItemEntity>()
            val now = nowMillis()

            for (item in local) {
                coroutineContext.ensureActive()
                val existing = existingById[item.mediaStoreId]
                if (existing == null) {
                    candidates.add(item)
                    continue
                }
                if (existing.status == SyncStatus.LOCAL_DELETED && existing.fingerprint == item.fingerprint) {
                    continue
                }
                if (DuplicateChecker.isEligibleForFreeUp(item, existing)) {
                    continue
                }
                if (existing.status == SyncStatus.SYNCED && existing.fingerprint != item.fingerprint) {
                    // P0-1: In-place edited file. Never overwrite back to SYNCED via metadata matching.
                    // Only refresh fingerprint if the bytes are cryptographically identical to the backed-up SHA-256.
                    val expectedSha = existing.contentSha256?.takeIf { it.isNotBlank() }
                    if (expectedSha != null && !existing.googleMediaItemId.isNullOrBlank()) {
                        val actualSha = computeHashSafely(item.contentUri)
                        if (actualSha == expectedSha) {
                            metadataTouchUpdates.add(
                                existing.copy(
                                    fingerprint = item.fingerprint,
                                    bucketName = item.bucketName,
                                    mimeType = item.mimeType,
                                    sizeBytes = item.sizeBytes,
                                    updatedAt = now
                                )
                            )
                        }
                    }
                    continue
                }
                candidates.add(item)
            }

            var totalRecovered = 0
            var totalFreeUpReady = 0
            if (metadataTouchUpdates.isNotEmpty()) {
                if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
                syncItemDao.upsertAll(metadataTouchUpdates)
                totalRecovered += metadataTouchUpdates.size
                totalFreeUpReady += metadataTouchUpdates.size
            }

            if (candidates.isEmpty()) {
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = 0,
                    recoveredCount = totalRecovered,
                    freeUpReadyCount = totalFreeUpReady
                )
            }

            // Stream remote pages and keep ONLY remote items whose (fileName, mimeType) exists in local candidates.
            val candidateKeys = HashSet<String>(candidates.size)
            for (item in candidates) {
                candidateKeys.add(RemoteMediaMatcher.matchKey(item.displayName, item.mimeType))
            }
            val relevantRemote = ArrayList<RemoteMediaInfo>()
            val remoteCount = try {
                tokenProvider.withFreshAccessToken { token ->
                    retryPolicy.execute {
                        relevantRemote.clear()
                        apiClient.listAppMediaItemsPaged(token) { page ->
                            coroutineContext.ensureActive()
                            if (tokenProvider.currentEpoch() != startEpoch) {
                                throw AuthExpiredException("Sesi akun berubah saat pemulihan.")
                            }
                            for (remoteItem in page) {
                                if (RemoteMediaMatcher.matchKey(remoteItem.fileName, remoteItem.mimeType) in candidateKeys) {
                                    relevantRemote.add(remoteItem)
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: AuthExpiredException) {
                return@withContext BackupRecoveryResult.AuthRequired
            } catch (err: Exception) {
                return@withContext BackupRecoveryResult.Failed(err.message)
            }
            if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
            if (remoteCount == 0 || relevantRemote.isEmpty()) {
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = remoteCount,
                    recoveredCount = totalRecovered,
                    freeUpReadyCount = totalFreeUpReady
                )
            }

            val preferredRemoteIds = candidates.mapNotNull { item ->
                val existing = existingById[item.mediaStoreId]
                val remoteId = existing?.googleMediaItemId?.takeIf { it.isNotBlank() }
                if (existing != null && existing.fingerprint == item.fingerprint && remoteId != null) {
                    item.mediaStoreId to remoteId
                } else {
                    null
                }
            }.toMap()
            val matches = RemoteMediaMatcher.findDetailedMatches(candidates, relevantRemote, preferredRemoteIds)
            if (matches.isEmpty()) {
                return@withContext BackupRecoveryResult.Recovered(
                    remoteCount = remoteCount,
                    recoveredCount = totalRecovered,
                    freeUpReadyCount = totalFreeUpReady
                )
            }

            // P0-2: Load ALL claimed remote IDs across SYNCED and LOCAL_DELETED rows (including rows not in `local`).
            val claimedRows = syncItemDao.getClaimedRemoteMedia()
            val candidateIdSet = candidates.mapTo(HashSet(candidates.size)) { it.mediaStoreId }
            val externalHashesByRemoteId = HashMap<String, MutableSet<String>>()
            val externallyClaimedWithoutHash = HashSet<String>()
            for (claim in claimedRows) {
                if (claim.mediaStoreId in candidateIdSet && claim.status == SyncStatus.SYNCED) {
                    // This candidate's own prior row (e.g. null-hash backfill) should not block itself.
                    continue
                }
                val sha = claim.contentSha256?.takeIf { it.isNotBlank() }
                if (sha != null) {
                    externalHashesByRemoteId.getOrPut(claim.googleMediaItemId) { HashSet() }.add(sha)
                } else {
                    externallyClaimedWithoutHash.add(claim.googleMediaItemId)
                }
            }

            val matchedPairs = candidates.mapNotNull { item ->
                val match = matches[item.mediaStoreId] ?: return@mapNotNull null
                item to match
            }
            val claimCountByRemoteId = matchedPairs.groupingBy { it.second.remote.id }.eachCount()

            val uniquePairs = ArrayList<Pair<LocalMediaItem, RemoteMediaMatch>>(matchedPairs.size)
            val sharedByRemoteId = LinkedHashMap<String, MutableList<Pair<LocalMediaItem, RemoteMediaMatch>>>()
            for (pair in matchedPairs) {
                val remoteId = pair.second.remote.id
                val isUnique = claimCountByRemoteId[remoteId] == 1 &&
                    remoteId !in externallyClaimedWithoutHash &&
                    externalHashesByRemoteId[remoteId].isNullOrEmpty()
                if (isUnique) {
                    uniquePairs.add(pair)
                } else {
                    sharedByRemoteId.getOrPut(remoteId) { mutableListOf() }.add(pair)
                }
            }

            // Commit unique 1:1 matches in batches so Gallery updates smoothly without Room invalidation storms.
            for (chunk in uniquePairs.chunked(COMMIT_CHUNK_SIZE)) {
                coroutineContext.ensureActive()
                if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
                val entities = ArrayList<SyncedItemEntity>(chunk.size)
                for ((item, match) in chunk) {
                    coroutineContext.ensureActive()
                    val sha = if (match.hasStrongFreeUpMetadata) {
                        computeHashSafely(item.contentUri)
                    } else {
                        null
                    }
                    val entity = buildRecoveredEntity(
                        item = item,
                        remoteItem = match.remote,
                        existing = existingById[item.mediaStoreId],
                        verifiedSha = sha,
                        now = now
                    ) ?: continue
                    entities.add(entity)
                }
                if (entities.isNotEmpty()) {
                    if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
                    syncItemDao.upsertAll(entities)
                    totalRecovered += entities.size
                    totalFreeUpReady += entities.count { !it.contentSha256.isNullOrBlank() }
                }
            }

            // Evaluate shared-claim remote IDs per group:
            // Only mark Free-Up-ready if NOT claimed without hash externally, all items have strong metadata,
            // and all copies (including external SYNCED/LOCAL_DELETED claims) share 1 exact SHA-256.
            if (sharedByRemoteId.isNotEmpty()) {
                val sharedEntities = ArrayList<SyncedItemEntity>()
                for ((remoteId, group) in sharedByRemoteId) {
                    coroutineContext.ensureActive()
                    if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
                    val blockedByExternalUnknownHash = remoteId in externallyClaimedWithoutHash
                    val groupHashes = HashSet<String>(externalHashesByRemoteId[remoteId].orEmpty())
                    val hashedGroup = ArrayList<Triple<LocalMediaItem, RemoteMediaMatch, String?>>(group.size)
                    for ((item, match) in group) {
                        coroutineContext.ensureActive()
                        val sha = if (!blockedByExternalUnknownHash && match.hasStrongFreeUpMetadata) {
                            computeHashSafely(item.contentUri)
                        } else {
                            null
                        }
                        if (sha != null) groupHashes.add(sha)
                        hashedGroup.add(Triple(item, match, sha))
                    }
                    val allCopiesIdentical = !blockedByExternalUnknownHash &&
                        groupHashes.size == 1 &&
                        hashedGroup.all { it.third != null }
                    for ((item, match, sha) in hashedGroup) {
                        val verifiedSha = if (allCopiesIdentical) sha else null
                        val entity = buildRecoveredEntity(
                            item = item,
                            remoteItem = match.remote,
                            existing = existingById[item.mediaStoreId],
                            verifiedSha = verifiedSha,
                            now = now
                        ) ?: continue
                        sharedEntities.add(entity)
                    }
                }
                for (chunk in sharedEntities.chunked(COMMIT_CHUNK_SIZE)) {
                    coroutineContext.ensureActive()
                    if (tokenProvider.currentEpoch() != startEpoch) return@withContext BackupRecoveryResult.AuthRequired
                    syncItemDao.upsertAll(chunk)
                    totalRecovered += chunk.size
                    totalFreeUpReady += chunk.count { !it.contentSha256.isNullOrBlank() }
                }
            }

            BackupRecoveryResult.Recovered(
                remoteCount = remoteCount,
                recoveredCount = totalRecovered,
                freeUpReadyCount = totalFreeUpReady
            )
        } finally {
            _isRecovering.value = false
            if (currentJob != null) {
                progressBus.clearStopTarget(currentJob)
            }
            progressBus.releaseIfGeneration(generation)
        }
    }

    private suspend fun computeHashSafely(uri: Uri): String? = withContext(ioDispatcher) {
        try {
            hashContent(uri) {
                coroutineContext.ensureActive()
            }.takeIf { it.isNotBlank() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun buildRecoveredEntity(
        item: LocalMediaItem,
        remoteItem: RemoteMediaInfo,
        existing: SyncedItemEntity?,
        verifiedSha: String?,
        now: Long
    ): SyncedItemEntity? {
        val alreadySyncedSameFp = existing != null &&
            existing.status == SyncStatus.SYNCED &&
            existing.fingerprint == item.fingerprint
        if (alreadySyncedSameFp && verifiedSha == null) {
            return null
        }
        return SyncedItemEntity(
            mediaStoreId = item.mediaStoreId,
            fingerprint = item.fingerprint,
            bucketName = item.bucketName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            status = SyncStatus.SYNCED,
            googleMediaItemId = remoteItem.id,
            googleAlbumId = existing?.takeIf { it.fingerprint == item.fingerprint }?.googleAlbumId,
            errorMessage = null,
            updatedAt = now,
            contentSha256 = verifiedSha
        )
    }

    private companion object {
        const val COMMIT_CHUNK_SIZE = 250
        const val FULL_SCAN_DB_THRESHOLD = 500
    }
}
