package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateCheckerTest {

    private fun entity(id: Long, fp: String, status: SyncStatus) = SyncedItemEntity(
        mediaStoreId = id,
        fingerprint = fp,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = 1000L,
        status = status,
        googleMediaItemId = "g-$id",
        googleAlbumId = "a-1",
        errorMessage = null,
        updatedAt = 1L
    )

    @Test
    fun detectsSyncedByIdOrFingerprint() {
        val synced = listOf(entity(10L, "IMG_1.jpg_1000_500", SyncStatus.SYNCED))
        val byId = synced.associateBy { it.mediaStoreId }
        val byFp = synced.map { it.fingerprint }.toSet()

        assertTrue(DuplicateChecker.isAlreadySynced(10L, "other", byId, byFp))
        assertTrue(DuplicateChecker.isAlreadySynced(99L, "IMG_1.jpg_1000_500", byId, byFp))
    }

    @Test
    fun failedOrPendingItemsAreNotSkipped() {
        val items = listOf(entity(20L, "VID_2.mp4_2000_600", SyncStatus.FAILED))
        val byId = items.associateBy { it.mediaStoreId }
        val byFp = emptySet<String>()

        assertFalse(DuplicateChecker.isAlreadySynced(20L, "VID_2.mp4_2000_600", byId, byFp))
    }
}
