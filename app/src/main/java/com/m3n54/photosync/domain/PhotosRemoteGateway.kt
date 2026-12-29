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
    val creationTimeMillis: Long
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

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome>
}
