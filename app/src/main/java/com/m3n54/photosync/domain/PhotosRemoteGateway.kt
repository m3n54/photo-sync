package com.m3n54.photosync.domain

import android.net.Uri

class HttpApiException(val statusCode: Int, message: String) : Exception(message)

data class UploadResult(
    val uploadToken: String,
    val contentSha256: String
)

data class RemoteAlbumInfo(
    val id: String,
    val title: String?
)

data class RemoteMediaInfo(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val creationTimeMillis: Long,
    val width: Int? = null,
    val height: Int? = null
)

data class BatchUploadItem(
    val fileName: String,
    val uploadToken: String
)

data class BatchCreateOutcome(
    val uploadToken: String?,
    val success: Boolean,
    val mediaItemId: String?,
    val errorMessage: String?
)

interface PhotosRemoteGateway {
    suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): UploadResult

    suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo>

    suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo

    /**
     * Lists every media item previously created by this app (scope `photoslibrary.readonly.appcreateddata`).
     * Used to rebuild local backup status after local history is lost.
     */
    suspend fun listAppMediaItems(accessToken: String): List<RemoteMediaInfo> =
        throw UnsupportedOperationException("listAppMediaItems tidak didukung oleh gateway ini")

    /**
     * Streams app-created media items page by page to bound heap usage on large libraries.
     * Returns the total number of remote items observed across all pages.
     */
    suspend fun listAppMediaItemsPaged(
        accessToken: String,
        onPage: suspend (List<RemoteMediaInfo>) -> Unit
    ): Int {
        val all = listAppMediaItems(accessToken)
        if (all.isNotEmpty()) {
            onPage(all)
        }
        return all.size
    }

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome>
}
