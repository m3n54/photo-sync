package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SyncProgress(
    val isRunning: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentFileName: String = "",
    val currentBytesUploaded: Long = 0L,
    val currentBytesTotal: Long = 0L,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val authRequired: Boolean = false,
    val stoppedByUser: Boolean = false
)

class SyncEngine(
    private val tokenProvider: AuthTokenProvider,
    private val syncItemDao: SyncItemDao,
    private val albumResolver: AlbumResolver,
    private val apiClient: PhotosRemoteGateway,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val shouldCommitPartialBatchOnCancel: () -> Boolean = { true }
) {
    private data class UploadedEntry(
        val item: LocalMediaItem,
        val uploadToken: String,
        val contentSha256: String
    )

    private data class SyncGroup(
        val targetAlbumTitle: String?,
        val items: List<LocalMediaItem>
    )

    suspend fun syncItems(
        items: List<LocalMediaItem>,
        albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder,
        onProgress: (SyncProgress) -> Unit
    ) {
        if (items.isEmpty()) return

        val startEpoch = tokenProvider.currentEpoch()
        var completed = 0
        var failed = 0
        var processedIndex = 0
        var authRequired = false
        val inFlightItems = linkedMapOf<Long, LocalMediaItem>()

        try {
            val groups: List<SyncGroup> = when (albumTarget) {
                BackupAlbumTarget.MatchLocalFolder ->
                    items.groupBy { it.bucketName }.map { (bucket, groupItems) ->
                        SyncGroup(targetAlbumTitle = bucket, items = groupItems)
                    }
                is BackupAlbumTarget.CustomAlbum -> {
                    val sanitized = BackupAlbumTarget.sanitizeAlbumTitle(albumTarget.title)
                        ?: throw IllegalArgumentException("Nama album tidak boleh kosong.")
                    listOf(SyncGroup(targetAlbumTitle = sanitized, items = items))
                }
                BackupAlbumTarget.LibraryOnly ->
                    listOf(SyncGroup(targetAlbumTitle = null, items = items))
            }

            for ((targetAlbumTitle, bucketItems) in groups) {
                if (!isEpochValid(startEpoch)) break
                var albumId: String? = null
                if (targetAlbumTitle != null) {
                    try {
                        albumId = executeWithEpochAndToken(startEpoch) { token ->
                            albumResolver.resolveOrCreateAlbumId(token, targetAlbumTitle)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (authEx: AuthExpiredException) {
                        authRequired = true
                        throw authEx
                    } catch (err: Exception) {
                        if (!isEpochValid(startEpoch)) break
                        val entities = bucketItems.map { item ->
                            processedIndex++
                            failed++
                            entity(item, SyncStatus.FAILED, null, null, err.message ?: "Gagal menyiapkan album", null)
                        }
                        syncItemDao.upsertAll(entities)
                        continue
                    }
                }

                for (chunk in chunkByCountAndBytes(bucketItems)) {
                    if (!isEpochValid(startEpoch)) break
                    val uploadedChunk = mutableListOf<UploadedEntry>()
                    val uploadingEntities = chunk.map { item ->
                        inFlightItems[item.mediaStoreId] = item
                        entity(item, SyncStatus.UPLOADING, null, albumId, null, null)
                    }
                    syncItemDao.upsertAll(uploadingEntities)

                    val failedUploadEntities = mutableListOf<SyncedItemEntity>()
                    var chunkCancelled = false
                    try {
                        for (item in chunk) {
                            if (!isEpochValid(startEpoch)) break
                            processedIndex++
                            var lastEmitMs = 0L
                            if (isEpochValid(startEpoch)) {
                                onProgress(
                                    SyncProgress(
                                        isRunning = true,
                                        currentIndex = processedIndex,
                                        totalCount = items.size,
                                        currentFileName = item.displayName,
                                        currentBytesUploaded = 0L,
                                        currentBytesTotal = item.sizeBytes,
                                        completedCount = completed,
                                        failedCount = failed
                                    )
                                )
                            }
                            try {
                                val result = executeWithEpochAndToken(startEpoch) { token ->
                                    apiClient.uploadResumable(
                                        accessToken = token,
                                        contentUri = item.contentUri,
                                        fileName = item.displayName,
                                        mimeType = item.mimeType,
                                        sizeBytes = item.sizeBytes
                                    ) { uploadedBytes, totalBytes ->
                                        val now = System.currentTimeMillis()
                                        if ((now - lastEmitMs >= PROGRESS_THROTTLE_MS || uploadedBytes >= totalBytes) &&
                                            isEpochValid(startEpoch)
                                        ) {
                                            lastEmitMs = now
                                            onProgress(
                                                SyncProgress(
                                                    isRunning = true,
                                                    currentIndex = processedIndex,
                                                    totalCount = items.size,
                                                    currentFileName = item.displayName,
                                                    currentBytesUploaded = uploadedBytes,
                                                    currentBytesTotal = totalBytes,
                                                    completedCount = completed,
                                                    failedCount = failed
                                                )
                                            )
                                        }
                                    }
                                }
                                uploadedChunk.add(UploadedEntry(item, result.uploadToken, result.contentSha256))
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (authEx: AuthExpiredException) {
                                authRequired = true
                                throw authEx
                            } catch (err: Exception) {
                                failed++
                                inFlightItems.remove(item.mediaStoreId)
                                failedUploadEntities.add(
                                    entity(item, SyncStatus.FAILED, null, albumId, err.message ?: "Upload gagal", null)
                                )
                            }
                        }
                    } catch (ce: CancellationException) {
                        chunkCancelled = true
                        throw ce
                    } finally {
                        withContext(NonCancellable) {
                            if (failedUploadEntities.isNotEmpty() && isEpochValid(startEpoch)) {
                                syncItemDao.upsertAll(failedUploadEntities)
                            }
                            if (chunkCancelled &&
                                uploadedChunk.isNotEmpty() &&
                                isEpochValid(startEpoch) &&
                                shouldCommitPartialBatchOnCancel()
                            ) {
                                val resolvedAlbumId = albumId
                                if (targetAlbumTitle == null || resolvedAlbumId != null) {
                                    withTimeoutOrNull(FLUSH_ON_STOP_TIMEOUT_MS) {
                                        commitUploadedChunk(
                                            targetAlbumTitle = targetAlbumTitle,
                                            initialAlbumId = resolvedAlbumId,
                                            uploadedChunk = uploadedChunk,
                                            startEpoch = startEpoch,
                                            inFlightItems = inFlightItems,
                                            onAlbumResolved = { albumId = it },
                                            onCompleted = { completed++ },
                                            onFailed = { failed++ },
                                            onAuthExpired = { authRequired = true },
                                            treatTransportFailureAsPending = true
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (!isEpochValid(startEpoch)) break
                    if (uploadedChunk.isEmpty()) continue

                    commitUploadedChunk(
                        targetAlbumTitle = targetAlbumTitle,
                        initialAlbumId = albumId,
                        uploadedChunk = uploadedChunk,
                        startEpoch = startEpoch,
                        inFlightItems = inFlightItems,
                        onAlbumResolved = { albumId = it },
                        onCompleted = { completed++ },
                        onFailed = { failed++ },
                        onAuthExpired = { authRequired = true },
                        treatTransportFailureAsPending = false
                    )
                }
                if (!isEpochValid(startEpoch)) break
            }
        } catch (_: AuthExpiredException) {
            authRequired = true
        } finally {
            withContext(NonCancellable) {
                if (isEpochValid(startEpoch)) {
                    if (inFlightItems.isNotEmpty()) {
                        val reverted = inFlightItems.values.map { item ->
                            entity(item, SyncStatus.PENDING, null, null, null, null)
                        }
                        syncItemDao.upsertAll(reverted)
                        inFlightItems.clear()
                    }
                    onProgress(
                        SyncProgress(
                            isRunning = false,
                            currentIndex = completed + failed,
                            totalCount = items.size,
                            currentFileName = "",
                            currentBytesUploaded = 0L,
                            currentBytesTotal = 0L,
                            completedCount = completed,
                            failedCount = failed,
                            authRequired = authRequired
                        )
                    )
                } else {
                    inFlightItems.clear()
                }
            }
        }
    }

    private suspend fun commitUploadedChunk(
        targetAlbumTitle: String?,
        initialAlbumId: String?,
        uploadedChunk: List<UploadedEntry>,
        startEpoch: Long,
        inFlightItems: MutableMap<Long, LocalMediaItem>,
        onAlbumResolved: (String?) -> Unit,
        onCompleted: () -> Unit,
        onFailed: () -> Unit,
        onAuthExpired: () -> Unit,
        treatTransportFailureAsPending: Boolean
    ) {
        var activeAlbumIdForFailure = initialAlbumId
        try {
            var activeAlbumId = initialAlbumId
            val outcomes = try {
                batchCreateWithRetry(activeAlbumId, uploadedChunk, startEpoch)
            } catch (httpEx: HttpApiException) {
                if (httpEx.statusCode in RETRYABLE_ALBUM_ERROR_CODES && targetAlbumTitle != null) {
                    if (!isEpochValid(startEpoch)) return
                    albumResolver.evictBucket(targetAlbumTitle)
                    activeAlbumId = executeWithEpochAndToken(startEpoch) { token ->
                        albumResolver.resolveOrCreateAlbumId(token, targetAlbumTitle)
                    }
                    activeAlbumIdForFailure = activeAlbumId
                    onAlbumResolved(activeAlbumId)
                    batchCreateWithRetry(activeAlbumId, uploadedChunk, startEpoch)
                } else {
                    throw httpEx
                }
            }

            if (!isEpochValid(startEpoch)) return

            val outcomeByToken = outcomes.mapNotNull { outcome ->
                outcome.uploadToken?.let { it to outcome }
            }.toMap()

            val allTokensBlank = outcomes.size == uploadedChunk.size &&
                outcomes.all { it.uploadToken.isNullOrBlank() }
            val outcomesByIndex = mutableListOf<Boolean>()
            val committedEntities = uploadedChunk.mapIndexed { idx, entry ->
                val indexedFallback = if (allTokensBlank) outcomes.getOrNull(idx) else null
                val res = outcomeByToken[entry.uploadToken] ?: indexedFallback
                val mediaId = res?.mediaItemId?.takeIf { it.isNotBlank() }
                if (res?.success == true && mediaId != null) {
                    outcomesByIndex.add(true)
                    entity(
                        item = entry.item,
                        status = SyncStatus.SYNCED,
                        googleMediaId = mediaId,
                        googleAlbumId = activeAlbumId,
                        error = null,
                        contentSha256 = entry.contentSha256
                    )
                } else {
                    outcomesByIndex.add(false)
                    entity(
                        item = entry.item,
                        status = SyncStatus.FAILED,
                        googleMediaId = null,
                        googleAlbumId = activeAlbumId,
                        error = res?.errorMessage ?: "batchCreate ditolak",
                        contentSha256 = null
                    )
                }
            }
            withContext(NonCancellable) {
                if (!isEpochValid(startEpoch)) return@withContext
                syncItemDao.upsertAll(committedEntities)
                uploadedChunk.forEachIndexed { idx, entry ->
                    inFlightItems.remove(entry.item.mediaStoreId)
                    if (outcomesByIndex[idx]) onCompleted() else onFailed()
                }
            }
        } catch (ce: CancellationException) {
            if (!treatTransportFailureAsPending) throw ce
        } catch (authEx: AuthExpiredException) {
            onAuthExpired()
            if (!treatTransportFailureAsPending) throw authEx
        } catch (err: Exception) {
            if (treatTransportFailureAsPending || !isEpochValid(startEpoch)) return
            val failedEntities = uploadedChunk.map { entry ->
                entity(
                    entry.item,
                    SyncStatus.FAILED,
                    null,
                    activeAlbumIdForFailure,
                    err.message ?: "batchCreate gagal",
                    null
                )
            }
            withContext(NonCancellable) {
                if (!isEpochValid(startEpoch)) return@withContext
                syncItemDao.upsertAll(failedEntities)
                uploadedChunk.forEach { entry ->
                    inFlightItems.remove(entry.item.mediaStoreId)
                    onFailed()
                }
            }
        }
    }

    private fun chunkByCountAndBytes(items: List<LocalMediaItem>): List<List<LocalMediaItem>> {
        if (items.isEmpty()) return emptyList()
        val chunks = mutableListOf<List<LocalMediaItem>>()
        var current = mutableListOf<LocalMediaItem>()
        var currentBytes = 0L
        for (item in items) {
            val itemBytes = item.sizeBytes.coerceAtLeast(0L)
            if (current.isNotEmpty() &&
                (current.size >= MAX_BATCH_SIZE || currentBytes + itemBytes > MAX_BATCH_BYTES)
            ) {
                chunks.add(current)
                current = mutableListOf()
                currentBytes = 0L
            }
            current.add(item)
            currentBytes += itemBytes
            if (current.size >= MAX_BATCH_SIZE || currentBytes >= MAX_BATCH_BYTES) {
                chunks.add(current)
                current = mutableListOf()
                currentBytes = 0L
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current)
        }
        return chunks
    }

    private fun isEpochValid(startEpoch: Long): Boolean = tokenProvider.currentEpoch() == startEpoch

    private suspend fun <T> executeWithEpochAndToken(
        startEpoch: Long,
        block: suspend (String) -> T
    ): T {
        return retryPolicy.execute {
            if (!isEpochValid(startEpoch)) throw AuthExpiredException("Sesi akun berubah.")
            tokenProvider.withFreshAccessToken { token ->
                if (!isEpochValid(startEpoch)) throw AuthExpiredException("Sesi akun berubah.")
                block(token)
            }
        }
    }

    private suspend fun batchCreateWithRetry(
        albumId: String?,
        entries: List<UploadedEntry>,
        startEpoch: Long
    ): List<BatchCreateOutcome> {
        return executeWithEpochAndToken(startEpoch) { token ->
            apiClient.batchCreateMediaItems(
                accessToken = token,
                albumId = albumId,
                items = entries.map { BatchUploadItem(it.item.displayName, it.uploadToken) }
            )
        }
    }

    private fun entity(
        item: LocalMediaItem,
        status: SyncStatus,
        googleMediaId: String?,
        googleAlbumId: String?,
        error: String?,
        contentSha256: String?
    ): SyncedItemEntity = SyncedItemEntity(
        mediaStoreId = item.mediaStoreId,
        fingerprint = item.fingerprint,
        bucketName = item.bucketName,
        mimeType = item.mimeType,
        sizeBytes = item.sizeBytes,
        status = status,
        googleMediaItemId = googleMediaId,
        googleAlbumId = googleAlbumId,
        errorMessage = error,
        updatedAt = System.currentTimeMillis(),
        contentSha256 = contentSha256
    )

    private companion object {
        const val MAX_BATCH_SIZE = 50
        const val MAX_BATCH_BYTES = 64L * 1024L * 1024L
        const val PROGRESS_THROTTLE_MS = 250L
        const val FLUSH_ON_STOP_TIMEOUT_MS = 10_000L
        val RETRYABLE_ALBUM_ERROR_CODES = setOf(400, 403, 404)
    }
}
