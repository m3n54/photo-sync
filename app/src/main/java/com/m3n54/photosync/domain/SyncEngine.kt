package com.m3n54.photosync.domain

import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.remote.BatchUploadItem
import com.m3n54.photosync.data.remote.PhotosApiClient

data class SyncProgress(
    val isRunning: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentFileName: String = "",
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val authRequired: Boolean = false
)

class SyncEngine(
    private val tokenProvider: suspend (suspend (String) -> Unit) -> Unit,
    private val syncItemDao: SyncItemDao,
    private val albumResolver: AlbumResolver,
    private val apiClient: PhotosApiClient,
    private val retryPolicy: RetryPolicy = RetryPolicy()
) {
    private data class UploadedEntry(val item: LocalMediaItem, val uploadToken: String)

    suspend fun syncItems(
        items: List<LocalMediaItem>,
        onProgress: (SyncProgress) -> Unit
    ) {
        if (items.isEmpty()) return

        var completed = 0
        var failed = 0
        val uploaded = mutableListOf<UploadedEntry>()

        try {
            items.forEachIndexed { index, item ->
                onProgress(
                    SyncProgress(
                        isRunning = true,
                        currentIndex = index + 1,
                        totalCount = items.size,
                        currentFileName = item.displayName,
                        completedCount = completed,
                        failedCount = failed
                    )
                )
                upsertStatus(item, SyncStatus.UPLOADING, null, null, null)

                try {
                    var uploadToken = ""
                    retryPolicy.execute {
                        tokenProvider { token ->
                            uploadToken = apiClient.uploadResumable(
                                accessToken = token,
                                contentUri = item.contentUri,
                                fileName = item.displayName,
                                mimeType = item.mimeType,
                                sizeBytes = item.sizeBytes
                            )
                        }
                    }
                    uploaded.add(UploadedEntry(item, uploadToken))
                } catch (authEx: AuthExpiredException) {
                    upsertStatus(item, SyncStatus.PENDING, null, null, authEx.message)
                    throw authEx
                } catch (err: Exception) {
                    failed++
                    upsertStatus(item, SyncStatus.FAILED, null, null, err.message ?: "Upload gagal")
                }
            }

            val byBucket = uploaded.groupBy { it.item.bucketName }
            for ((bucketName, entries) in byBucket) {
                var albumId = ""
                retryPolicy.execute {
                    tokenProvider { token ->
                        albumId = albumResolver.resolveOrCreateAlbumId(token, bucketName)
                    }
                }

                for (chunk in entries.chunked(50)) {
                    try {
                        var results = emptyList<com.m3n54.photosync.data.remote.BatchCreateResultItem>()
                        retryPolicy.execute {
                            tokenProvider { token ->
                                results = apiClient.batchCreateMediaItems(
                                    accessToken = token,
                                    albumId = albumId,
                                    items = chunk.map { BatchUploadItem(it.item.displayName, it.uploadToken) }
                                )
                            }
                        }

                        chunk.forEachIndexed { idx, entry ->
                            val res = results.getOrNull(idx)
                            val ok = res?.status?.isSuccess() == true
                            if (ok) {
                                completed++
                                upsertStatus(
                                    entry.item,
                                    SyncStatus.SYNCED,
                                    res?.mediaItem?.id,
                                    albumId,
                                    null
                                )
                            } else {
                                failed++
                                upsertStatus(
                                    entry.item,
                                    SyncStatus.FAILED,
                                    null,
                                    albumId,
                                    res?.status?.message ?: "batchCreate ditolak"
                                )
                            }
                        }
                    } catch (authEx: AuthExpiredException) {
                        chunk.forEach { upsertStatus(it.item, SyncStatus.PENDING, null, null, authEx.message) }
                        throw authEx
                    } catch (err: Exception) {
                        chunk.forEach {
                            failed++
                            upsertStatus(it.item, SyncStatus.FAILED, null, albumId, err.message)
                        }
                    }
                }
            }

            onProgress(
                SyncProgress(
                    isRunning = false,
                    currentIndex = items.size,
                    totalCount = items.size,
                    currentFileName = "",
                    completedCount = completed,
                    failedCount = failed,
                    authRequired = false
                )
            )
        } catch (_: AuthExpiredException) {
            onProgress(
                SyncProgress(
                    isRunning = false,
                    currentIndex = completed + failed,
                    totalCount = items.size,
                    currentFileName = "",
                    completedCount = completed,
                    failedCount = failed,
                    authRequired = true
                )
            )
        }
    }

    private suspend fun upsertStatus(
        item: LocalMediaItem,
        status: SyncStatus,
        googleMediaId: String?,
        googleAlbumId: String?,
        error: String?
    ) {
        syncItemDao.upsert(
            SyncedItemEntity(
                mediaStoreId = item.mediaStoreId,
                fingerprint = item.fingerprint,
                bucketName = item.bucketName,
                mimeType = item.mimeType,
                sizeBytes = item.sizeBytes,
                status = status,
                googleMediaItemId = googleMediaId,
                googleAlbumId = googleAlbumId,
                errorMessage = error,
                updatedAt = System.currentTimeMillis()
            )
        )
    }
}
