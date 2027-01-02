package com.m3n54.photosync.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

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
    fun isSuccess(): Boolean {
        val codeOk = code == null || code == 0
        val messageOk = message.equals("Success", ignoreCase = true) ||
            message.equals("OK", ignoreCase = true)
        if (code == 0) return message.isNullOrBlank() || messageOk
        return codeOk && messageOk
    }
}

@Serializable
data class CreatedMediaItem(
    val id: String
)

@Serializable
data class ListMediaItemsResponse(
    val mediaItems: List<RemoteMediaItemDto> = emptyList(),
    val nextPageToken: String? = null
)

@Serializable
data class RemoteMediaItemDto(
    val id: String = "",
    val filename: String? = null,
    val mimeType: String? = null,
    val mediaMetadata: RemoteMediaMetadataDto? = null
)

@Serializable
data class RemoteMediaMetadataDto(
    val creationTime: String? = null,
    val width: JsonPrimitive? = null,
    val height: JsonPrimitive? = null
)
