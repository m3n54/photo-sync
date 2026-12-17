package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import com.m3n54.photosync.domain.AuthExpiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class PhotosApiClient(
    private val httpClient: OkHttpClient,
    private val contentResolver: ContentResolver,
    private val baseUrl: String = "https://photoslibrary.googleapis.com"
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): String = withContext(Dispatchers.IO) {
        val startRequest = Request.Builder()
            .url("$baseUrl/v1/uploads")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Length", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Content-Type", mimeType)
            .header("X-Goog-Upload-File-Name", fileName)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Raw-Size", sizeBytes.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()

        val uploadUrl = httpClient.newCall(startRequest).execute().use { resp ->
            ensureSuccess(resp, "Start resumable upload")
            resp.header("X-Goog-Upload-URL")
                ?: throw IllegalStateException("Header X-Goog-Upload-URL tidak ditemukan")
        }

        val body = ContentUriRequestBody(
            contentResolver = contentResolver,
            uri = contentUri,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            onProgress = onProgress
        )
        val uploadRequest = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .header("X-Goog-Upload-Offset", "0")
            .post(body)
            .build()

        httpClient.newCall(uploadRequest).execute().use { resp ->
            ensureSuccess(resp, "Upload bytes")
            resp.body?.string()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Upload token kosong")
        }
    }

    suspend fun listAppAlbums(accessToken: String): List<RemoteAlbum> = withContext(Dispatchers.IO) {
        val all = mutableListOf<RemoteAlbum>()
        var pageToken: String? = null

        do {
            val urlBuilder = StringBuilder("$baseUrl/v1/albums?pageSize=50")
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.append("&pageToken=").append(Uri.encode(pageToken))
            }
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val parsed = httpClient.newCall(request).execute().use { resp ->
                ensureSuccess(resp, "List albums")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListAlbumsResponse>(raw)
            }
            all.addAll(parsed.albums)
            pageToken = parsed.nextPageToken
        } while (!pageToken.isNullOrBlank())

        all
    }

    suspend fun createAlbum(accessToken: String, title: String): RemoteAlbum = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(CreateAlbumRequest(NewAlbumPayload(title)))
        val request = Request.Builder()
            .url("$baseUrl/v1/albums")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            ensureSuccess(resp, "Create album")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<RemoteAlbum>(raw)
        }
    }

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateResultItem> = withContext(Dispatchers.IO) {
        require(items.size <= 50) { "Maksimal 50 item per batchCreate" }
        val payload = json.encodeToString(
            BatchCreateRequest(
                albumId = albumId,
                newMediaItems = items.map {
                    NewMediaItem(simpleMediaItem = SimpleMediaItem(it.fileName, it.uploadToken))
                }
            )
        )
        val request = Request.Builder()
            .url("$baseUrl/v1/mediaItems:batchCreate")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            ensureSuccess(resp, "batchCreate")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<BatchCreateResponse>(raw).newMediaItemResults
        }
    }

    private fun ensureSuccess(resp: Response, operation: String) {
        if (resp.isSuccessful) return
        val code = resp.code
        val errBody = resp.body?.string().orEmpty()
        if (code == 401) throw AuthExpiredException("$operation: HTTP 401 Unauthorized")
        if (code == 429 || code in 500..599) {
            throw com.m3n54.photosync.domain.TransientApiException(code, "$operation: HTTP $code $errBody")
        }
        throw IllegalStateException("$operation gagal (HTTP $code): $errBody")
    }
}
