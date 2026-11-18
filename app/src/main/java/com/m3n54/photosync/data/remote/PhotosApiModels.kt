package com.m3n54.photosync.data.remote

import kotlinx.serialization.Serializable

@Serializable
data class RemoteAlbum(
    val id: String,
    val title: String? = null
)

@Serializable
data class ListAlbumsResponse(
    val albums: List<RemoteAlbum> = emptyList(),
    val nextPageToken: String? = null
)

@Serializable
data class CreateAlbumRequest(
    val album: NewAlbumPayload
)

@Serializable
data class NewAlbumPayload(
    val title: String
)

data class BatchUploadItem(
    val fileName: String,
    val uploadToken: String
)

@Serializable
data class BatchCreateRequest(
    val albumId: String? = null,
    val newMediaItems: List<NewMediaItem>
)

@Serializable
data class NewMediaItem(
    val description: String = "Uploaded via Personal Photos Sync",
    val simpleMediaItem: SimpleMediaItem
)

@Serializable
data class SimpleMediaItem(
    val fileName: String,
    val uploadToken: String
)

@Serializable
data class BatchCreateResponse(
    val newMediaItemResults: List<BatchCreateResultItem> = emptyList()
)

@Serializable
data class BatchCreateResultItem(
    val uploadToken: String? = null,
    val status: ApiStatus? = null,
    val mediaItem: CreatedMediaItem? = null
)

@Serializable
data class ApiStatus(
    val code: Int? = null,
    val message: String? = null
) {
    fun isSuccess(): Boolean = (code == null || code == 0) &&
        (message == null || message.equals("Success", ignoreCase = true) || message.equals("OK", ignoreCase = true))
}

@Serializable
data class CreatedMediaItem(
    val id: String
)
