package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.remote.PhotosApiClient
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncEngineTest {

    private lateinit var db: SyncDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
        server = MockWebServer()
        server.start()
    }

    @After
    fun teardown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun chunksBatchCreateByMax50ItemsAndRecordsSyncedStatus() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tempFile = java.io.File(context.cacheDir, "sample.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val items = (1L..52L).map { idx ->
            LocalMediaItem(
                mediaStoreId = idx,
                contentUri = Uri.fromFile(tempFile),
                displayName = "IMG_$idx.jpg",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 4L,
                dateTakenMillis = 1700000000000L + idx,
                dateModifiedSec = 1700000000L,
                isVideo = false
            )
        }

        val base = server.url("/").toString().trimEnd('/')
        // 52 resumable uploads (start + finalize each)
        repeat(52) { idx ->
            server.enqueue(MockResponse().setResponseCode(200).addHeader("X-Goog-Upload-URL", "$base/up/$idx"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("tok-$idx"))
        }
        // Album lookup + create
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"alb-cam","title":"Camera"}"""))
        // Batch 1 (50 items) + Batch 2 (2 items)
        val batch1Results = (0 until 50).joinToString(",") {
            """{"uploadToken":"tok-$it","status":{"message":"Success"},"mediaItem":{"id":"m-$it"}}"""
        }
        val batch2Results = (50 until 52).joinToString(",") {
            """{"uploadToken":"tok-$it","status":{"message":"Success"},"mediaItem":{"id":"m-$it"}}"""
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"newMediaItemResults":[$batch1Results]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"newMediaItemResults":[$batch2Results]}"""))

        val apiClient = PhotosApiClient(OkHttpClient(), context.contentResolver, base)
        val resolver = AlbumResolver(db.folderAlbumDao(), apiClient)
        val engine = SyncEngine(
            tokenProvider = { block -> block("fake-access-token") },
            syncItemDao = db.syncItemDao(),
            albumResolver = resolver,
            apiClient = apiClient,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items) { lastProgress = it }

        assertEquals(52, lastProgress.completedCount)
        assertEquals(0, lastProgress.failedCount)
        assertEquals(52, db.syncItemDao().getByStatus(SyncStatus.SYNCED).size)
    }
}
