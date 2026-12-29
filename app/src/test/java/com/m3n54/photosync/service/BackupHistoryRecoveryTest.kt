package com.m3n54.photosync.service

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.RemoteMediaInfo
import com.m3n54.photosync.domain.RetryPolicy
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupHistoryRecoveryTest {

    private lateinit var db: SyncDatabase
    private lateinit var bus: BackupProgressBus

    private val base = 1_700_000_000_000L
    private val day = 24L * 3_600_000L
    private val hour = 3_600_000L

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        )
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        bus = BackupProgressBus()
    }

    @After
    fun teardown() {
        bus.resetAll()
        db.close()
    }

    private fun takenFor(id: Long) = base + id * 10L * day

    private fun local(id: Long, name: String, takenMillis: Long = takenFor(id)) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = name,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = 100L,
        dateTakenMillis = takenMillis,
        dateModifiedSec = takenMillis / 1000L + 5L,
        isVideo = false
    )

    private class FakeTokens(var epoch: Long = 0L, val authFailure: Boolean = false) : AuthTokenProvider {
        override fun currentEpoch(): Long = epoch
        override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
            if (authFailure) throw AuthExpiredException("expired")
            return block("tok")
        }
    }

    private class FakeGateway(
        private val remote: List<RemoteMediaInfo>,
        private val failure: Exception? = null,
        private val onList: () -> Unit = {}
    ) : PhotosRemoteGateway {
        var listCalls = 0

        override suspend fun listAppMediaItems(accessToken: String): List<RemoteMediaInfo> {
            listCalls++
            onList()
            failure?.let { throw it }
            return remote
        }

        override suspend fun uploadResumable(
            accessToken: String,
            contentUri: Uri,
            fileName: String,
            mimeType: String,
            sizeBytes: Long,
            onProgress: (Long, Long) -> Unit
        ): UploadResult = throw UnsupportedOperationException()

        override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = emptyList()
        override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo =
            throw UnsupportedOperationException()

        override suspend fun batchCreateMediaItems(
            accessToken: String,
            albumId: String?,
            items: List<BatchUploadItem>
        ): List<BatchCreateOutcome> = throw UnsupportedOperationException()
    }

    private fun recovery(
        tokens: AuthTokenProvider,
        gateway: PhotosRemoteGateway,
        locals: List<LocalMediaItem>
    ) = BackupHistoryRecovery(
        tokenProvider = tokens,
        apiClient = gateway,
        loadLocalMedia = { locals },
        syncItemDao = db.syncItemDao(),
        progressBus = bus,
        retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L),
        nowMillis = { 42L }
    )

    @Test
    fun recoversMatchingItemsAsSyncedWithoutHashAndKeepsExistingRecordsUntouched() = runTest {
        val item1 = local(1, "IMG_1.jpg")
        val item2 = local(2, "IMG_2.jpg")
        val item3 = local(3, "IMG_3.jpg")
        val item4SameNameOtherDay = local(4, "IMG_1.jpg", takenMillis = takenFor(1) + 3 * day)
        val item5 = local(5, "IMG_5.jpg")
        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 5L,
                fingerprint = item5.fingerprint,
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "old-id",
                googleAlbumId = "alb",
                errorMessage = null,
                updatedAt = 1L,
                contentSha256 = "abc"
            )
        )
        val remote = listOf(
            RemoteMediaInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)),
            RemoteMediaInfo("r2", "IMG_2.jpg", "image/jpeg", takenFor(2) + 7 * hour),
            RemoteMediaInfo("r5", "IMG_5.jpg", "image/jpeg", takenFor(5))
        )

        val result = recovery(FakeTokens(), FakeGateway(remote), listOf(item1, item2, item3, item4SameNameOtherDay, item5))
            .recover()

        assertEquals(BackupRecoveryResult.Recovered(remoteCount = 3, recoveredCount = 2), result)
        val rows = db.syncItemDao().getAll().associateBy { it.mediaStoreId }
        assertEquals(setOf(1L, 2L, 5L), rows.keys)
        assertEquals(SyncStatus.SYNCED, rows.getValue(1L).status)
        assertEquals("r1", rows.getValue(1L).googleMediaItemId)
        assertNull(rows.getValue(1L).contentSha256)
        assertEquals("r2", rows.getValue(2L).googleMediaItemId)
        assertEquals("abc", rows.getValue(5L).contentSha256)
        assertEquals("old-id", rows.getValue(5L).googleMediaItemId)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item1, rows.getValue(1L)))
        assertFalse(bus.isSyncActive())
    }

    @Test
    fun returnsBusyWithoutCallingApiWhileBackupHoldsTheBus() = runTest {
        val gateway = FakeGateway(emptyList())
        val held = bus.tryAcquireGeneration()
        assertNotNull(held)

        val result = recovery(FakeTokens(), gateway, emptyList()).recover()

        assertEquals(BackupRecoveryResult.Busy, result)
        assertEquals(0, gateway.listCalls)
        assertTrue(bus.isSyncActive())
    }

    @Test
    fun reportsAuthRequiredWhenSessionExpiredOrAccountChangesMidFlight() = runTest {
        val expired = recovery(FakeTokens(authFailure = true), FakeGateway(emptyList()), emptyList()).recover()
        assertEquals(BackupRecoveryResult.AuthRequired, expired)
        assertFalse(bus.isSyncActive())

        val tokens = FakeTokens()
        val remote = listOf(RemoteMediaInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)))
        val switched = recovery(
            tokens,
            FakeGateway(remote, onList = { tokens.epoch++ }),
            listOf(local(1, "IMG_1.jpg"))
        ).recover()
        assertEquals(BackupRecoveryResult.AuthRequired, switched)
        assertTrue(db.syncItemDao().getAll().isEmpty())
        assertFalse(bus.isSyncActive())
    }

    @Test
    fun reportsFailureMessageAndReleasesBus() = runTest {
        val result = recovery(
            FakeTokens(),
            FakeGateway(emptyList(), failure = IllegalStateException("boom")),
            emptyList()
        ).recover()

        assertEquals(BackupRecoveryResult.Failed("boom"), result)
        assertFalse(bus.isSyncActive())
    }
}
