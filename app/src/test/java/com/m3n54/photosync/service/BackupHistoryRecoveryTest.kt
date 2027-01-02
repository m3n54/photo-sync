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

    private fun local(
        id: Long,
        name: String,
        takenMillis: Long = takenFor(id),
        modifiedSec: Long = takenMillis / 1000L + 5L,
        sizeBytes: Long = 100L,
        width: Int = 4000,
        height: Int = 3000
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = name,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = sizeBytes,
        dateTakenMillis = takenMillis,
        dateModifiedSec = modifiedSec,
        isVideo = false,
        width = width,
        height = height
    )

    private fun remoteInfo(
        id: String,
        fileName: String,
        mimeType: String = "image/jpeg",
        creationTimeMillis: Long,
        width: Int? = 4000,
        height: Int? = 3000
    ) = RemoteMediaInfo(
        id = id,
        fileName = fileName,
        mimeType = mimeType,
        creationTimeMillis = creationTimeMillis,
        width = width,
        height = height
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
        private val pages: List<List<RemoteMediaInfo>>? = null,
        private val failure: Exception? = null,
        private val onList: () -> Unit = {}
    ) : PhotosRemoteGateway {
        var listCalls = 0
        var pagedCalls = 0

        override suspend fun listAppMediaItems(accessToken: String): List<RemoteMediaInfo> {
            listCalls++
            onList()
            failure?.let { throw it }
            return remote
        }

        override suspend fun listAppMediaItemsPaged(
            accessToken: String,
            onPage: suspend (List<RemoteMediaInfo>) -> Unit
        ): Int {
            pagedCalls++
            listCalls++
            onList()
            failure?.let { throw it }
            val pageList = pages ?: listOf(remote)
            var total = 0
            for (page in pageList) {
                if (page.isNotEmpty()) {
                    total += page.size
                    onPage(page)
                }
            }
            return total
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
        locals: List<LocalMediaItem>,
        hashContent: suspend (Uri, () -> Unit) -> String = { uri, _ -> "sha-${uri.lastPathSegment}" },
        hasMediaPermission: () -> Boolean = { true },
        loadLocalMedia: (suspend () -> List<LocalMediaItem>)? = null
    ) = BackupHistoryRecovery(
        tokenProvider = tokens,
        apiClient = gateway,
        loadLocalMedia = loadLocalMedia ?: { locals },
        syncItemDao = db.syncItemDao(),
        progressBus = bus,
        hashContent = hashContent,
        hasMediaPermission = hasMediaPermission,
        retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L),
        nowMillis = { 42L }
    )

    @Test
    fun recoversMatchingItemsAsFreeUpEligibleAndKeepsVerifiedRecordsUntouched() = runTest {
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
            remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)),
            remoteInfo("r2", "IMG_2.jpg", "image/jpeg", takenFor(2) + 7 * hour),
            remoteInfo("r5", "IMG_5.jpg", "image/jpeg", takenFor(5))
        )

        val result = recovery(
            FakeTokens(),
            FakeGateway(remote),
            listOf(item1, item2, item3, item4SameNameOtherDay, item5)
        ).recover()

        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 3, recoveredCount = 2, freeUpReadyCount = 2),
            result
        )
        val rows = db.syncItemDao().getAll().associateBy { it.mediaStoreId }
        assertEquals(setOf(1L, 2L, 5L), rows.keys)
        assertEquals(SyncStatus.SYNCED, rows.getValue(1L).status)
        assertEquals("r1", rows.getValue(1L).googleMediaItemId)
        assertEquals("sha-1", rows.getValue(1L).contentSha256)
        assertEquals("r2", rows.getValue(2L).googleMediaItemId)
        assertEquals("sha-2", rows.getValue(2L).contentSha256)
        assertEquals("abc", rows.getValue(5L).contentSha256)
        assertEquals("old-id", rows.getValue(5L).googleMediaItemId)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item1, rows.getValue(1L)))
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item2, rows.getValue(2L)))
        assertFalse(bus.isSyncActive())
    }

    @Test
    fun backfillsPreviouslyRecoveredRowsWithoutHashAndPreservesAlbumId() = runTest {
        val item1 = local(1, "IMG_1.jpg")
        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 1L,
                fingerprint = item1.fingerprint,
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "r1",
                googleAlbumId = "existing-album",
                errorMessage = null,
                updatedAt = 1L,
                contentSha256 = null
            )
        )
        val remote = listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)))

        val result = recovery(FakeTokens(), FakeGateway(remote), listOf(item1)).recover()

        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 1, recoveredCount = 1, freeUpReadyCount = 1),
            result
        )
        val row = db.syncItemDao().getByIds(listOf(1L)).single()
        assertEquals("sha-1", row.contentSha256)
        assertEquals("existing-album", row.googleAlbumId)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item1, row))

        // Second run should skip already verified item with zero API calls and zero writes.
        val secondGateway = FakeGateway(remote)
        val second = recovery(FakeTokens(), secondGateway, listOf(item1)).recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0, freeUpReadyCount = 0),
            second
        )
        assertEquals(0, secondGateway.listCalls)
    }

    @Test
    fun blocksFreeUpOnAmbiguousCollisionsButAllowsByteIdenticalCopies() = runTest {
        val t1 = takenFor(1)
        val diffA = local(1, "IMG_DUP.jpg", takenMillis = t1)
        val diffB = local(2, "IMG_DUP.jpg", takenMillis = t1)
        val sameA = local(3, "IMG_SAME.jpg", takenMillis = takenFor(3))
        val sameB = local(4, "IMG_SAME.jpg", takenMillis = takenFor(3))
        val remote = listOf(
            remoteInfo("r-diff", "IMG_DUP.jpg", "image/jpeg", t1),
            remoteInfo("r-same", "IMG_SAME.jpg", "image/jpeg", takenFor(3))
        )

        val result = recovery(
            tokens = FakeTokens(),
            gateway = FakeGateway(remote),
            locals = listOf(diffA, diffB, sameA, sameB),
            hashContent = { uri, _ ->
                when (uri.lastPathSegment) {
                    "1" -> "hash-a"
                    "2" -> "hash-b"
                    "3", "4" -> "hash-identical"
                    else -> "sha-other"
                }
            }
        ).recover()

        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 2, recoveredCount = 4, freeUpReadyCount = 2),
            result
        )
        val rows = db.syncItemDao().getAll().associateBy { it.mediaStoreId }
        assertNull(rows.getValue(1L).contentSha256)
        assertNull(rows.getValue(2L).contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(diffA, rows.getValue(1L)))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(diffB, rows.getValue(2L)))
        assertEquals("hash-identical", rows.getValue(3L).contentSha256)
        assertEquals("hash-identical", rows.getValue(4L).contentSha256)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(sameA, rows.getValue(3L)))
        assertTrue(DuplicateChecker.isEligibleForFreeUp(sameB, rows.getValue(4L)))
    }

    @Test
    fun keepsSingleHashReadFailureSafeWhileOtherMatchedItemsBecomeFreeUpEligible() = runTest {
        val item1 = local(1, "IMG_1.jpg")
        val item2 = local(2, "IMG_2.jpg")
        val remote = listOf(
            remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)),
            remoteInfo("r2", "IMG_2.jpg", "image/jpeg", takenFor(2))
        )

        val result = recovery(
            tokens = FakeTokens(),
            gateway = FakeGateway(remote),
            locals = listOf(item1, item2),
            hashContent = { uri, _ ->
                if (uri.lastPathSegment == "1") throw IllegalStateException("unreadable")
                "sha-2"
            }
        ).recover()

        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 2, recoveredCount = 2, freeUpReadyCount = 1),
            result
        )
        val rows = db.syncItemDao().getAll().associateBy { it.mediaStoreId }
        assertNull(rows.getValue(1L).contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item1, rows.getValue(1L)))
        assertEquals("sha-2", rows.getValue(2L).contentSha256)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item2, rows.getValue(2L)))
    }

    @Test
    fun marksPendingAfterPermissionWhenLocalMediaUnavailableAndClearsOnRetry() = runTest {
        val item1 = local(1, "IMG_1.jpg")
        val remote = listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)))
        var permissionGranted = false
        val gateway = FakeGateway(remote)
        val rec = recovery(
            tokens = FakeTokens(),
            gateway = gateway,
            locals = emptyList(),
            hasMediaPermission = { true },
            loadLocalMedia = {
                if (!permissionGranted) throw SecurityException("no media permission")
                listOf(item1)
            }
        )

        val first = rec.recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0, freeUpReadyCount = 0),
            first
        )
        assertEquals(0, gateway.listCalls)
        assertTrue(rec.hasPendingRecoveryAfterPermission())

        permissionGranted = true
        val retry = rec.recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 1, recoveredCount = 1, freeUpReadyCount = 1),
            retry
        )
        assertEquals(1, gateway.listCalls)
        assertFalse(rec.hasPendingRecoveryAfterPermission())
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item1, db.syncItemDao().getByIds(listOf(1L)).single()))
    }

    @Test
    fun inPlaceEditedPhotoNeverOverwritesSyncedRowAcrossRepeatedRunsAndMetadataTouchRefreshes() = runTest {
        val original = local(1, "IMG_EDIT.jpg", sizeBytes = 100L)
        val edited = local(1, "IMG_EDIT.jpg", sizeBytes = 120L, modifiedSec = original.dateModifiedSec + 60L)
        val touched = local(2, "IMG_TOUCH.jpg", sizeBytes = 200L)
        val touchedNewMtime = local(2, "IMG_TOUCH.jpg", sizeBytes = 200L, modifiedSec = touched.dateModifiedSec + 30L)

        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 1L,
                fingerprint = original.fingerprint,
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = original.sizeBytes,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "r-edit",
                googleAlbumId = "alb-1",
                errorMessage = null,
                updatedAt = 1L,
                contentSha256 = "sha-original"
            )
        )
        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 2L,
                fingerprint = touched.fingerprint,
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = touched.sizeBytes,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "r-touch",
                googleAlbumId = "alb-2",
                errorMessage = null,
                updatedAt = 1L,
                contentSha256 = "sha-touch"
            )
        )
        val remote = listOf(
            remoteInfo("r-edit", "IMG_EDIT.jpg", "image/jpeg", original.dateTakenMillis),
            remoteInfo("r-touch", "IMG_TOUCH.jpg", "image/jpeg", touched.dateTakenMillis)
        )
        val gateway = FakeGateway(remote)
        val rec = recovery(
            tokens = FakeTokens(),
            gateway = gateway,
            locals = listOf(edited, touchedNewMtime),
            hashContent = { uri, _ ->
                when (uri.lastPathSegment) {
                    "1" -> "sha-edited-new-bytes"
                    "2" -> "sha-touch"
                    else -> "sha-other"
                }
            }
        )

        // Run #1: edited photo must NOT overwrite original SYNCED row; metadata-only touch refreshes fingerprint locally (0 API calls).
        val first = rec.recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 1, freeUpReadyCount = 1),
            first
        )
        assertEquals(0, gateway.listCalls)
        val row1AfterFirst = db.syncItemDao().getByIds(listOf(1L)).single()
        assertEquals(original.fingerprint, row1AfterFirst.fingerprint)
        assertEquals("sha-original", row1AfterFirst.contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(edited, row1AfterFirst))

        val row2AfterFirst = db.syncItemDao().getByIds(listOf(2L)).single()
        assertEquals(touchedNewMtime.fingerprint, row2AfterFirst.fingerprint)
        assertEquals("sha-touch", row2AfterFirst.contentSha256)
        assertEquals("alb-2", row2AfterFirst.googleAlbumId)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(touchedNewMtime, row2AfterFirst))

        // Run #2: edited photo must STILL remain protected (never bypassed on a second pass).
        val second = rec.recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0, freeUpReadyCount = 0),
            second
        )
        val row1AfterSecond = db.syncItemDao().getByIds(listOf(1L)).single()
        assertEquals(original.fingerprint, row1AfterSecond.fingerprint)
        assertEquals("sha-original", row1AfterSecond.contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(edited, row1AfterSecond))
    }

    @Test
    fun deletedRemoteMediaIdCannotBeHijackedByNewLocalFileWithCollidingMetadata() = runTest {
        val t1 = takenFor(1)
        // Old photo was backed up as r-old and already freed up (LOCAL_DELETED).
        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 10L,
                fingerprint = "old-fp",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = SyncStatus.LOCAL_DELETED,
                googleMediaItemId = "r-old",
                googleAlbumId = null,
                errorMessage = null,
                updatedAt = 1L,
                contentSha256 = "sha-old-deleted"
            )
        )
        // A new unbacked-up file appears with colliding filename/timestamp/dimensions.
        val newLocal = local(20L, "IMG_1.jpg", takenMillis = t1)
        val remote = listOf(remoteInfo("r-old", "IMG_1.jpg", "image/jpeg", t1))

        val result = recovery(
            tokens = FakeTokens(),
            gateway = FakeGateway(remote),
            locals = listOf(newLocal),
            hashContent = { _, _ -> "sha-new-unbacked-up" }
        ).recover()

        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 1, recoveredCount = 1, freeUpReadyCount = 0),
            result
        )
        val row20 = db.syncItemDao().getByIds(listOf(20L)).single()
        assertEquals(SyncStatus.SYNCED, row20.status)
        assertNull(row20.contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(newLocal, row20))
    }

    @Test
    fun skipsApiCallsWhenNoPermissionOrEmptyLibraryAndStreamsMultiplePages() = runTest {
        // 1. Missing permission -> 0 API calls + pendingAfterPermission = true
        val noPermGateway = FakeGateway(listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1))))
        val noPermRec = recovery(
            tokens = FakeTokens(),
            gateway = noPermGateway,
            locals = listOf(local(1, "IMG_1.jpg")),
            hasMediaPermission = { false }
        )
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0, freeUpReadyCount = 0),
            noPermRec.recover()
        )
        assertEquals(0, noPermGateway.listCalls)
        assertTrue(noPermRec.hasPendingRecoveryAfterPermission())

        // 2. Empty library WITH permission granted -> 0 API calls + pendingAfterPermission = false (no ON_RESUME loop)
        val emptyGateway = FakeGateway(listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1))))
        val emptyRec = recovery(
            tokens = FakeTokens(),
            gateway = emptyGateway,
            locals = emptyList(),
            hasMediaPermission = { true }
        )
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 0, recoveredCount = 0, freeUpReadyCount = 0),
            emptyRec.recover()
        )
        assertEquals(0, emptyGateway.listCalls)
        assertFalse(emptyRec.hasPendingRecoveryAfterPermission())

        // 3. Multi-page streaming filters only relevant remote items
        val item1 = local(1, "IMG_1.jpg")
        val pagedGateway = FakeGateway(
            remote = emptyList(),
            pages = listOf(
                listOf(remoteInfo("r-noise-1", "OTHER_1.jpg", "image/jpeg", takenFor(99))),
                listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1))),
                listOf(remoteInfo("r-noise-2", "OTHER_2.jpg", "image/jpeg", takenFor(98)))
            )
        )
        val pagedResult = recovery(FakeTokens(), pagedGateway, listOf(item1)).recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 3, recoveredCount = 1, freeUpReadyCount = 1),
            pagedResult
        )
        assertEquals(1, pagedGateway.pagedCalls)
        assertTrue(DuplicateChecker.isEligibleForFreeUp(item1, db.syncItemDao().getByIds(listOf(1L)).single()))
    }

    @Test
    fun doesNotMarkWeakMetadataMatchesAsFreeUpReady() = runTest {
        // Item 1 lacks positive dimensions (0x0) -> SYNCED without contentSha256
        val noDims = local(1, "IMG_NODIMS.jpg", width = 0, height = 0)
        // Item 2 only matches via dateModifiedSec fallback -> SYNCED without contentSha256
        val modifiedFallback = local(
            id = 2,
            name = "IMG_FALLBACK.jpg",
            takenMillis = takenFor(2) + 50 * day,
            modifiedSec = takenFor(2) / 1000L
        )
        val remote = listOf(
            remoteInfo("r1", "IMG_NODIMS.jpg", "image/jpeg", takenFor(1), width = 4000, height = 3000),
            remoteInfo("r2", "IMG_FALLBACK.jpg", "image/jpeg", takenFor(2), width = 4000, height = 3000)
        )

        val result = recovery(FakeTokens(), FakeGateway(remote), listOf(noDims, modifiedFallback)).recover()
        assertEquals(
            BackupRecoveryResult.Recovered(remoteCount = 2, recoveredCount = 2, freeUpReadyCount = 0),
            result
        )
        val rows = db.syncItemDao().getAll().associateBy { it.mediaStoreId }
        assertNull(rows.getValue(1L).contentSha256)
        assertNull(rows.getValue(2L).contentSha256)
        assertFalse(DuplicateChecker.isEligibleForFreeUp(noDims, rows.getValue(1L)))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(modifiedFallback, rows.getValue(2L)))
    }

    @Test
    fun returnsBusyWithoutCallingApiWhileBackupHoldsTheBus() = runTest {
        val gateway = FakeGateway(emptyList())
        val held = bus.tryAcquireGeneration()
        assertNotNull(held)

        val result = recovery(FakeTokens(), gateway, listOf(local(1, "IMG_1.jpg"))).recover()

        assertEquals(BackupRecoveryResult.Busy, result)
        assertEquals(0, gateway.listCalls)
        assertTrue(bus.isSyncActive())
    }

    @Test
    fun reportsAuthRequiredWhenSessionExpiredOrAccountChangesMidFlight() = runTest {
        val expired = recovery(
            FakeTokens(authFailure = true),
            FakeGateway(emptyList()),
            listOf(local(1, "IMG_1.jpg"))
        ).recover()
        assertEquals(BackupRecoveryResult.AuthRequired, expired)
        assertFalse(bus.isSyncActive())

        val tokens = FakeTokens()
        val remote = listOf(remoteInfo("r1", "IMG_1.jpg", "image/jpeg", takenFor(1)))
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
            listOf(local(1, "IMG_1.jpg"))
        ).recover()

        assertEquals(BackupRecoveryResult.Failed("boom"), result)
        assertFalse(bus.isSyncActive())
    }
}
