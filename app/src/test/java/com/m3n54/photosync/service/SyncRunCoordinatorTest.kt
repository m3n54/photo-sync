package com.m3n54.photosync.service

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedBucketFingerprint
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncRunCoordinatorTest {

    private lateinit var progressBus: BackupProgressBus

    @Before
    fun setup() {
        progressBus = BackupProgressBus()
    }

    private open class StubSyncItemDao : SyncItemDao {
        override fun observeAll(): Flow<List<SyncedItemEntity>> = flowOf(emptyList())
        override fun observeGalleryRecords(): Flow<List<GallerySyncRecord>> = flowOf(emptyList())
        override suspend fun getAll(): List<SyncedItemEntity> = emptyList()
        override suspend fun getGalleryRecords(): List<GallerySyncRecord> = emptyList()
        override suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity> = emptyList()
        override suspend fun getSyncedBucketFingerprints(): List<SyncedBucketFingerprint> = emptyList()
        override suspend fun getClaimedRemoteMedia(): List<com.m3n54.photosync.data.local.ClaimedRemoteMedia> = emptyList()
        override suspend fun getByIdsChunk(ids: List<Long>): List<SyncedItemEntity> = emptyList()
        override suspend fun upsert(item: SyncedItemEntity) = Unit
        override suspend fun upsertAll(items: List<SyncedItemEntity>) = Unit
        override suspend fun updateStatusForIdsChunk(
            ids: List<Long>,
            status: SyncStatus,
            updatedAt: Long
        ) = Unit
        override suspend fun markSyncedAsLocalDeletedChunk(
            ids: List<Long>,
            updatedAt: Long
        ) = Unit
        override suspend fun resetStaleStatus(
            fromStatus: SyncStatus,
            toStatus: SyncStatus,
            updatedAt: Long
        ) = Unit
        override suspend fun clearAll() = Unit
    }

    private class ThrowingResetSyncItemDao(
        private val onUpsertAll: (() -> Unit)? = null
    ) : StubSyncItemDao() {
        override suspend fun upsertAll(items: List<SyncedItemEntity>) {
            onUpsertAll?.invoke()
        }
        override suspend fun resetStaleStatus(
            fromStatus: SyncStatus,
            toStatus: SyncStatus,
            updatedAt: Long
        ) {
            throw RuntimeException("sqlite reset failed")
        }
    }

    private val emptyFolderAlbumDao = object : FolderAlbumDao {
        override fun observeAll(): Flow<List<FolderAlbumEntity>> = flowOf(emptyList())
        override suspend fun getAll(): List<FolderAlbumEntity> = emptyList()
        override suspend fun getByBucket(bucketName: String): FolderAlbumEntity? =
            FolderAlbumEntity(bucketName, "album-1", bucketName, 1L)
        override suspend fun upsert(entity: FolderAlbumEntity) = Unit
        override suspend fun upsertAll(entities: List<FolderAlbumEntity>) = Unit
        override suspend fun deleteByBucket(bucketName: String) = Unit
        override suspend fun clearAll() = Unit
    }

    private val noopGateway = object : PhotosRemoteGateway {
        override suspend fun uploadResumable(
            accessToken: String,
            contentUri: Uri,
            fileName: String,
            mimeType: String,
            sizeBytes: Long,
            onProgress: (Long, Long) -> Unit
        ): UploadResult = UploadResult("tok", "sha")

        override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = emptyList()
        override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo =
            RemoteAlbumInfo("album-1", title)
        override suspend fun batchCreateMediaItems(
            accessToken: String,
            albumId: String?,
            items: List<BatchUploadItem>
        ): List<BatchCreateOutcome> = emptyList()
    }

    private val passThroughTokens = object : AuthTokenProvider {
        override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("token")
    }

    @Test
    fun releaseAlwaysRunsWhenResetStaleStatusThrowsInFinally() = runTest {
        assertTrue(progressBus.tryAcquire())
        progressBus.update(
            SyncProgress(isRunning = true, currentIndex = 1, totalCount = 2, currentFileName = "a.jpg")
        )

        val coordinator = SyncRunCoordinator(
            appContext = ApplicationProvider.getApplicationContext(),
            tokenProvider = passThroughTokens,
            syncItemDao = ThrowingResetSyncItemDao(),
            folderAlbumDao = emptyFolderAlbumDao,
            apiClient = noopGateway,
            progressBus = progressBus
        )

        coordinator.runWithExistingLock(emptyList())

        assertFalse(progressBus.isSyncActive())
        assertFalse(progressBus.progress.value.isRunning)
    }

    @Test
    fun resetStaleStatusFailureDoesNotMaskOriginalExceptionAndStillReleasesLock() = runTest {
        assertTrue(progressBus.tryAcquire())
        progressBus.update(
            SyncProgress(isRunning = true, currentIndex = 1, totalCount = 1, currentFileName = "b.jpg")
        )

        val coordinator = SyncRunCoordinator(
            appContext = ApplicationProvider.getApplicationContext(),
            tokenProvider = passThroughTokens,
            syncItemDao = ThrowingResetSyncItemDao(
                onUpsertAll = { throw IllegalStateException("original sync failure") }
            ),
            folderAlbumDao = emptyFolderAlbumDao,
            apiClient = noopGateway,
            progressBus = progressBus
        )

        val item = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/1"),
            displayName = "b.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 100L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )

        val thrown = runCatching {
            coordinator.runWithExistingLock(listOf(item))
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertEquals("original sync failure", thrown?.message)
        assertFalse(progressBus.isSyncActive())
        assertFalse(progressBus.progress.value.isRunning)
    }

    @Test
    fun epochChangeMidRunSkipsProgressUpdatesStaleRecoveryAndPreservesNewerBusGeneration() = runTest {
        assertTrue(progressBus.tryAcquire())
        var epoch = 1L
        var resetStaleCalled = false

        val trackingDao = object : StubSyncItemDao() {
            override suspend fun resetStaleStatus(
                fromStatus: SyncStatus,
                toStatus: SyncStatus,
                updatedAt: Long
            ) {
                resetStaleCalled = true
            }
        }

        val tokens = object : AuthTokenProvider {
            override fun currentEpoch(): Long = epoch
            override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("token")
        }

        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                epoch = 2L
                progressBus.resetAll()
                assertTrue(progressBus.tryAcquire())
                return UploadResult("tok", "sha")
            }

            override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = emptyList()
            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo =
                RemoteAlbumInfo("album-1", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> = emptyList()
        }

        val coordinator = SyncRunCoordinator(
            appContext = ApplicationProvider.getApplicationContext(),
            tokenProvider = tokens,
            syncItemDao = trackingDao,
            folderAlbumDao = emptyFolderAlbumDao,
            apiClient = gateway,
            progressBus = progressBus
        )

        val item = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/1"),
            displayName = "b.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 100L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )

        val observedUpdates = mutableListOf<SyncProgress>()
        coordinator.runWithExistingLock(listOf(item)) { observedUpdates.add(it) }

        assertFalse(resetStaleCalled)
        assertFalse(observedUpdates.any { !it.isRunning })
        assertTrue(progressBus.isSyncActive())
        assertEquals(SyncProgress(), progressBus.progress.value)
    }

    @Test
    fun requestStopCancelsRunCleanlySetsStoppedByUserAndRevertsInFlightItems() = runTest {
        assertTrue(progressBus.tryAcquire())
        val upsertedStatuses = mutableListOf<Pair<Long, SyncStatus>>()

        val trackingDao = object : StubSyncItemDao() {
            override suspend fun upsertAll(items: List<SyncedItemEntity>) {
                items.forEach { upsertedStatuses.add(it.mediaStoreId to it.status) }
            }
        }

        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                progressBus.requestStop()
                kotlinx.coroutines.yield()
                return UploadResult("tok", "sha")
            }

            override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = emptyList()
            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo =
                RemoteAlbumInfo("album-1", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> = emptyList()
        }

        val coordinator = SyncRunCoordinator(
            appContext = ApplicationProvider.getApplicationContext(),
            tokenProvider = passThroughTokens,
            syncItemDao = trackingDao,
            folderAlbumDao = emptyFolderAlbumDao,
            apiClient = gateway,
            progressBus = progressBus
        )

        val item = LocalMediaItem(
            mediaStoreId = 9L,
            contentUri = Uri.parse("content://media/9"),
            displayName = "pause_test.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 500L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )

        val result = coordinator.runWithExistingLock(listOf(item))

        assertTrue(result.stoppedByUser)
        assertFalse(result.isRunning)
        assertEquals(0, result.completedCount)
        assertTrue(upsertedStatuses.any { it.first == 9L && it.second == SyncStatus.PENDING })
        assertFalse(progressBus.isSyncActive())
        assertTrue(progressBus.progress.value.stoppedByUser)
    }

    @Test
    fun requestStopCommitsAlreadyUploadedItemsInActiveChunkBeforeStopping() = runTest {
        assertTrue(progressBus.tryAcquire())
        val latestStatusById = linkedMapOf<Long, SyncStatus>()
        val batchCreateTokens = mutableListOf<String>()

        val trackingDao = object : StubSyncItemDao() {
            override suspend fun upsertAll(items: List<SyncedItemEntity>) {
                items.forEach { latestStatusById[it.mediaStoreId] = it.status }
            }
        }

        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "second.jpg") {
                    progressBus.requestStop()
                    kotlinx.coroutines.yield()
                }
                return UploadResult("tok-$fileName", "sha-$fileName")
            }

            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) =
                RemoteAlbumInfo("album-1", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                items.forEach { batchCreateTokens.add(it.uploadToken) }
                return items.map { BatchCreateOutcome(it.uploadToken, true, "media-${it.uploadToken}", null) }
            }
        }

        val coordinator = SyncRunCoordinator(
            appContext = ApplicationProvider.getApplicationContext(),
            tokenProvider = passThroughTokens,
            syncItemDao = trackingDao,
            folderAlbumDao = emptyFolderAlbumDao,
            apiClient = gateway,
            progressBus = progressBus
        )

        val item1 = LocalMediaItem(
            mediaStoreId = 10L,
            contentUri = Uri.parse("content://media/10"),
            displayName = "first.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 500L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
        val item2 = item1.copy(
            mediaStoreId = 11L,
            contentUri = Uri.parse("content://media/11"),
            displayName = "second.jpg"
        )

        val result = coordinator.runWithExistingLock(listOf(item1, item2))

        assertEquals(listOf("tok-first.jpg"), batchCreateTokens)
        assertTrue(result.stoppedByUser)
        assertFalse(result.isRunning)
        assertEquals(1, result.completedCount)
        assertEquals(SyncStatus.SYNCED, latestStatusById[10L])
        assertEquals(SyncStatus.PENDING, latestStatusById[11L])
        assertFalse(progressBus.isSyncActive())
    }
}
