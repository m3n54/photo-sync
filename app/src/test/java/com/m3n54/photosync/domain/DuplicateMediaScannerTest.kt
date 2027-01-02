package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DuplicateMediaScannerTest {

    private val mb = 1024L * 1024L

    private fun item(
        id: Long,
        bucket: String = "Camera",
        sizeBytes: Long = 5L * mb,
        isVideo: Boolean = false,
        takenMillis: Long = 1_700_000_000_000L + id * 1000L,
        modifiedSec: Long = takenMillis / 1000L
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = if (isVideo) "VID_$id.mp4" else "IMG_$id.jpg",
        bucketName = bucket,
        mimeType = if (isVideo) "video/mp4" else "image/jpeg",
        sizeBytes = sizeBytes,
        dateTakenMillis = takenMillis,
        dateModifiedSec = modifiedSec,
        isVideo = isVideo,
        width = 4000,
        height = 3000
    )

    private fun syncedRec(item: LocalMediaItem, sha: String? = "sha-verified") = GallerySyncRecord(
        mediaStoreId = item.mediaStoreId,
        fingerprint = item.fingerprint,
        bucketName = item.bucketName,
        status = SyncStatus.SYNCED,
        errorMessage = null,
        googleMediaItemId = "g-${item.mediaStoreId}",
        contentSha256 = sha
    )

    @Test
    fun phase1PrefiltersOnlySameSizeAndTypeSkippingUniqueAndZeroByteFiles() {
        val unique = item(1, sizeBytes = 100L)
        val zeroA = item(2, sizeBytes = 0L)
        val zeroB = item(3, sizeBytes = 0L)
        val imgSameSize = item(4, sizeBytes = 500L, isVideo = false)
        val vidSameSize = item(5, sizeBytes = 500L, isVideo = true)
        val dupSmallA = item(6, sizeBytes = 200L)
        val dupSmallB = item(7, sizeBytes = 200L)
        val dupBigA = item(8, sizeBytes = 900L)
        val dupBigB = item(9, sizeBytes = 900L)

        val candidates = DuplicateMediaScanner.findSizeCollisionCandidates(
            listOf(unique, zeroA, zeroB, imgSameSize, vidSameSize, dupSmallA, dupSmallB, dupBigA, dupBigB)
        )

        // Largest collision group first, excluding unique/zero/cross-type files
        assertEquals(listOf(8L, 9L, 6L, 7L), candidates.map { it.mediaStoreId })
    }

    @Test
    fun scanRawHashesOnlyCandidatesSeparatesFalseCollisionsAndSkipsUnreadableFiles() = runTest {
        val unique = item(1, sizeBytes = 1 * mb)
        val trueDupA = item(2, bucket = "WhatsApp Images", sizeBytes = 5 * mb, takenMillis = 2000L)
        val trueDupB = item(3, bucket = "Camera", sizeBytes = 5 * mb, takenMillis = 1000L)
        val falseCollision = item(4, bucket = "Downloads", sizeBytes = 5 * mb, takenMillis = 3000L)
        val unreadable = item(5, bucket = "Downloads", sizeBytes = 5 * mb, takenMillis = 4000L)

        val hashedIds = mutableListOf<String>()
        val progressEvents = mutableListOf<DuplicateScanProgress>()

        val raw = DuplicateMediaScanner.scanRaw(
            media = listOf(unique, trueDupA, trueDupB, falseCollision, unreadable),
            hashContent = { uri, _ ->
                val seg = uri.lastPathSegment!!
                hashedIds.add(seg)
                when (seg) {
                    "2", "3" -> "sha-identical"
                    "4" -> "sha-different"
                    "5" -> throw IllegalStateException("permission revoked on single file")
                    else -> "sha-other"
                }
            },
            onProgress = { progressEvents.add(it) }
        )

        // Unique file was never hashed
        assertFalse("1" in hashedIds)
        assertEquals(4, raw.totalCandidatesHashed)
        assertEquals(1, raw.unreadableSkippedCount)
        assertEquals(1, raw.rawGroups.size)
        assertEquals(setOf(2L, 3L), raw.rawGroups.single().memberFingerprintsById.keys)
        assertEquals(4, progressEvents.last().scannedCount)
        assertEquals(4, progressEvents.last().totalCandidates)
    }

    @Test
    fun buildSummarySelectsBestPrimaryCopyNeverMarksPrimaryForFreeUpAndDropsDeletedOrEditedCopies() = runTest {
        val dupWhatsApp = item(10, bucket = "WhatsApp Images", sizeBytes = 8 * mb, takenMillis = 2000L)
        val dupCamera = item(11, bucket = "Camera", sizeBytes = 8 * mb, takenMillis = 3000L)
        val dupDownloads = item(12, bucket = "Downloads", sizeBytes = 8 * mb, takenMillis = 1000L)

        val unbackedA = item(20, bucket = "Downloads", sizeBytes = 3 * mb, takenMillis = 2000L)
        val unbackedB = item(21, bucket = "Camera", sizeBytes = 3 * mb, takenMillis = 5000L)

        val all = listOf(dupWhatsApp, dupCamera, dupDownloads, unbackedA, unbackedB)
        val raw = DuplicateMediaScanner.scanRaw(
            media = all,
            hashContent = { uri, _ ->
                when (uri.lastPathSegment?.toLong()) {
                    10L, 11L, 12L -> "sha-group-1"
                    20L, 21L -> "sha-group-2"
                    else -> "sha-other"
                }
            }
        )

        // Mark ONLY dupDownloads as verified SYNCED with matching SHA-256 -> redundant byte-identical copies
        // (dupWhatsApp + dupCamera) inherit verifiedCloudProof so they can be freed up safely without duplicate uploads,
        // while primary copy (12L) MUST NEVER be in freeUpEligibleRedundantItems.
        val summary = DuplicateMediaScanner.buildSummary(
            raw = raw,
            liveMedia = all,
            liveRecords = listOf(syncedRec(dupDownloads, sha = "sha-group-1"))
        )

        assertEquals(2, summary.groups.size)
        val group1 = summary.groups[0] // 16 MB reclaimable -> sorted first
        assertEquals("sha-group-1", group1.contentSha256)
        assertEquals(16 * mb, group1.reclaimableBytes)
        assertEquals(12L, group1.copies.first { it.isPrimaryKeep }.media.mediaStoreId)
        assertEquals(setOf(10L, 11L), group1.freeUpEligibleRedundantItems.map { it.mediaStoreId }.toSet())
        assertEquals("g-12", group1.verifiedCloudProof?.googleMediaItemId)
        assertEquals("sha-group-1", group1.verifiedCloudProof?.contentSha256)
        assertNull(group1.needsBackupPrimaryId)

        // If the synced copy lacks SHA-256 proof (unverified), redundant copies MUST NOT become Free Up eligible.
        val unverifiedSummary = DuplicateMediaScanner.buildSummary(
            raw = raw,
            liveMedia = all,
            liveRecords = listOf(syncedRec(dupDownloads, sha = null))
        )
        assertTrue(unverifiedSummary.groups[0].freeUpEligibleRedundantItems.isEmpty())
        assertNull(unverifiedSummary.groups[0].verifiedCloudProof)

        val group2 = summary.groups[1] // 3 MB reclaimable, none backed up -> prefers Camera copy (21L) as primary
        assertEquals("sha-group-2", group2.contentSha256)
        assertEquals(21L, group2.copies.first { it.isPrimaryKeep }.media.mediaStoreId)
        assertTrue(group2.freeUpEligibleRedundantItems.isEmpty())
        assertEquals(21L, group2.needsBackupPrimaryId)
        assertEquals(listOf(21L), summary.primaryIdsNeedingBackup)
        assertEquals(setOf(10L, 11L), summary.freeUpEligibleRedundantItems.map { it.mediaStoreId }.toSet())
        assertEquals(16 * mb, summary.freeUpEligibleRedundantBytes)

        // Live projection after deleting unbackedA (20L) and editing dupCamera (11L) in-place:
        // group2 drops to 1 copy -> disappears; group1 keeps only 2 intact copies (10L, 12L).
        val editedCam = dupCamera.copy(dateModifiedSec = dupCamera.dateModifiedSec + 99L)
        val afterChanges = DuplicateMediaScanner.buildSummary(
            raw = raw,
            liveMedia = listOf(dupWhatsApp, editedCam, dupDownloads, unbackedB),
            liveRecords = listOf(syncedRec(dupDownloads, sha = "sha-group-1"))
        )
        assertEquals(1, afterChanges.groups.size)
        assertEquals(setOf(10L, 12L), afterChanges.groups.single().copies.map { it.media.mediaStoreId }.toSet())
        assertEquals(listOf(10L), afterChanges.freeUpEligibleRedundantItems.map { it.mediaStoreId })
        assertEquals(8 * mb, afterChanges.totalReclaimableBytes)
    }

    @Test
    fun scanRawPropagatesCancellationExceptionImmediately() = runTest {
        val a = item(1, sizeBytes = 4 * mb)
        val b = item(2, sizeBytes = 4 * mb)
        var cancelled = false
        try {
            DuplicateMediaScanner.scanRaw(
                media = listOf(a, b),
                hashContent = { _, _ -> throw CancellationException("user cancelled") }
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
