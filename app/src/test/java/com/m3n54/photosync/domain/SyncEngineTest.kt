package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncEngineTest {

    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        db.close()
    }

    private fun items(count: Int, bucket: String = "Camera") = (1L..count.toLong()).map { idx ->
        LocalMediaItem(
            mediaStoreId = idx,
            contentUri = Uri.parse("content://media/$idx"),
            displayName = "IMG_$idx.jpg",
            bucketName = bucket,
            mimeType = "image/jpeg",
            sizeBytes = 100L,
            dateTakenMillis = 1700000000000L + idx,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
    }

    private val passThroughTokens = object : AuthTokenProvider {
        override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("tok")
    }

    @Test
    fun commitsIncrementallyByMax50ItemsAndRecordsContentSha256() = runTest {
        val batchSizes = mutableListOf<Int>()
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = UploadResult("tok-$fileName", "sha-$fileName")

            override suspend fun listAppAlbums(accessToken: String) =
                listOf(RemoteAlbumInfo("alb-cam", "Camera"))

            override suspend fun createAlbum(accessToken: String, title: String) =
                RemoteAlbumInfo("alb-cam", title)

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                batchSizes.add(items.size)
                return items.map { BatchCreateOutcome(it.uploadToken, true, "m-${it.uploadToken}", null) }
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(52)) { lastProgress = it }

        assertEquals(listOf(50, 2), batchSizes)
        assertEquals(52, lastProgress.completedCount)
        assertFalse(lastProgress.isRunning)
        val synced = db.syncItemDao().getByStatus(SyncStatus.SYNCED)
        assertEquals(52, synced.size)
        assertEquals("sha-IMG_1.jpg", synced.first { it.mediaStoreId == 1L }.contentSha256)
    }

    @Test
    fun authExpiredRevertsUncommittedUploadingItemsToPendingAndMarksAuthRequired() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "IMG_2.jpg") throw AuthExpiredException("expired")
                return UploadResult("tok-$fileName", "sha-$fileName")
            }

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(2)) { lastProgress = it }

        assertTrue(lastProgress.authRequired)
        assertFalse(lastProgress.isRunning)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
        assertEquals(2, db.syncItemDao().getByStatus(SyncStatus.PENDING).size)
    }

    @Test
    fun cancellationRethrowsAndResetsUploadingToPendingAndEmitsIsRunningFalse() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = throw CancellationException("stopped")

            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("a", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress(isRunning = true)
        var threwCancellation = false
        try {
            engine.syncItems(items(1)) { lastProgress = it }
        } catch (_: CancellationException) {
            threwCancellation = true
        }

        assertTrue(threwCancellation)
        assertFalse(lastProgress.isRunning)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
    }

    @Test
    fun evictsStaleAlbumAndRetriesBatchCreateOn404AndRejectsNullMediaId() = runTest {
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "stale-alb", "Camera", 1L))
        var albumCreates = 0
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ) = UploadResult("tok-$fileName", "sha-$fileName")

            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo {
                albumCreates++
                return RemoteAlbumInfo("fresh-alb", title)
            }

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                if (albumId == "stale-alb") throw HttpApiException(404, "Album missing")
                return listOf(
                    BatchCreateOutcome("tok-IMG_2.jpg", true, "m-2", null),
                    BatchCreateOutcome("tok-IMG_1.jpg", true, null, null) // missing mediaItemId -> must fail
                )
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(2)) { lastProgress = it }

        assertEquals(1, albumCreates)
        assertEquals(1, lastProgress.completedCount)
        assertEquals(1, lastProgress.failedCount)
        assertEquals(1, db.syncItemDao().getByStatus(SyncStatus.SYNCED).size)
        assertEquals(1, db.syncItemDao().getByStatus(SyncStatus.FAILED).size)
    }

    @Test
    fun flushesFailedUploadsWhenLaterItemInSameChunkThrowsAuthExpired() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "IMG_1.jpg") throw IOException("corrupt stream")
                throw AuthExpiredException("expired")
            }

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(2)) { lastProgress = it }

        assertTrue(lastProgress.authRequired)
        assertFalse(lastProgress.isRunning)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
        val failed = db.syncItemDao().getByStatus(SyncStatus.FAILED)
        val pending = db.syncItemDao().getByStatus(SyncStatus.PENDING)
        assertEquals(listOf(1L), failed.map { it.mediaStoreId })
        assertEquals(listOf(2L), pending.map { it.mediaStoreId })
    }

    @Test
    fun epochChangeAfterBatchCreateBeforeCommitDoesNotPersistSyncedRowsOrEmitCompletion() = runTest {
        var epoch = 1L
        val epochTokens = object : AuthTokenProvider {
            override fun currentEpoch(): Long = epoch
            override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("tok")
        }

        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ) = UploadResult("tok-$fileName", "sha-$fileName")

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                // Simulate sign-out / account-switch DB wipe happening while batchCreate was in flight.
                db.syncItemDao().clearAll()
                db.folderAlbumDao().clearAll()
                epoch = 2L
                return items.map { BatchCreateOutcome(it.uploadToken, true, "m-${it.uploadToken}", null) }
            }
        }

        val engine = SyncEngine(
            tokenProvider = epochTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        val progressUpdates = mutableListOf<SyncProgress>()
        engine.syncItems(items(2)) { progressUpdates.add(it) }

        assertEquals(0, db.syncItemDao().getAll().size)
        assertFalse(progressUpdates.any { !it.isRunning })
    }

    @Test
    fun flushesAlreadyUploadedItemsInChunkViaBatchCreateWhenStoppedMidChunk() = runTest {
        val batchCreateCalls = mutableListOf<List<String>>()
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "IMG_3.jpg") {
                    throw CancellationException("Stopped by user")
                }
                return UploadResult("tok-$fileName", "sha-$fileName")
            }

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                batchCreateCalls.add(items.map { it.uploadToken })
                return items.map { BatchCreateOutcome(it.uploadToken, true, "m-${it.uploadToken}", null) }
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L),
            shouldCommitPartialBatchOnCancel = { true }
        )

        var lastProgress = SyncProgress()
        try {
            engine.syncItems(items(3)) { lastProgress = it }
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals(listOf(listOf("tok-IMG_1.jpg", "tok-IMG_2.jpg")), batchCreateCalls)
        assertEquals(2, lastProgress.completedCount)
        assertEquals(0, lastProgress.failedCount)
        assertEquals(listOf(1L, 2L), db.syncItemDao().getByStatus(SyncStatus.SYNCED).map { it.mediaStoreId })
        assertEquals(listOf(3L), db.syncItemDao().getByStatus(SyncStatus.PENDING).map { it.mediaStoreId })
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
    }

    @Test
    fun revertsAlreadyUploadedItemsToPendingIfFlushOnStopBatchCreateFails() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "IMG_2.jpg") {
                    throw CancellationException("Stopped by user")
                }
                return UploadResult("tok-$fileName", "sha-$fileName")
            }

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                throw IOException("Network offline during flush")
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L),
            shouldCommitPartialBatchOnCancel = { true }
        )

        var lastProgress = SyncProgress()
        try {
            engine.syncItems(items(2)) { lastProgress = it }
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals(0, lastProgress.completedCount)
        assertEquals(0, lastProgress.failedCount)
        assertEquals(listOf(1L, 2L), db.syncItemDao().getByStatus(SyncStatus.PENDING).map { it.mediaStoreId })
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.FAILED).size)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
    }
}
