package com.m3n54.photosync.domain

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
class PendingQueueFilterTest {

    private fun media(id: Long, bucket: String) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = "file_$id.jpg",
        bucketName = bucket,
        mimeType = "image/jpeg",
        sizeBytes = 1024L,
        dateTakenMillis = 1700000000000L + id,
        dateModifiedSec = 1700000000L,
        isVideo = false
    )

    private fun record(item: LocalMediaItem, status: SyncStatus) = SyncedItemEntity(
        mediaStoreId = item.mediaStoreId,
        fingerprint = item.fingerprint,
        bucketName = item.bucketName,
        mimeType = item.mimeType,
        sizeBytes = item.sizeBytes,
        status = status,
        googleMediaItemId = null,
        googleAlbumId = null,
        errorMessage = null,
        updatedAt = 1L
    )

    @Test
    fun filtersUnsyncedItemsAndRespectsMonitoredFolders() {
        val camPending = media(1L, "Camera")
        val camSynced = media(2L, "Camera")
        val waFailed = media(3L, "WhatsApp Images")
        val ssPending = media(4L, "Screenshots")
        val deletedItem = media(5L, "Camera")

        val allMedia = listOf(camPending, camSynced, waFailed, ssPending, deletedItem)
        val records = listOf(
            record(camSynced, SyncStatus.SYNCED),
            record(waFailed, SyncStatus.FAILED),
            record(deletedItem, SyncStatus.LOCAL_DELETED)
        )

        val allFolders = PendingQueueFilter.selectPendingItems(
            media = allMedia,
            records = records,
            settings = SyncSettings(monitorAllFolders = true)
        )
        assertEquals(listOf(1L, 3L, 4L), allFolders.map { it.mediaStoreId })

        val onlyCameraAndWhatsApp = PendingQueueFilter.selectPendingItems(
            media = allMedia,
            records = records,
            settings = SyncSettings(
                monitorAllFolders = false,
                monitoredFolders = setOf("Camera", "WhatsApp Images")
            )
        )
        assertEquals(listOf(1L, 3L), onlyCameraAndWhatsApp.map { it.mediaStoreId })
    }

    @Test
    fun includesInPlaceEditedMediaEvenWhenSameMediaStoreIdWasPreviouslySynced() {
        val original = media(10L, "Camera")
        val edited = original.copy(sizeBytes = 2048L, dateModifiedSec = 1700000999L)
        val records = listOf(record(original, SyncStatus.SYNCED))

        val pending = PendingQueueFilter.selectPendingItems(
            media = listOf(edited),
            records = records,
            settings = SyncSettings(monitorAllFolders = true)
        )

        assertEquals(listOf(10L), pending.map { it.mediaStoreId })
    }
}
