package com.m3n54.photosync.ui.gallery

import android.net.Uri
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GalleryViewModelTest {

    @Test
    fun mergesMediaItemsWithSyncRecordsAndComputesFreeUpSpaceStats() {
        val item1 = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/1"),
            displayName = "a.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 1024L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
        val item2 = item1.copy(mediaStoreId = 2L, displayName = "b.mp4", bucketName = "WhatsApp", sizeBytes = 2048L, isVideo = true)
        val synced = listOf(
            SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )

        val merged = GalleryStateMapper.merge(listOf(item1, item2), synced, selectedBucket = "All")
        assertEquals(2, merged.items.size)
        assertEquals(SyncStatus.SYNCED, merged.items[0].status)
        assertEquals(SyncStatus.PENDING, merged.items[1].status)
        assertEquals(1, merged.freeUpEligibleItems.size)
        assertEquals(1024L, merged.freeUpBytes)
    }
}
