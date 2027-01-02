package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StorageAnalyzerTest {

    private val mb = 1024L * 1024L

    private fun item(
        id: Long,
        bucket: String = "Camera",
        sizeBytes: Long = 2L * mb,
        isVideo: Boolean = false,
        takenMillis: Long = 1_700_000_000_000L + id * 1000L
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = if (isVideo) "VID_$id.mp4" else "IMG_$id.jpg",
        bucketName = bucket,
        mimeType = if (isVideo) "video/mp4" else "image/jpeg",
        sizeBytes = sizeBytes,
        dateTakenMillis = takenMillis,
        dateModifiedSec = takenMillis / 1000L,
        isVideo = isVideo,
        width = 4000,
        height = 3000
    )

    private fun rec(
        item: LocalMediaItem,
        status: SyncStatus,
        googleId: String? = "g-${item.mediaStoreId}",
        sha: String? = "sha-${item.mediaStoreId}",
        error: String? = null,
        fingerprint: String = item.fingerprint
    ) = GallerySyncRecord(
        mediaStoreId = item.mediaStoreId,
        fingerprint = fingerprint,
        bucketName = item.bucketName,
        status = status,
        errorMessage = error,
        googleMediaItemId = googleId,
        contentSha256 = sha
    )

    @Test
    fun partitionsAllStatusesMutuallyExclusivelyAndSumsBytesAccurately() {
        val syncedVerified = item(1, "Camera", 12 * mb)
        val syncedUnverified = item(2, "Camera", 8 * mb)
        val pendingFresh = item(3, "Screenshots", 4 * mb)
        val failedOld = item(4, "Downloads", 15 * mb, isVideo = true, takenMillis = 1_700_000_001_000L)
        val failedNew = item(5, "Downloads", 30 * mb, isVideo = true, takenMillis = 1_700_000_009_000L)
        val uploading = item(6, "Camera", 6 * mb)
        val editedAfterSync = item(7, "Camera", 10 * mb)

        val records = listOf(
            rec(syncedVerified, SyncStatus.SYNCED),
            rec(syncedUnverified, SyncStatus.SYNCED, sha = null),
            rec(failedOld, SyncStatus.FAILED, googleId = null, sha = null, error = "Timeout 504"),
            rec(failedNew, SyncStatus.FAILED, googleId = null, sha = null, error = "Quota exceeded"),
            rec(uploading, SyncStatus.UPLOADING, googleId = null, sha = null),
            rec(editedAfterSync, SyncStatus.SYNCED, fingerprint = "stale-old-fingerprint")
        )

        val insights = StorageAnalyzer.analyze(
            media = listOf(syncedVerified, syncedUnverified, pendingFresh, failedOld, failedNew, uploading, editedAfterSync),
            records = records,
            folderSortMode = FolderSortMode.TOTAL_SIZE
        )

        assertEquals(7, insights.totalCount)
        assertEquals((12 + 8 + 4 + 15 + 30 + 6 + 10) * mb, insights.totalBytes)

        // Exact partition counts & bytes
        assertEquals(listOf(1L), insights.freeUpItems.map { it.mediaStoreId })
        assertEquals(12 * mb, insights.freeUpBytes)
        assertEquals(1, insights.syncedUnverifiedCount)
        assertEquals(8 * mb, insights.syncedUnverifiedBytes)
        assertEquals(2, insights.pendingOnlyCount) // pendingFresh + editedAfterSync
        assertEquals(14 * mb, insights.pendingOnlyBytes)
        assertEquals(1, insights.uploadingCount)
        assertEquals(6 * mb, insights.uploadingBytes)
        assertEquals(listOf(5L, 4L), insights.failedItems.map { it.media.mediaStoreId }) // newest first
        assertEquals("Quota exceeded", insights.failedItems[0].errorMessage)
        assertEquals("Timeout 504", insights.failedItems[1].errorMessage)
        assertEquals(45 * mb, insights.failedBytes)

        val summedCount = insights.freeUpItems.size +
            insights.syncedUnverifiedCount +
            insights.pendingOnlyCount +
            insights.uploadingCount +
            insights.failedItems.size
        val summedBytes = insights.freeUpBytes +
            insights.syncedUnverifiedBytes +
            insights.pendingOnlyBytes +
            insights.uploadingBytes +
            insights.failedBytes
        assertEquals(insights.totalCount, summedCount)
        assertEquals(insights.totalBytes, summedBytes)

        // Pending backup IDs includes PENDING + FAILED + editedAfterSync, excludes SYNCED & UPLOADING
        assertEquals(setOf(3L, 4L, 5L, 7L), insights.allPendingBackupIds.toSet())
    }

    @Test
    fun sortsFoldersByTotalSizeFreeUpSizeAndPendingCount() {
        val cam1 = item(1, "Camera", 20 * mb)
        val cam2 = item(2, "Camera", 5 * mb)
        val dl1 = item(3, "Downloads", 40 * mb)
        val ss1 = item(4, "Screenshots", 2 * mb)
        val ss2 = item(5, "Screenshots", 2 * mb)
        val ss3 = item(6, "Screenshots", 2 * mb)

        val media = listOf(cam1, cam2, dl1, ss1, ss2, ss3)
        val records = listOf(
            rec(cam1, SyncStatus.SYNCED),
            rec(cam2, SyncStatus.SYNCED),
            rec(dl1, SyncStatus.PENDING, googleId = null, sha = null)
        )

        val byTotal = StorageAnalyzer.analyze(media, records, FolderSortMode.TOTAL_SIZE)
        assertEquals(listOf("Downloads", "Camera", "Screenshots"), byTotal.folderBreakdowns.map { it.bucketName })
        assertEquals(1.0f, byTotal.folderBreakdowns[1].syncedFraction, 0.001f)

        val byFreeUp = StorageAnalyzer.analyze(media, records, FolderSortMode.FREE_UP_SIZE)
        assertEquals("Camera", byFreeUp.folderBreakdowns.first().bucketName)
        assertEquals(25 * mb, byFreeUp.folderBreakdowns.first().freeUpBytes)

        val byPending = StorageAnalyzer.analyze(media, records, FolderSortMode.PENDING_COUNT)
        assertEquals("Screenshots", byPending.folderBreakdowns.first().bucketName)
        assertEquals(3, byPending.folderBreakdowns.first().pendingBackupIds.size)
    }

    @Test
    fun filtersLargeMediaByThresholdAndVideosOnlySortedLargestFirst() {
        val smallImg = item(1, sizeBytes = 3 * mb, isVideo = false)
        val bigImg = item(2, sizeBytes = 15 * mb, isVideo = false)
        val mediumVid = item(3, sizeBytes = 12 * mb, isVideo = true)
        val hugeVid = item(4, sizeBytes = 60 * mb, isVideo = true)

        val insights = StorageAnalyzer.analyze(
            media = listOf(smallImg, bigImg, mediumVid, hugeVid),
            records = listOf(rec(hugeVid, SyncStatus.SYNCED))
        )

        val over10All = StorageAnalyzer.filterLargeItems(insights, LargeMediaPreset.MB_10, videosOnly = false)
        assertEquals(listOf(4L, 2L, 3L), over10All.items.map { it.media.mediaStoreId })
        assertEquals((60 + 15 + 12) * mb, over10All.totalBytes)
        assertEquals(listOf(4L), over10All.freeUpItems.map { it.mediaStoreId })
        assertEquals(60 * mb, over10All.freeUpBytes)
        assertEquals(listOf(2L, 3L), over10All.pendingBackupIds)

        val over10Videos = StorageAnalyzer.filterLargeItems(insights, LargeMediaPreset.MB_10, videosOnly = true)
        assertEquals(listOf(4L, 3L), over10Videos.items.map { it.media.mediaStoreId })

        val over50 = StorageAnalyzer.filterLargeItems(insights, LargeMediaPreset.MB_50, videosOnly = false)
        assertEquals(listOf(4L), over50.items.map { it.media.mediaStoreId })
    }

    @Test
    fun formatsBytesSafelyAcrossAllUnitsAndHandlesEmptyAndNegativeSizes() {
        assertEquals("0 B", StorageAnalyzer.formatBytes(-50L))
        assertEquals("512 B", StorageAnalyzer.formatBytes(512L))
        assertTrue(StorageAnalyzer.formatBytes(2048L).endsWith("KB"))
        assertTrue(StorageAnalyzer.formatBytes(5L * mb).endsWith("MB"))
        assertTrue(StorageAnalyzer.formatBytes(2L * 1024L * mb).endsWith("GB"))

        val empty = StorageAnalyzer.analyze(emptyList(), emptyList())
        assertEquals(0, empty.totalCount)
        assertEquals(0L, empty.totalBytes)
        assertTrue(empty.folderBreakdowns.isEmpty())
    }
}
