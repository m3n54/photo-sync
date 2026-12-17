package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AlbumResolverTest {

    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun cachesAllRemoteAlbumsInSessionAndEvictsStaleBucket() = runTest {
        var listCalls = 0
        var createCalls = 0
        val fakeGateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = error("unused")

            override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> {
                listCalls++
                return listOf(
                    RemoteAlbumInfo("alb-cam", "Camera"),
                    RemoteAlbumInfo("alb-wa", "WhatsApp")
                )
            }

            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo {
                createCalls++
                return RemoteAlbumInfo("alb-new-$createCalls", title)
            }

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> = error("unused")
        }

        val resolver = AlbumResolver(db.folderAlbumDao(), fakeGateway)
        assertEquals("alb-cam", resolver.resolveOrCreateAlbumId("t", "Camera"))
        assertEquals("alb-wa", resolver.resolveOrCreateAlbumId("t", "WhatsApp"))
        assertEquals(1, listCalls)
        assertEquals(0, createCalls)

        resolver.evictBucket("Camera")
        assertEquals("alb-cam", resolver.resolveOrCreateAlbumId("t", "Camera"))
        assertEquals(2, listCalls)
    }
}
