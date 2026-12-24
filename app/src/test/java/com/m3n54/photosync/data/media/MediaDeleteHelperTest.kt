package com.m3n54.photosync.data.media

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.domain.FreeUpVerifier
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class MediaDeleteHelperTest {

    @Test
    fun verifyItemsBeforeDeleteRejectsModifiedHashOrMissingLiveItem() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file1 = File(context.cacheDir, "del_valid.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val file2 = File(context.cacheDir, "del_modified.jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val uri1 = Uri.fromFile(file1)
        val uri2 = Uri.fromFile(file2)

        val expectedSha1 = ContentHasher.sha256(context.contentResolver, uri1)
        val item1 = LocalMediaItem(1L, uri1, "del_valid.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)
        val item2 = LocalMediaItem(2L, uri2, "del_modified.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)

        val records = mapOf(
            1L to SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g1", "a1", null, 1L, expectedSha1),
            2L to SyncedItemEntity(2L, item2.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g2", "a1", null, 1L, "old-sha-mismatch")
        )

        val verified = FreeUpVerifier.verifyItemsBeforeDelete(
            items = listOf(item1, item2),
            recordsLookup = { ids -> records.filterKeys { it in ids } },
            liveLookup = { ids -> ids.associateWith { id -> if (id == 1L) item1 else item2 } },
            hashContent = { uri, onChunk -> ContentHasher.sha256(context.contentResolver, uri, onChunk) }
        )

        assertEquals(listOf(1L), verified.map { it.mediaStoreId })
        assertTrue(verified.size == 1)
    }

    @Test
    fun verifyItemsBeforeDeleteRejectsMissingLiveNonSyncedBlankRemoteIdAndFingerprintMismatch() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "del_checks.jpg").apply { writeBytes("abc".toByteArray()) }
        val uri = Uri.fromFile(file)
        val sha = ContentHasher.sha256(context.contentResolver, uri)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha)

        val missingLive = LocalMediaItem(10L, uri, "a.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)
        val notSynced = LocalMediaItem(11L, uri, "b.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)
        val blankRemote = LocalMediaItem(12L, uri, "c.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)
        val fpMismatch = LocalMediaItem(13L, uri, "d.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)

        val records = mapOf(
            10L to SyncedItemEntity(10L, missingLive.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g10", "a1", null, 1L, sha),
            11L to SyncedItemEntity(11L, notSynced.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.FAILED, "g11", "a1", null, 1L, sha),
            12L to SyncedItemEntity(12L, blankRemote.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "", "a1", null, 1L, sha),
            13L to SyncedItemEntity(13L, "old_fp", "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g13", "a1", null, 1L, sha)
        )

        val verified = FreeUpVerifier.verifyItemsBeforeDelete(
            items = listOf(missingLive, notSynced, blankRemote, fpMismatch),
            recordsLookup = { ids -> records.filterKeys { it in ids } },
            liveLookup = { mapOf(11L to notSynced, 12L to blankRemote, 13L to fpMismatch) },
            hashContent = { u, onChunk -> ContentHasher.sha256(context.contentResolver, u, onChunk) }
        )

        assertTrue(verified.isEmpty())
    }

    @Test
    fun verifyItemsBeforeDeleteFailsClosedOnMigratedV1RowWithoutContentSha256() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = File(context.cacheDir, "del_v1_legacy.jpg").apply { writeBytes("legacy".toByteArray()) }
        val uri = Uri.fromFile(file)
        val item = LocalMediaItem(20L, uri, "del_v1_legacy.jpg", "Camera", "image/jpeg", 6L, 1000L, 100L, false)

        val records = mapOf(
            20L to SyncedItemEntity(20L, item.fingerprint, "Camera", "image/jpeg", 6L, SyncStatus.SYNCED, "g20", "a1", null, 1L, contentSha256 = null)
        )

        val verified = FreeUpVerifier.verifyItemsBeforeDelete(
            items = listOf(item),
            recordsLookup = { ids -> records.filterKeys { it in ids } },
            liveLookup = { mapOf(20L to item) },
            hashContent = { u, onChunk -> ContentHasher.sha256(context.contentResolver, u, onChunk) }
        )
        assertTrue(verified.isEmpty())
    }

    @Test
    fun verifyItemsBeforeDeleteQueriesRecordsPerChunkAndStopsAtMaxVerified() = runTest {
        val dummyUri = Uri.parse("content://media/dummy")
        val items = (1L..600L).map { id ->
            LocalMediaItem(id, dummyUri, "img_$id.jpg", "Camera", "image/jpeg", 10L, 1000L, 100L, false)
        }
        val records = items.associate { item ->
            item.mediaStoreId to SyncedItemEntity(
                item.mediaStoreId, item.fingerprint, "Camera", "image/jpeg", 10L,
                SyncStatus.SYNCED, "g${item.mediaStoreId}", "a1", null, 1L, "expected-sha"
            )
        }
        val liveById = items.associateBy { it.mediaStoreId }
        val queriedChunkSizes = mutableListOf<Int>()

        val verified = FreeUpVerifier.verifyItemsBeforeDelete(
            items = items,
            recordsLookup = { ids ->
                queriedChunkSizes.add(ids.size)
                records.filterKeys { it in ids }
            },
            liveLookup = { ids -> liveById.filterKeys { it in ids } },
            hashContent = { _, _ -> "expected-sha" },
            maxVerified = 10
        )

        assertEquals(10, verified.size)
        assertEquals(listOf(FreeUpVerifier.VERIFY_CHUNK_SIZE), queriedChunkSizes)
    }
}
