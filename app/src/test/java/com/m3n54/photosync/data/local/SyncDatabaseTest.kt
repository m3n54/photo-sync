package com.m3n54.photosync.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncDatabaseTest {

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
    fun insertAndQuerySyncedItemsAndAlbums() = runTest {
        val item = SyncedItemEntity(
            mediaStoreId = 1L,
            fingerprint = "IMG_001.jpg_512_100",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 512L,
            status = SyncStatus.SYNCED,
            googleMediaItemId = "g1",
            googleAlbumId = "alb1",
            errorMessage = null,
            updatedAt = 100L
        )
        db.syncItemDao().upsert(item)
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "alb1", "Camera", 100L))

        val items = db.syncItemDao().observeAll().first()
        val album = db.folderAlbumDao().getByBucket("Camera")

        assertEquals(1, items.size)
        assertEquals(SyncStatus.SYNCED, items.first().status)
        assertEquals("alb1", album?.googleAlbumId)
    }
}
