package com.m3n54.photosync.data.remote

import androidx.test.core.app.ApplicationProvider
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
class PhotosApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PhotosApiClient

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        client = PhotosApiClient(
            httpClient = OkHttpClient(),
            contentResolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver,
            baseUrl = server.url("/").toString().trimEnd('/')
        )
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun createsAlbumAndBatchesMediaItems() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"album-123","title":"Camera"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"newMediaItemResults":[{"uploadToken":"tok-1","status":{"message":"Success"},"mediaItem":{"id":"media-1"}}]}"""
                )
        )

        val album = client.createAlbum("access-tok", "Camera")
        assertEquals("album-123", album.id)

        val results = client.batchCreateMediaItems(
            accessToken = "access-tok",
            albumId = album.id,
            items = listOf(BatchUploadItem("IMG_1.jpg", "tok-1"))
        )
        assertEquals(1, results.size)
        assertEquals("media-1", results.first().mediaItem?.id)
    }
}
