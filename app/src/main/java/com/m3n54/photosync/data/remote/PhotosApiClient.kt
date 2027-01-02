package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import com.m3n54.photosync.core.network.awaitResponse
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.data.media.ContentHasher.toHexString
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.HttpApiException
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.RemoteMediaInfo
import com.m3n54.photosync.domain.TransientApiException
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import java.security.MessageDigest
import java.util.Locale

class PhotosApiClient(
    httpClient: OkHttpClient,
    private val contentResolver: ContentResolver,
    private val baseUrl: String = "https://photoslibrary.googleapis.com",
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val chunkRetryBaseDelayMs: Long = DEFAULT_CHUNK_RETRY_DELAY_MS
) : PhotosRemoteGateway {

    private val apiHttpClient: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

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
    ): UploadResult = withContext(ioDispatcher) {
        val actualSize = resolveExactSize(contentUri, sizeBytes)
        require(actualSize > 0L) { "Ukuran file tidak valid ($actualSize byte)" }
        val safeMime = sanitizeMimeType(mimeType)
        val safeHeaderName = sanitizeAsciiHeaderValue(fileName)
        val uploadContext = currentCoroutineContext()
        val ioBuffer = ByteArray(ContentHasher.BUFFER_SIZE)

        val session = startUploadSession(
            accessToken = accessToken,
            safeHeaderName = safeHeaderName,
            safeMime = safeMime,
            totalSize = actualSize
        )

        val effectiveChunkSize = alignChunkSize(chunkSizeBytes, session.granularity)
        var offset = 0L
        var attemptsOnSession = 0
        var incompleteAttempts = 0
        var streamingDigest: MessageDigest? = MessageDigest.getInstance("SHA-256")
        var hashedBytes = 0L

        suspend fun finalizeUploadResult(token: String): UploadResult {
            val currentSize = resolveExactSize(contentUri, actualSize)
            if (currentSize != actualSize) {
                throw TransientApiException(409, "Ukuran file berubah saat upload ($actualSize -> $currentSize)")
            }
            val finalSha = if (streamingDigest != null && hashedBytes == actualSize) {
                streamingDigest!!.digest().toHexString()
            } else {
                ContentHasher.sha256(
                    contentResolver = contentResolver,
                    uri = contentUri,
                    onChunkRead = { uploadContext.ensureActive() },
                    buffer = ioBuffer
                )
            }
            return UploadResult(uploadToken = token, contentSha256 = finalSha)
        }

        while (offset < actualSize) {
            val remaining = actualSize - offset
            val partLength = minOf(effectiveChunkSize, remaining)
            val isFinal = (offset + partLength) >= actualSize
            val command = if (isFinal) "upload, finalize" else "upload"

            val trackThisChunk = streamingDigest != null && offset == hashedBytes
            if (!trackThisChunk) {
                streamingDigest = null
            }

            val body = ContentUriRequestBody(
                contentResolver = contentResolver,
                uri = contentUri,
                mimeType = safeMime,
                offset = offset,
                length = partLength,
                isCancelled = { !uploadContext.isActive },
                onBytesWritten = { buf, start, len ->
                    if (trackThisChunk) {
                        streamingDigest?.update(buf, start, len)
                        hashedBytes += len
                    }
                },
                onProgress = { chunkWritten -> onProgress(offset + chunkWritten, actualSize) },
                reusableBuffer = ioBuffer
            )
            val uploadRequest = Request.Builder()
                .url(session.uploadUrl)
                .header("Authorization", "Bearer $accessToken")
                .header("X-Goog-Upload-Command", command)
                .header("X-Goog-Upload-Offset", offset.toString())
                .post(body)
                .build()

            val outcome = try {
                apiHttpClient.newCall(uploadRequest).awaitResponse().use { resp ->
                    if (resp.code == 308) {
                        val received = resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull()
                        ChunkResponse.Incomplete(received)
                    } else if (resp.code == 404 || resp.code == 410) {
                        throw UploadSessionExpiredException(
                            resp.code,
                            "Upload session expired (HTTP ${resp.code})"
                        )
                    } else {
                        ensureSuccess(resp, "Upload bytes")
                        val uploadStatus = resp.header("X-Goog-Upload-Status")?.trim()?.lowercase(Locale.ROOT)
                        val receivedHeader = resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull()
                        val token = resp.body?.string()?.trim()?.takeIf { it.isNotBlank() }
                        when (uploadStatus) {
                            "cancelled" -> {
                                throw UploadSessionExpiredException(410, "Upload session cancelled or expired")
                            }
                            "active" -> {
                                val nextReceived = receivedHeader ?: if (isFinal) null else (offset + partLength)
                                ChunkResponse.Incomplete(nextReceived)
                            }
                            "final" -> {
                                if (!isFinal) {
                                    throw UploadSessionExpiredException(
                                        503,
                                        "Upload finalized prematurely before all bytes were sent ($offset+$partLength < $actualSize)"
                                    )
                                }
                                ChunkResponse.Finalized(
                                    token ?: throw TransientApiException(503, "Upload finalized without token")
                                )
                            }
                            else -> {
                                if (isFinal) {
                                    ChunkResponse.Finalized(
                                        token ?: throw IllegalStateException("Upload token kosong")
                                    )
                                } else {
                                    ChunkResponse.Incomplete(receivedHeader ?: (offset + partLength))
                                }
                            }
                        }
                    }
                }
            } catch (ex: UploadSessionExpiredException) {
                throw ex
            } catch (ex: Exception) {
                uploadContext.ensureActive()
                if (ex !is TransientApiException && ex !is IOException) throw ex
                attemptsOnSession++
                if (attemptsOnSession >= MAX_SESSION_QUERY_RETRIES) throw ex
                backoffChunkRetry(attemptsOnSession, (ex as? RetryAfterTransientException)?.retryAfterMs)
                when (val queried = queryUploadStatusWithRetry(accessToken, session.uploadUrl, actualSize)) {
                    is QueryStatusResult.Finalized -> {
                        if (!isFinal) {
                            throw UploadSessionExpiredException(
                                503,
                                "Upload session finalized prematurely before final chunk"
                            )
                        }
                        return@withContext finalizeUploadResult(queried.token)
                    }
                    is QueryStatusResult.Active -> {
                        if (queried.receivedBytes >= actualSize) {
                            throw TransientApiException(503, "Upload session active at full size without finalization")
                        }
                        if (queried.receivedBytes != hashedBytes) {
                            streamingDigest = null
                        }
                        offset = queried.receivedBytes
                        continue
                    }
                }
            }

            when (outcome) {
                is ChunkResponse.Finalized -> {
                    return@withContext finalizeUploadResult(outcome.token)
                }
                is ChunkResponse.Incomplete -> {
                    attemptsOnSession = 0
                    val nextOffset = when {
                        outcome.receivedBytes != null -> outcome.receivedBytes.coerceIn(0L, actualSize)
                        else -> when (val queried = queryUploadStatusWithRetry(accessToken, session.uploadUrl, actualSize)) {
                            is QueryStatusResult.Finalized -> {
                                if (!isFinal) {
                                    throw UploadSessionExpiredException(
                                        503,
                                        "Upload session finalized prematurely before final chunk"
                                    )
                                }
                                return@withContext finalizeUploadResult(queried.token)
                            }
                            is QueryStatusResult.Active -> queried.receivedBytes
                        }
                    }
                    if (nextOffset <= offset || nextOffset >= actualSize) {
                        incompleteAttempts++
                        if (incompleteAttempts >= MAX_SESSION_QUERY_RETRIES) {
                            throw TransientApiException(503, "Upload belum selesai setelah $incompleteAttempts respons 308")
                        }
                        backoffChunkRetry(incompleteAttempts, null)
                        if (nextOffset >= actualSize) {
                            when (val queried = queryUploadStatusWithRetry(accessToken, session.uploadUrl, actualSize)) {
                                is QueryStatusResult.Finalized -> {
                                    return@withContext finalizeUploadResult(queried.token)
                                }
                                is QueryStatusResult.Active -> {
                                    offset = if (queried.receivedBytes >= actualSize) offset else queried.receivedBytes
                                }
                            }
                        } else {
                            offset = nextOffset
                        }
                    } else {
                        incompleteAttempts = 0
                        offset = nextOffset
                    }
                    if (offset != hashedBytes) {
                        streamingDigest = null
                    }
                }
            }
        }

        throw IllegalStateException("Upload selesai tanpa menerima uploadToken")
    }

    private suspend fun backoffChunkRetry(attempt: Int, retryAfterMs: Long?) {
        val computed = if (retryAfterMs != null && retryAfterMs > 0L) {
            retryAfterMs.coerceAtMost(MAX_CHUNK_RETRY_DELAY_MS)
        } else {
            val exp = chunkRetryBaseDelayMs * (1L shl (attempt - 1).coerceIn(0, 4))
            exp.coerceAtMost(MAX_CHUNK_RETRY_DELAY_MS)
        }
        if (computed > 0L) {
            delay(computed)
        }
    }

    private suspend fun queryUploadStatusWithRetry(
        accessToken: String,
        uploadUrl: String,
        totalSize: Long
    ): QueryStatusResult {
        var attempt = 0
        while (true) {
            try {
                return queryUploadStatus(accessToken, uploadUrl, totalSize)
            } catch (ex: UploadSessionExpiredException) {
                throw ex
            } catch (ex: Exception) {
                currentCoroutineContext().ensureActive()
                if (ex !is TransientApiException && ex !is IOException) throw ex
                attempt++
                if (attempt >= MAX_SESSION_QUERY_RETRIES) throw ex
                backoffChunkRetry(attempt, (ex as? RetryAfterTransientException)?.retryAfterMs)
            }
        }
    }

    private class UploadSessionExpiredException(
        statusCode: Int,
        message: String
    ) : TransientApiException(statusCode, message)

    private class RetryAfterTransientException(
        statusCode: Int,
        message: String,
        val retryAfterMs: Long?
    ) : TransientApiException(statusCode, message)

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

        return apiHttpClient.newCall(startRequest).awaitResponse().use { resp ->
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

        return apiHttpClient.newCall(queryReq).awaitResponse().use { resp ->
            if (resp.code == 404 || resp.code == 410) {
                throw UploadSessionExpiredException(
                    resp.code,
                    "Upload session expired during status query (HTTP ${resp.code})"
                )
            }
            ensureSuccess(resp, "Query resumable upload")
            val status = resp.header("X-Goog-Upload-Status")?.trim()?.lowercase(Locale.ROOT)
            when (status) {
                "final" -> {
                    val token = resp.body?.string()?.trim()?.takeIf { it.isNotBlank() }
                        ?: throw UploadSessionExpiredException(503, "Upload session finalized without token")
                    QueryStatusResult.Finalized(token)
                }
                "cancelled" -> {
                    throw UploadSessionExpiredException(410, "Upload session cancelled or expired")
                }
                else -> {
                    val received = resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull() ?: 0L
                    QueryStatusResult.Active(received.coerceIn(0L, totalSize))
                }
            }
        }
    }

    override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = withContext(ioDispatcher) {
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

            val parsed = apiHttpClient.newCall(request).awaitResponse().use { resp ->
                ensureSuccess(resp, "List albums")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListAlbumsResponse>(raw)
            }
            all.addAll(parsed.albums.map { RemoteAlbumInfo(id = it.id, title = it.title) })
            pageToken = parsed.nextPageToken
        } while (!pageToken.isNullOrBlank() && seenTokens.size < MAX_ALBUM_PAGES)

        all
    }

    override suspend fun listAppMediaItems(accessToken: String): List<RemoteMediaInfo> {
        val all = ArrayList<RemoteMediaInfo>()
        listAppMediaItemsPaged(accessToken) { page ->
            all.addAll(page)
        }
        return all
    }

    override suspend fun listAppMediaItemsPaged(
        accessToken: String,
        onPage: suspend (List<RemoteMediaInfo>) -> Unit
    ): Int = withContext(ioDispatcher) {
        var totalObserved = 0
        var pageToken: String? = null
        val seenTokens = mutableSetOf<String>()
        val mimePool = HashMap<String, String>()
        var pages = 0

        do {
            currentCoroutineContext().ensureActive()
            val urlBuilder = StringBuilder("$baseUrl/v1/mediaItems?pageSize=100")
            if (!pageToken.isNullOrBlank()) {
                if (!seenTokens.add(pageToken)) break
                urlBuilder.append("&pageToken=").append(Uri.encode(pageToken))
            }
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val parsed = apiHttpClient.newCall(request).awaitResponse().use { resp ->
                ensureSuccess(resp, "List media items")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListMediaItemsResponse>(raw)
            }
            val pageItems = ArrayList<RemoteMediaInfo>(parsed.mediaItems.size)
            for (item in parsed.mediaItems) {
                val id = item.id.trim().takeIf { it.isNotEmpty() } ?: continue
                val name = item.filename?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val rawMime = item.mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mime = mimePool.getOrPut(rawMime) { rawMime }
                val created = parseCreationTimeMillis(item.mediaMetadata?.creationTime) ?: continue
                val width = item.mediaMetadata?.width?.content?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                val height = item.mediaMetadata?.height?.content?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                pageItems.add(
                    RemoteMediaInfo(
                        id = id,
                        fileName = name,
                        mimeType = mime,
                        creationTimeMillis = created,
                        width = width,
                        height = height
                    )
                )
            }
            if (pageItems.isNotEmpty()) {
                totalObserved += pageItems.size
                onPage(pageItems)
            }
            pageToken = parsed.nextPageToken
            pages++
        } while (!pageToken.isNullOrBlank() && pages < MAX_MEDIA_PAGES)

        totalObserved
    }

    private fun parseCreationTimeMillis(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            .getOrElse { runCatching { java.time.Instant.parse(value).toEpochMilli() }.getOrNull() }
    }

    override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo = withContext(ioDispatcher) {
        val payload = json.encodeToString(CreateAlbumRequest(NewAlbumPayload(title)))
        val request = Request.Builder()
            .url("$baseUrl/v1/albums")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        apiHttpClient.newCall(request).awaitResponse().use { resp ->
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
    ): List<BatchCreateOutcome> = withContext(ioDispatcher) {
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

        apiHttpClient.newCall(request).awaitResponse().use { resp ->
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
        return if (afdSize != null && afdSize >= 0L) afdSize else fallbackSize
    }

    private fun validateUploadUrl(rawUrl: String): String {
        val parsed = rawUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("X-Goog-Upload-URL tidak valid")
        val schemeOk = if (baseHttpUrl.isHttps) parsed.isHttps else parsed.scheme == baseHttpUrl.scheme
        val portOk = if (baseHttpUrl.isHttps) parsed.port == 443 else true
        val userInfoOk = parsed.username.isEmpty() && parsed.password.isEmpty()
        val hostOk = parsed.host == baseHttpUrl.host || parsed.host.endsWith(".googleapis.com")
        if (!schemeOk || !portOk || !userInfoOk || !hostOk) {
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

    private fun parseRetryAfterMillis(resp: Response): Long? {
        val raw = resp.header("Retry-After")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let { seconds ->
            return if (seconds > 0L) seconds * 1_000L else null
        }
        return null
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
        if (code == 408 || code == 429 || code in 500..599) {
            val retryAfterMs = if (code == 429 || code == 503) parseRetryAfterMillis(resp) else null
            if (retryAfterMs != null) {
                throw RetryAfterTransientException(code, "$operation: HTTP $code $errBody", retryAfterMs)
            }
            throw TransientApiException(code, "$operation: HTTP $code $errBody")
        }
        throw HttpApiException(code, "$operation gagal (HTTP $code): $errBody")
    }

    private companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 8L * 1024L * 1024L
        const val DEFAULT_CHUNK_RETRY_DELAY_MS = 500L
        const val MAX_CHUNK_RETRY_DELAY_MS = 15_000L
        const val MAX_SESSION_QUERY_RETRIES = 3
        const val MAX_ALBUM_PAGES = 100
        const val MAX_MEDIA_PAGES = 2_000
        const val MAX_ERROR_PEEK_BYTES = 512L
        const val MAX_ERROR_CHARS = 240
        val MIME_REGEX = Regex("^[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+$")
        val LINE_BREAK_REGEX = Regex("[\\r\\n]+")
    }
}
