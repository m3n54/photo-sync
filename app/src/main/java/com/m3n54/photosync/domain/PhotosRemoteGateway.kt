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

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome>
}
