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
    private val shouldCommitPartialBatchOnCancel: () -> Boolean = { false }
) {
    private data class UploadedEntry(
        val item: LocalMediaItem,
        val uploadToken: String,
        val contentSha256: String
    )

    suspend fun syncItems(
        items: List<LocalMediaItem>,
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
            val groupedByBucket = items.groupBy { it.bucketName }
            for ((bucketName, bucketItems) in groupedByBucket) {
                if (!isEpochValid(startEpoch)) break
                var albumId: String? = null
                try {
                    albumId = retryPolicy.execute {
                        tokenProvider.withFreshAccessToken { token ->
                            albumResolver.resolveOrCreateAlbumId(token, bucketName)
                        }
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

                for (chunk in bucketItems.chunked(MAX_BATCH_SIZE)) {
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
                                var uploadResult: UploadResult? = null
                                retryPolicy.execute {
                                    tokenProvider.withFreshAccessToken { token ->
                                        uploadResult = apiClient.uploadResumable(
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
                                }
                                val result = uploadResult ?: throw IllegalStateException("Upload token kosong")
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
                                if (resolvedAlbumId != null) {
                                    withTimeoutOrNull(FLUSH_ON_STOP_TIMEOUT_MS) {
                                        commitUploadedChunk(
                                            bucketName = bucketName,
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
                        bucketName = bucketName,
                        initialAlbumId = albumId!!,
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
        bucketName: String,
        initialAlbumId: String,
        uploadedChunk: List<UploadedEntry>,
        startEpoch: Long,
        inFlightItems: MutableMap<Long, LocalMediaItem>,
        onAlbumResolved: (String) -> Unit,
        onCompleted: () -> Unit,
        onFailed: () -> Unit,
        onAuthExpired: () -> Unit,
        treatTransportFailureAsPending: Boolean
    ) {
        try {
            var activeAlbumId = initialAlbumId
            val outcomes = try {
                batchCreateWithRetry(activeAlbumId, uploadedChunk)
            } catch (httpEx: HttpApiException) {
                if (httpEx.statusCode in listOf(400, 403, 404)) {
                    albumResolver.evictBucket(bucketName)
                    activeAlbumId = retryPolicy.execute {
                        tokenProvider.withFreshAccessToken { token ->
                            albumResolver.resolveOrCreateAlbumId(token, bucketName)
                        }
                    }
                    onAlbumResolved(activeAlbumId)
                    batchCreateWithRetry(activeAlbumId, uploadedChunk)
                } else {
                    throw httpEx
                }
            }

            if (!isEpochValid(startEpoch)) return

            val outcomeByToken = outcomes.mapNotNull { outcome ->
                outcome.uploadToken?.let { it to outcome }
            }.toMap()

            val committedEntities = uploadedChunk.mapIndexed { idx, entry ->
                inFlightItems.remove(entry.item.mediaStoreId)
                val res = outcomeByToken[entry.uploadToken] ?: outcomes.getOrNull(idx)
                val mediaId = res?.mediaItemId?.takeIf { it.isNotBlank() }
                if (res?.success == true && mediaId != null) {
                    onCompleted()
                    entity(
                        item = entry.item,
                        status = SyncStatus.SYNCED,
                        googleMediaId = mediaId,
                        googleAlbumId = activeAlbumId,
                        error = null,
                        contentSha256 = entry.contentSha256
                    )
                } else {
                    onFailed()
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
            if (!isEpochValid(startEpoch)) return
            syncItemDao.upsertAll(committedEntities)
        } catch (ce: CancellationException) {
            if (!treatTransportFailureAsPending) throw ce
        } catch (authEx: AuthExpiredException) {
            onAuthExpired()
            if (!treatTransportFailureAsPending) throw authEx
        } catch (err: Exception) {
            if (treatTransportFailureAsPending || !isEpochValid(startEpoch)) return
            val failedEntities = uploadedChunk.map { entry ->
                onFailed()
                inFlightItems.remove(entry.item.mediaStoreId)
                entity(
                    entry.item,
                    SyncStatus.FAILED,
                    null,
                    initialAlbumId,
                    err.message ?: "batchCreate gagal",
                    null
                )
            }
            syncItemDao.upsertAll(failedEntities)
        }
    }

    private fun isEpochValid(startEpoch: Long): Boolean = tokenProvider.currentEpoch() == startEpoch

    private suspend fun batchCreateWithRetry(
        albumId: String,
        entries: List<UploadedEntry>
    ): List<BatchCreateOutcome> {
        return retryPolicy.execute {
            tokenProvider.withFreshAccessToken { token ->
                apiClient.batchCreateMediaItems(
                    accessToken = token,
                    albumId = albumId,
                    items = entries.map { BatchUploadItem(it.item.displayName, it.uploadToken) }
                )
            }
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
        const val PROGRESS_THROTTLE_MS = 250L
        const val FLUSH_ON_STOP_TIMEOUT_MS = 10_000L
    }
}
