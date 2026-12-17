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

    @Test
    fun updateStatusForIdsChunksOver1200IdsWithoutSqliteVariableOverflow() = runTest {
        val entities = (1L..1205L).map { id ->
            SyncedItemEntity(
                mediaStoreId = id,
                fingerprint = "fp_$id",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "g$id",
                googleAlbumId = "a1",
                errorMessage = null,
                updatedAt = 10L,
                contentSha256 = "sha_$id"
            )
        }
        db.syncItemDao().upsertAll(entities)

        val ids = entities.map { it.mediaStoreId }
        db.syncItemDao().updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, 200L)

        val deleted = db.syncItemDao().getByStatus(SyncStatus.LOCAL_DELETED)
        assertEquals(1205, deleted.size)
        assertEquals("sha_1205", deleted.first { it.mediaStoreId == 1205L }.contentSha256)

        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "alb1", "Camera", 10L))
        db.folderAlbumDao().deleteByBucket("Camera")
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
    }

    @Test
    fun getByIdsResetStaleStatusAndAlbumUpsertAllWorkCorrectly() = runTest {
        val entities = (1L..1205L).map { id ->
            SyncedItemEntity(
                mediaStoreId = id,
                fingerprint = "fp_$id",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = if (id <= 3L) SyncStatus.UPLOADING else SyncStatus.SYNCED,
                googleMediaItemId = null,
                googleAlbumId = null,
                errorMessage = null,
                updatedAt = 10L,
                contentSha256 = "sha_$id"
            )
        }
        db.syncItemDao().upsertAll(entities)

        assertEquals(emptyList<SyncedItemEntity>(), db.syncItemDao().getByIds(emptyList()))
        val fetched = db.syncItemDao().getByIds(entities.map { it.mediaStoreId })
        assertEquals(1205, fetched.size)

        db.syncItemDao().resetStaleStatus(SyncStatus.UPLOADING, SyncStatus.PENDING, 300L)
        val pending = db.syncItemDao().getByStatus(SyncStatus.PENDING)
        assertEquals(3, pending.size)
        assertEquals(300L, pending.first().updatedAt)

        db.folderAlbumDao().upsertAll(
            listOf(
                FolderAlbumEntity("Camera", "alb1", "Camera", 10L),
                FolderAlbumEntity("Screenshots", "alb2", "Screenshots", 20L)
            )
        )
        assertEquals("alb2", db.folderAlbumDao().getByBucket("Screenshots")?.googleAlbumId)
    }
}
