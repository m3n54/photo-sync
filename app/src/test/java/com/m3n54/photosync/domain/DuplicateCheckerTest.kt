package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DuplicateCheckerTest {

    private fun entity(
        id: Long,
        fp: String,
        status: SyncStatus,
        googleMediaId: String? = "g-$id",
        bucket: String = "Camera",
        sha256: String? = "sha-$id"
    ) = SyncedItemEntity(
        mediaStoreId = id,
        fingerprint = fp,
        bucketName = bucket,
        mimeType = "image/jpeg",
        sizeBytes = 1000L,
        status = status,
        googleMediaItemId = googleMediaId,
        googleAlbumId = "a-1",
        errorMessage = null,
        updatedAt = 1L,
        contentSha256 = sha256
    )

    private fun media(
        id: Long,
        name: String = "IMG_1.jpg",
        size: Long = 1000L,
        mod: Long = 500L,
        bucket: String = "Camera"
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = name,
        bucketName = bucket,
        mimeType = "image/jpeg",
        sizeBytes = size,
        dateTakenMillis = 500_000L,
        dateModifiedSec = mod,
        isVideo = false
    )

    @Test
    fun inPlaceEditedFileAndDifferentBucketAreNotTreatedAsSynced() {
        val synced = listOf(entity(10L, "IMG_1.jpg_1000_500", SyncStatus.SYNCED, bucket = "Camera"))
        val index = DuplicateIndex.from(synced)

        assertTrue(DuplicateChecker.isAlreadySynced(10L, "Camera", "IMG_1.jpg_1000_500", index))
        assertFalse(DuplicateChecker.isAlreadySynced(10L, "Camera", "IMG_1.jpg_1420_999", index))
        // Same bucket + same fingerprint with different mediaStoreId -> deduped
        assertTrue(DuplicateChecker.isAlreadySynced(99L, "Camera", "IMG_1.jpg_1000_500", index))
        // Different bucket with same metadata fingerprint -> NOT falsely marked synced
        assertFalse(DuplicateChecker.isAlreadySynced(99L, "Screenshots", "IMG_1.jpg_1000_500", index))
    }

    @Test
    fun freeUpEligibilityRequiresExactIdFingerprintGoogleMediaIdAndContentSha256() {
        val item = media(10L)
        val validRecord = entity(10L, item.fingerprint, SyncStatus.SYNCED, "g-10", sha256 = "abc123")
        val missingRemoteId = entity(10L, item.fingerprint, SyncStatus.SYNCED, null, sha256 = "abc123")
        val missingSha256 = entity(10L, item.fingerprint, SyncStatus.SYNCED, "g-10", sha256 = null)
        val changedFp = entity(10L, "IMG_1.jpg_999_400", SyncStatus.SYNCED, "g-10", sha256 = "abc123")

        assertTrue(DuplicateChecker.isEligibleForFreeUp(item, validRecord))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, missingRemoteId))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, missingSha256))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, changedFp))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, null))
    }
}
