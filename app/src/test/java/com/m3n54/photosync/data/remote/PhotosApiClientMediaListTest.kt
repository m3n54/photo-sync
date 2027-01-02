package com.m3n54.photosync.data.remote

import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.AuthExpiredException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhotosApiClientMediaListTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PhotosApiClient

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        client = PhotosApiClient(
            httpClient = OkHttpClient(),
            contentResolver = context.contentResolver,
            baseUrl = server.url("/").toString().trimEnd('/')
        )
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun listsAllPagesSkipsIncompleteItemsAndParsesCreationTime() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mediaItems":[
                    {"id":"m1","filename":"IMG_1.jpg","mimeType":"image/jpeg","mediaMetadata":{"creationTime":"2026-12-01T03:04:05Z","width":"4032","height":"3024"}},
                    {"id":"","filename":"no_id.jpg","mimeType":"image/jpeg","mediaMetadata":{"creationTime":"2026-12-01T03:04:05Z"}},
                    {"id":"m3","filename":"no_time.jpg","mimeType":"image/jpeg"}
                ],"nextPageToken":"tok 2"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mediaItems":[
                    {"id":"m2","filename":"VID_2.mp4","mimeType":"video/mp4","mediaMetadata":{"creationTime":"2026-12-02T00:00:00.500Z","width":1920,"height":1080}}
                ]}"""
            )
        )

        val items = client.listAppMediaItems("access-tok")

        assertEquals(listOf("m1", "m2"), items.map { it.id })
        assertEquals(java.time.Instant.parse("2026-12-01T03:04:05Z").toEpochMilli(), items[0].creationTimeMillis)
        assertEquals(4032, items[0].width)
        assertEquals(3024, items[0].height)
        assertEquals(java.time.Instant.parse("2026-12-02T00:00:00.500Z").toEpochMilli(), items[1].creationTimeMillis)
        assertEquals("video/mp4", items[1].mimeType)
        assertEquals(1920, items[1].width)
        assertEquals(1080, items[1].height)

        val first = server.takeRequest()
        assertTrue(first.path.orEmpty().startsWith("/v1/mediaItems?pageSize=100"))
        assertEquals("Bearer access-tok", first.getHeader("Authorization"))
        val second = server.takeRequest()
        assertTrue(second.path.orEmpty().contains("pageToken=tok%202"))
    }

    @Test
    fun mapsHttp401ToAuthExpired() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        try {
            client.listAppMediaItems("bad")
            fail("Expected AuthExpiredException")
        } catch (_: AuthExpiredException) {
            // expected
        }
    }

    @Test
    fun streamsPagesAndParsesNumericRfc3339TimezoneOffsets() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mediaItems":[
                    {"id":"m-offset","filename":"IMG_TZ.jpg","mimeType":"image/jpeg","mediaMetadata":{"creationTime":"2026-12-01T10:04:05+07:00","width":"4000","height":"3000"}}
                ],"nextPageToken":"page-2"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mediaItems":[
                    {"id":"m-utc","filename":"IMG_UTC.jpg","mimeType":"image/jpeg","mediaMetadata":{"creationTime":"2026-12-01T03:04:05Z","width":"4000","height":"3000"}}
                ]}"""
            )
        )

        val seenPages = mutableListOf<List<String>>()
        val collected = mutableListOf<com.m3n54.photosync.domain.RemoteMediaInfo>()
        val total = client.listAppMediaItemsPaged("access-tok") { page ->
            seenPages.add(page.map { it.id })
            collected.addAll(page)
        }

        assertEquals(2, total)
        assertEquals(listOf(listOf("m-offset"), listOf("m-utc")), seenPages)
        assertEquals(
            java.time.Instant.parse("2026-12-01T03:04:05Z").toEpochMilli(),
            collected[0].creationTimeMillis
        )
        assertEquals(collected[0].creationTimeMillis, collected[1].creationTimeMillis)
    }
}
