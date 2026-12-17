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
        googleMediaId: String? = "g-$id"
    ) = SyncedItemEntity(
        mediaStoreId = id,
        fingerprint = fp,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = 1000L,
        status = status,
        googleMediaItemId = googleMediaId,
        googleAlbumId = "a-1",
        errorMessage = null,
        updatedAt = 1L
    )

    private fun media(id: Long, name: String = "IMG_1.jpg", size: Long = 1000L, mod: Long = 500L) =
        LocalMediaItem(
            mediaStoreId = id,
            contentUri = Uri.parse("content://media/$id"),
            displayName = name,
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = size,
            dateTakenMillis = 500_000L,
            dateModifiedSec = mod,
            isVideo = false
        )

    @Test
    fun inPlaceEditedFileWithChangedFingerprintIsNotTreatedAsSynced() {
        val synced = listOf(entity(10L, "IMG_1.jpg_1000_500", SyncStatus.SYNCED))
        val index = DuplicateIndex.from(synced)

        assertTrue(DuplicateChecker.isAlreadySynced(10L, "IMG_1.jpg_1000_500", index))
        assertFalse(DuplicateChecker.isAlreadySynced(10L, "IMG_1.jpg_1420_999", index))
        assertTrue(DuplicateChecker.isAlreadySynced(99L, "IMG_1.jpg_1000_500", index))
    }

    @Test
    fun freeUpEligibilityRequiresExactIdFingerprintAndGoogleMediaId() {
        val item = media(10L)
        val validRecord = entity(10L, item.fingerprint, SyncStatus.SYNCED, "g-10")
        val missingRemoteId = entity(10L, item.fingerprint, SyncStatus.SYNCED, null)
        val changedFp = entity(10L, "IMG_1.jpg_999_400", SyncStatus.SYNCED, "g-10")

        assertTrue(DuplicateChecker.isEligibleForFreeUp(item, validRecord))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, missingRemoteId))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, changedFp))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, null))
    }
}
