package com.m3n54.photosync.ui.gallery

import android.net.Uri
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GalleryViewModelTest {

    private fun sampleItem(id: Long, bucket: String, sizeBytes: Long = 1024L, isVideo: Boolean = false) =
        LocalMediaItem(
            mediaStoreId = id,
            contentUri = Uri.parse("content://media/$id"),
            displayName = "file_$id.jpg",
            bucketName = bucket,
            mimeType = if (isVideo) "video/mp4" else "image/jpeg",
            sizeBytes = sizeBytes,
            dateTakenMillis = 1700000000000L + id,
            dateModifiedSec = 1700000000L,
            isVideo = isVideo
        )

    @Test
    fun mergesMediaItemsWithSyncRecordsAndComputesFreeUpSpaceStats() {
        val item1 = sampleItem(1L, "Camera", 1024L)
        val item2 = sampleItem(2L, "WhatsApp", 2048L, isVideo = true)
        val synced = listOf(
            SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )

        val merged = GalleryStateMapper.merge(listOf(item1, item2), synced, selectedBucket = "All")
        assertEquals(2, merged.items.size)
        assertEquals(SyncStatus.SYNCED, merged.items[0].status)
        assertEquals(SyncStatus.PENDING, merged.items[1].status)
        assertEquals(listOf(2L), merged.pendingBackupIds)
        assertEquals(1, merged.freeUpEligibleItems.size)
        assertEquals(1024L, merged.freeUpBytes)
    }

    @Test
    fun respectsMonitoredFoldersInAllBucketAndPreservesLocalDeletedStatus() {
        val camPending = sampleItem(1L, "Camera")
        val ssPending = sampleItem(2L, "Screenshots")
        val deletedItem = sampleItem(3L, "Camera")
        val records = listOf(
            SyncedItemEntity(3L, deletedItem.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.LOCAL_DELETED, "g3", "a1", null, 1L)
        )

        val allMerged = GalleryStateMapper.merge(
            media = listOf(camPending, ssPending, deletedItem),
            records = records,
            selectedBucket = "All",
            settings = SyncSettings(monitorAllFolders = false, monitoredFolders = setOf("Camera"))
        )
        assertEquals(listOf(1L), allMerged.pendingBackupIds)
        assertEquals(SyncStatus.LOCAL_DELETED, allMerged.items[2].status)
        assertEquals(0, allMerged.freeUpEligibleItems.size)

        val screenshotsOnly = GalleryStateMapper.merge(
            media = listOf(camPending, ssPending, deletedItem),
            records = records,
            selectedBucket = "Screenshots",
            settings = SyncSettings(monitorAllFolders = false, monitoredFolders = setOf("Camera"))
        )
        assertEquals(listOf(2L), screenshotsOnly.pendingBackupIds)
    }
}
