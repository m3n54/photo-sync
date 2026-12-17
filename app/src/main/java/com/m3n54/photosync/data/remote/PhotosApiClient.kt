package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.HttpApiException
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.TransientApiException
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

class PhotosApiClient(
    private val httpClient: OkHttpClient,
    private val contentResolver: ContentResolver,
    private val baseUrl: String = "https://photoslibrary.googleapis.com",
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : PhotosRemoteGateway {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val baseHttpUrl = baseUrl.toHttpUrl()

    override suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): UploadResult = withContext(Dispatchers.IO) {
        val actualSize = resolveExactSize(contentUri, sizeBytes)
        require(actualSize > 0L) { "Ukuran file tidak valid ($actualSize byte)" }
        val safeMime = sanitizeMimeType(mimeType)
        val safeHeaderName = sanitizeAsciiHeaderValue(fileName)

        val session = startUploadSession(
            accessToken = accessToken,
            safeHeaderName = safeHeaderName,
            safeMime = safeMime,
            totalSize = actualSize
        )

        val effectiveChunkSize = alignChunkSize(chunkSizeBytes, session.granularity)
        val expectedSha = ContentHasher.sha256(contentResolver, contentUri)

        val uploadContext = currentCoroutineContext()
        var offset = 0L
        var attemptsOnSession = 0
        var incompleteAttempts = 0
        while (offset < actualSize) {
            val remaining = actualSize - offset
            val partLength = minOf(effectiveChunkSize, remaining)
            val isFinal = (offset + partLength) >= actualSize
            val command = if (isFinal) "upload, finalize" else "upload"

            val body = ContentUriRequestBody(
                contentResolver = contentResolver,
                uri = contentUri,
                mimeType = safeMime,
                offset = offset,
                length = partLength,
                isCancelled = { !uploadContext.isActive },
                onProgress = { chunkWritten -> onProgress(offset + chunkWritten, actualSize) }
            )
            val uploadRequest = Request.Builder()
                .url(session.uploadUrl)
                .header("Authorization", "Bearer $accessToken")
                .header("X-Goog-Upload-Command", command)
                .header("X-Goog-Upload-Offset", offset.toString())
                .post(body)
                .build()

            val outcome = try {
                httpClient.newCall(uploadRequest).awaitResponse().use { resp ->
                    if (resp.code == 308) {
                        val received = resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull()
                        ChunkResponse.Incomplete(received)
                    } else {
                        ensureSuccess(resp, "Upload bytes")
                        val token = resp.body?.string()?.takeIf { it.isNotBlank() }
                        if (isFinal) {
                            ChunkResponse.Finalized(
                                token ?: throw IllegalStateException("Upload token kosong")
                            )
                        } else {
                            ChunkResponse.Incomplete(offset + partLength)
                        }
                    }
                }
            } catch (ex: Exception) {
                if (ex !is TransientApiException && ex !is IOException) throw ex
                attemptsOnSession++
                if (attemptsOnSession >= MAX_SESSION_QUERY_RETRIES) throw ex
                when (val queried = queryUploadStatus(accessToken, session.uploadUrl, actualSize)) {
                    is QueryStatusResult.Finalized -> {
                        return@withContext UploadResult(uploadToken = queried.token, contentSha256 = expectedSha)
                    }
                    is QueryStatusResult.Active -> {
                        if (queried.receivedBytes >= actualSize) {
                            throw TransientApiException(503, "Upload session active at full size without finalization")
                        }
                        offset = queried.receivedBytes
                        continue
                    }
                }
            }

            when (outcome) {
                is ChunkResponse.Finalized -> {
                    return@withContext UploadResult(uploadToken = outcome.token, contentSha256 = expectedSha)
                }
                is ChunkResponse.Incomplete -> {
                    attemptsOnSession = 0
                    val nextOffset = when {
                        outcome.receivedBytes != null -> outcome.receivedBytes.coerceIn(0L, actualSize)
                        !isFinal -> offset + partLength
                        else -> when (val queried = queryUploadStatus(accessToken, session.uploadUrl, actualSize)) {
                            is QueryStatusResult.Finalized -> {
                                return@withContext UploadResult(uploadToken = queried.token, contentSha256 = expectedSha)
                            }
                            is QueryStatusResult.Active -> queried.receivedBytes
                        }
                    }
                    if (isFinal || nextOffset <= offset || nextOffset >= actualSize) {
                        incompleteAttempts++
                        if (incompleteAttempts >= MAX_SESSION_QUERY_RETRIES) {
                            throw TransientApiException(503, "Upload belum selesai setelah $incompleteAttempts respons 308")
                        }
                        offset = if (nextOffset >= actualSize) offset else nextOffset
                    } else {
                        incompleteAttempts = 0
                        offset = nextOffset
                    }
                }
            }
        }

        throw IllegalStateException("Upload selesai tanpa menerima uploadToken")
    }

    private sealed interface ChunkResponse {
        data class Finalized(val token: String) : ChunkResponse
        data class Incomplete(val receivedBytes: Long?) : ChunkResponse
    }

    private sealed interface QueryStatusResult {
        data class Finalized(val token: String) : QueryStatusResult
        data class Active(val receivedBytes: Long) : QueryStatusResult
    }

    private data class UploadSession(val uploadUrl: String, val granularity: Long)

    private suspend fun startUploadSession(
        accessToken: String,
        safeHeaderName: String,
        safeMime: String,
        totalSize: Long
    ): UploadSession {
        val startRequest = Request.Builder()
            .url("$baseUrl/v1/uploads")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Length", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Content-Type", safeMime)
            .header("X-Goog-Upload-File-Name", safeHeaderName)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Raw-Size", totalSize.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()

        return httpClient.newCall(startRequest).awaitResponse().use { resp ->
            ensureSuccess(resp, "Start resumable upload")
            val rawUrl = resp.header("X-Goog-Upload-URL")
                ?: throw IllegalStateException("Header X-Goog-Upload-URL tidak ditemukan")
            val validatedUrl = validateUploadUrl(rawUrl)
            val granularity = resp.header("X-Goog-Upload-Chunk-Granularity")?.toLongOrNull() ?: 1L
            UploadSession(validatedUrl, granularity)
        }
    }

    private suspend fun queryUploadStatus(
        accessToken: String,
        uploadUrl: String,
        totalSize: Long
    ): QueryStatusResult {
        val queryReq = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Goog-Upload-Command", "query")
            .post(ByteArray(0).toRequestBody(null))
            .build()

        return httpClient.newCall(queryReq).awaitResponse().use { resp ->
            ensureSuccess(resp, "Query resumable upload")
            val status = resp.header("X-Goog-Upload-Status")?.trim()?.lowercase()
            if (status == "final") {
                val token = resp.body?.string()?.trim()?.takeIf { it.isNotBlank() }
                    ?: throw TransientApiException(503, "Upload session finalized without token")
                QueryStatusResult.Finalized(token)
            } else {
                val received = resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull() ?: 0L
                QueryStatusResult.Active(received.coerceIn(0L, totalSize))
            }
        }
    }

    override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = withContext(Dispatchers.IO) {
        val all = mutableListOf<RemoteAlbumInfo>()
        var pageToken: String? = null
        val seenTokens = mutableSetOf<String>()

        do {
            val urlBuilder = StringBuilder("$baseUrl/v1/albums?pageSize=50")
            if (!pageToken.isNullOrBlank()) {
                if (!seenTokens.add(pageToken)) break
                urlBuilder.append("&pageToken=").append(Uri.encode(pageToken))
            }
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val parsed = httpClient.newCall(request).awaitResponse().use { resp ->
                ensureSuccess(resp, "List albums")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListAlbumsResponse>(raw)
            }
            all.addAll(parsed.albums.map { RemoteAlbumInfo(id = it.id, title = it.title) })
            pageToken = parsed.nextPageToken
        } while (!pageToken.isNullOrBlank() && seenTokens.size < MAX_ALBUM_PAGES)

        all
    }

    override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(CreateAlbumRequest(NewAlbumPayload(title)))
        val request = Request.Builder()
            .url("$baseUrl/v1/albums")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).awaitResponse().use { resp ->
            ensureSuccess(resp, "Create album")
            val raw = resp.body?.string().orEmpty()
            val album = json.decodeFromString<RemoteAlbum>(raw)
            RemoteAlbumInfo(id = album.id, title = album.title)
        }
    }

    override suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome> = withContext(Dispatchers.IO) {
        require(items.isNotEmpty() && items.size <= 50) { "Jumlah item batchCreate harus 1..50" }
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

        httpClient.newCall(request).awaitResponse().use { resp ->
            ensureSuccess(resp, "batchCreate")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<BatchCreateResponse>(raw).newMediaItemResults.map { item ->
                val ok = item.status?.isSuccess() == true && !item.mediaItem?.id.isNullOrBlank()
                BatchCreateOutcome(
                    uploadToken = item.uploadToken,
                    success = ok,
                    mediaItemId = item.mediaItem?.id,
                    errorMessage = item.status?.message ?: if (!ok) "batchCreate ditolak" else null
                )
            }
        }
    }

    private fun resolveExactSize(uri: Uri, fallbackSize: Long): Long {
        val afdSize = runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()
        return if (afdSize != null && afdSize > 0L) afdSize else fallbackSize
    }

    private fun validateUploadUrl(rawUrl: String): String {
        val parsed = rawUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("X-Goog-Upload-URL tidak valid")
        val schemeOk = if (baseHttpUrl.isHttps) parsed.isHttps else parsed.scheme == baseHttpUrl.scheme
        val hostOk = parsed.host == baseHttpUrl.host || parsed.host.endsWith(".googleapis.com")
        if (!schemeOk || !hostOk) {
            throw IllegalStateException("Host/scheme X-Goog-Upload-URL ditolak: ${parsed.host}")
        }
        return rawUrl
    }

    private fun sanitizeAsciiHeaderValue(raw: String): String {
        val ascii = buildString(raw.length) {
            for (ch in raw) {
                if (ch.code in 0x20..0x7E) append(ch)
                else if (ch == '\t') append(' ')
                else if (ch !in listOf('\r', '\n')) append('_')
            }
        }.trim()
        return ascii.ifBlank { "media_upload" }.take(200)
    }

    private fun sanitizeMimeType(raw: String): String {
        return if (MIME_REGEX.matches(raw.trim())) raw.trim() else "application/octet-stream"
    }

    private fun alignChunkSize(requested: Long, granularity: Long): Long {
        if (granularity <= 1L) return requested
        val multiple = maxOf(1L, requested / granularity)
        return multiple * granularity
    }

    private fun ensureSuccess(resp: Response, operation: String) {
        if (resp.isSuccessful) return
        val code = resp.code
        val errBody = runCatching {
            resp.peekBody(MAX_ERROR_PEEK_BYTES).string()
                .replace(LINE_BREAK_REGEX, " ")
                .trim()
                .take(MAX_ERROR_CHARS)
        }.getOrDefault("")
        if (code == 401) throw AuthExpiredException("$operation: HTTP 401 Unauthorized")
        if (code == 429 || code in 500..599) {
            throw TransientApiException(code, "$operation: HTTP $code $errBody")
        }
        throw HttpApiException(code, "$operation gagal (HTTP $code): $errBody")
    }

    private companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 8L * 1024L * 1024L
        const val MAX_SESSION_QUERY_RETRIES = 3
        const val MAX_ALBUM_PAGES = 100
        const val MAX_ERROR_PEEK_BYTES = 512L
        const val MAX_ERROR_CHARS = 240
        val MIME_REGEX = Regex("^[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+$")
        val LINE_BREAK_REGEX = Regex("[\\r\\n]+")
    }
}
