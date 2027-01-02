package com.m3n54.photosync.data.remote

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.HttpApiException
import com.m3n54.photosync.domain.TransientApiException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PhotosApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PhotosApiClient
    private lateinit var context: android.content.Context

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
        client = PhotosApiClient(
            httpClient = OkHttpClient(),
            contentResolver = context.contentResolver,
            baseUrl = server.url("/").toString().trimEnd('/'),
            chunkSizeBytes = 4L,
            chunkRetryBaseDelayMs = 0L
        )
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun createsAlbumAndBatchesMediaItemsWithTokenMatching() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"album-123","title":"Camera"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"newMediaItemResults":[{"uploadToken":"tok-1","status":{"message":"Success"},"mediaItem":{"id":"media-1"}},{"uploadToken":"tok-2","status":{}}]}"""
            )
        )

        val album = client.createAlbum("access-tok", "Camera")
        assertEquals("album-123", album.id)

        val results = client.batchCreateMediaItems(
            accessToken = "access-tok",
            albumId = album.id,
            items = listOf(BatchUploadItem("IMG_1.jpg", "tok-1"), BatchUploadItem("IMG_2.jpg", "tok-2"))
        )
        assertEquals(2, results.size)
        assertTrue(results[0].success)
        assertEquals("media-1", results[0].mediaItemId)
        assertFalse(results[1].success)
    }

    @Test
    fun uploadsInChunksSanitizesNonAsciiHeaderAndResumesFromQueryOffset() = runTest {
        val sampleFile = File(context.cacheDir, "chunked_test.bin").apply {
            writeBytes("ABCDEFGHIJ".toByteArray()) // 10 bytes
        }
        val base = server.url("/").toString().trimEnd('/')

        // 1. start session with granularity = 4
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-1")
                .addHeader("X-Goog-Upload-Chunk-Granularity", "4")
        )
        // 2. chunk 0..3 -> 308 Resume Incomplete
        server.enqueue(MockResponse().setResponseCode(308).addHeader("X-Goog-Upload-Size-Received", "4"))
        // 3. chunk 4..7 -> simulated 503 transient interruption
        server.enqueue(MockResponse().setResponseCode(503).setBody("try again"))
        // 4. resume query reports 4 bytes already received
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "active")
                .addHeader("X-Goog-Upload-Size-Received", "4")
        )
        // 5. re-upload chunk 4..7 -> 308
        server.enqueue(MockResponse().setResponseCode(308).addHeader("X-Goog-Upload-Size-Received", "8"))
        // 6. final chunk 8..9 -> 200 final token
        server.enqueue(MockResponse().setResponseCode(200).setBody("final-upload-token"))

        val progressEvents = mutableListOf<Long>()
        val result = client.uploadResumable(
            accessToken = "tok",
            contentUri = Uri.fromFile(sampleFile),
            fileName = "Foto Ulang Tahun 🎂.jpg\r\n",
            mimeType = "image/jpeg",
            sizeBytes = 10L,
            onProgress = { written, _ -> progressEvents.add(written) }
        )

        assertEquals("final-upload-token", result.uploadToken)
        assertTrue(result.contentSha256.length == 64)
        assertEquals(10L, progressEvents.last())

        val startReq = server.takeRequest()
        val headerFileName = startReq.getHeader("X-Goog-Upload-File-Name").orEmpty()
        assertFalse(headerFileName.contains("🎂"))
        assertFalse(headerFileName.contains("\n"))

        server.takeRequest() // chunk 0..3
        server.takeRequest() // failed chunk 4..7
        val queryReq = server.takeRequest()
        assertEquals("query", queryReq.getHeader("X-Goog-Upload-Command"))
        val resumedChunkReq = server.takeRequest()
        assertEquals("4", resumedChunkReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("EFGH", resumedChunkReq.body.readUtf8())
        val finalChunkReq = server.takeRequest()
        assertEquals("8", finalChunkReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("upload, finalize", finalChunkReq.getHeader("X-Goog-Upload-Command"))
        assertEquals("IJ", finalChunkReq.body.readUtf8())
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsUntrustedUploadUrlHost() = runTest {
        val sampleFile = File(context.cacheDir, "untrusted.bin").apply { writeBytes(byteArrayOf(1, 2)) }
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "http://evil.example.com/steal")
        )
        client.uploadResumable("tok", Uri.fromFile(sampleFile), "a.jpg", "image/jpeg", 2L)
    }

    @Test(expected = AuthExpiredException::class)
    fun maps401ToAuthExpiredException() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        client.listAppAlbums("bad-tok")
    }

    @Test(expected = TransientApiException::class)
    fun maps429ToTransientApiException() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
        client.createAlbum("tok", "Camera")
    }

    @Test(expected = HttpApiException::class)
    fun maps400ToHttpApiExceptionWithCappedBody() = runTest {
        val hugeBody = "x".repeat(4000)
        server.enqueue(MockResponse().setResponseCode(400).setBody(hugeBody))
        try {
            client.createAlbum("tok", "Camera")
        } catch (ex: HttpApiException) {
            assertEquals(400, ex.statusCode)
            assertTrue(ex.message!!.length < 400)
            throw ex
        }
    }

    @Test
    fun paginatesAlbumsAndStopsOnRepeatedNextPageToken() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[{"id":"a1","title":"One"}],"nextPageToken":"p2"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[{"id":"a2","title":"Two"}],"nextPageToken":"p2"}"""))

        val albums = client.listAppAlbums("tok")
        assertEquals(2, albums.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroByteUpload() = runTest {
        val emptyFile = File(context.cacheDir, "empty_test.bin").apply { writeBytes(ByteArray(0)) }
        client.uploadResumable("tok", Uri.fromFile(emptyFile), "empty.jpg", "image/jpeg", 0L)
    }

    @Test
    fun retriesFinalChunkWhen308ReturnedThen200WithToken() = runTest {
        val sampleFile = File(context.cacheDir, "final_308.bin").apply {
            writeBytes("ABCD".toByteArray()) // 4 bytes = single final chunk
        }
        val base = server.url("/").toString().trimEnd('/')

        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-308")
        )
        // Final chunk returns 308 with partial receipt (2 bytes)
        server.enqueue(
            MockResponse().setResponseCode(308)
                .addHeader("X-Goog-Upload-Size-Received", "2")
        )
        // Retry remaining 2..3 -> 200 with token
        server.enqueue(MockResponse().setResponseCode(200).setBody("tok-after-308"))

        val result = client.uploadResumable(
            accessToken = "tok",
            contentUri = Uri.fromFile(sampleFile),
            fileName = "final308.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4L
        )
        assertEquals("tok-after-308", result.uploadToken)

        server.takeRequest() // start
        val firstFinalReq = server.takeRequest()
        assertEquals("0", firstFinalReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("ABCD", firstFinalReq.body.readUtf8())

        val secondFinalReq = server.takeRequest()
        assertEquals("2", secondFinalReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("upload, finalize", secondFinalReq.getHeader("X-Goog-Upload-Command"))
        assertEquals("CD", secondFinalReq.body.readUtf8())
    }

    @Test(expected = TransientApiException::class)
    fun throwsTransientWhenFinalChunkRepeats308ExceedingRetries() = runTest {
        val sampleFile = File(context.cacheDir, "loop_308.bin").apply {
            writeBytes("ABCD".toByteArray())
        }
        val base = server.url("/").toString().trimEnd('/')

        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-loop")
        )
        repeat(4) {
            server.enqueue(
                MockResponse().setResponseCode(308)
                    .addHeader("X-Goog-Upload-Size-Received", "0")
            )
        }

        client.uploadResumable("tok", Uri.fromFile(sampleFile), "loop.jpg", "image/jpeg", 4L)
    }

    @Test
    fun recoversTokenWhenQueryReportsFinalStatusWithBody() = runTest {
        val sampleFile = File(context.cacheDir, "query_final_ok.bin").apply {
            writeBytes("ABCD".toByteArray())
        }
        val base = server.url("/").toString().trimEnd('/')

        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-query-final")
        )
        // Interrupted after server actually finalized
        server.enqueue(MockResponse().setResponseCode(503).setBody("interrupted"))
        // Query reports final with token in body
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "final")
                .addHeader("X-Goog-Upload-Size-Received", "4")
                .setBody("recovered-final-token")
        )

        val result = client.uploadResumable(
            accessToken = "tok",
            contentUri = Uri.fromFile(sampleFile),
            fileName = "final_query.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 4L
        )
        assertEquals("recovered-final-token", result.uploadToken)
    }

    @Test(expected = TransientApiException::class)
    fun throwsTransientWhenQueryReportsFinalStatusWithoutToken() = runTest {
        val sampleFile = File(context.cacheDir, "query_final_empty.bin").apply {
            writeBytes("ABCD".toByteArray())
        }
        val base = server.url("/").toString().trimEnd('/')

        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-query-empty")
        )
        server.enqueue(MockResponse().setResponseCode(503).setBody("interrupted"))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "final")
                .addHeader("X-Goog-Upload-Size-Received", "4")
                .setBody("")
        )

        client.uploadResumable("tok", Uri.fromFile(sampleFile), "empty_final.jpg", "image/jpeg", 4L)
    }

    @Test
    fun uploadResumableHandlesHttp200ScottyActivePartialAndCancelledStatuses() = runTest {
        val sampleFile = File(context.cacheDir, "scotty_200.bin").apply {
            writeBytes("ABCDEFGH".toByteArray()) // 8 bytes, chunk=4
        }
        val base = server.url("/").toString().trimEnd('/')

        // Case 1: HTTP 200 with X-Goog-Upload-Status: active & partial received=2 on first chunk
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-scotty-1")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "active")
                .addHeader("X-Goog-Upload-Size-Received", "2")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "active")
                .addHeader("X-Goog-Upload-Size-Received", "6")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "final")
                .setBody("scotty-final-tok")
        )

        val result = client.uploadResumable("tok", Uri.fromFile(sampleFile), "scotty.bin", "image/jpeg", 8L)
        assertEquals("scotty-final-tok", result.uploadToken)
        assertEquals(64, result.contentSha256.length)

        // Case 2: HTTP 200 with X-Goog-Upload-Status: cancelled -> throws TransientApiException
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-scotty-2")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "cancelled")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "cancelled")
        )

        var threwTransient = false
        try {
            client.uploadResumable("tok", Uri.fromFile(sampleFile), "scotty2.bin", "image/jpeg", 8L)
        } catch (_: TransientApiException) {
            threwTransient = true
        }
        assertTrue(threwTransient)
    }

    @Test
    fun rejectsPrematureFinalStatusBeforeFinalChunkAndRetriesHttp410WithoutQuery() = runTest {
        val sampleFile = File(context.cacheDir, "premature_final.bin").apply {
            writeBytes("ABCDEFGH".toByteArray()) // 8 bytes, chunk=4
        }
        val base = server.url("/").toString().trimEnd('/')

        // Case 1: Non-final chunk (4/8 bytes) returns X-Goog-Upload-Status: final -> must throw TransientApiException
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-premature")
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "final")
                .setBody("premature-token")
        )
        var prematureFailed = false
        try {
            client.uploadResumable("tok", Uri.fromFile(sampleFile), "premature.bin", "image/jpeg", 8L)
        } catch (_: TransientApiException) {
            prematureFailed = true
        }
        assertTrue(prematureFailed)
        assertEquals(2, server.requestCount) // start + chunk 1 only, no redundant query

        // Case 2: HTTP 410 on chunk upload throws TransientApiException immediately without redundant query
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-410")
        )
        server.enqueue(MockResponse().setResponseCode(410).setBody("gone"))
        var expiredFailed = false
        try {
            client.uploadResumable("tok", Uri.fromFile(sampleFile), "expired.bin", "image/jpeg", 8L)
        } catch (_: TransientApiException) {
            expiredFailed = true
        }
        assertTrue(expiredFailed)
        assertEquals(4, server.requestCount) // +2 (start + 410 chunk), no query
    }

    @Test
    fun retriesTransientQueryUploadStatusFailureWithoutRestartingFromZero() = runTest {
        val sampleFile = File(context.cacheDir, "query_retry.bin").apply {
            writeBytes("ABCDEFGH".toByteArray()) // 8 bytes, chunk=4
        }
        val base = server.url("/").toString().trimEnd('/')

        // 1. start session
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-qretry")
                .addHeader("X-Goog-Upload-Chunk-Granularity", "4")
        )
        // 2. chunk 0..3 succeeds -> 308
        server.enqueue(MockResponse().setResponseCode(308).addHeader("X-Goog-Upload-Size-Received", "4"))
        // 3. chunk 4..7 hits transient 503
        server.enqueue(MockResponse().setResponseCode(503).setBody("blip"))
        // 4. first query also hits transient 503
        server.enqueue(MockResponse().setResponseCode(503).setBody("query blip"))
        // 5. retried query succeeds -> offset 4
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "active")
                .addHeader("X-Goog-Upload-Size-Received", "4")
        )
        // 6. resumed final chunk 4..7 succeeds -> 200
        server.enqueue(MockResponse().setResponseCode(200).setBody("token-after-query-retry"))

        val result = client.uploadResumable(
            accessToken = "tok",
            contentUri = Uri.fromFile(sampleFile),
            fileName = "qretry.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 8L
        )
        assertEquals("token-after-query-retry", result.uploadToken)
    }

    @Test
    fun acceptsApiStatusCodeZeroWithEmptyMessage() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"newMediaItemResults":[{"uploadToken":"tok-1","status":{"code":0,"message":""},"mediaItem":{"id":"media-1"}}]}"""
            )
        )
        val results = client.batchCreateMediaItems(
            accessToken = "access-tok",
            albumId = null,
            items = listOf(BatchUploadItem("IMG_1.jpg", "tok-1"))
        )
        assertEquals(1, results.size)
        assertTrue(results[0].success)
        assertEquals("media-1", results[0].mediaItemId)
    }
}
