package com.m3n54.photosync.ui.storage

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.FolderSortMode
import com.m3n54.photosync.domain.LargeMediaPreset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StorageManagerViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val mb = 1024L * 1024L

    @Before
    fun setupMain() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private fun buildInMemoryDb(app: Application): SyncDatabase = Room.inMemoryDatabaseBuilder(
        app,
        SyncDatabase::class.java
    )
        .allowMainThreadQueries()
        .setQueryExecutor { it.run() }
        .setTransactionExecutor { it.run() }
        .build()

    private fun mediaItem(
        id: Long,
        bucket: String = "Camera",
        sizeBytes: Long = 12L * mb,
        isVideo: Boolean = false
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = if (isVideo) "VID_$id.mp4" else "IMG_$id.jpg",
        bucketName = bucket,
        mimeType = if (isVideo) "video/mp4" else "image/jpeg",
        sizeBytes = sizeBytes,
        dateTakenMillis = 1_700_000_000_000L + id * 1000L,
        dateModifiedSec = 1_700_000_000L + id,
        isVideo = isVideo,
        width = 4000,
        height = 3000
    )

    private fun registerFakeProvider(itemsProvider: () -> List<LocalMediaItem>) {
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): Cursor {
                val cols = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.SIZE,
                    "datetaken",
                    MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.WIDTH,
                    MediaStore.MediaColumns.HEIGHT
                )
                val cursor = MatrixCursor(cols)
                val wantVideo = uri == MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val wantImage = uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                if (wantImage || wantVideo) {
                    itemsProvider()
                        .filter { it.isVideo == wantVideo }
                        .forEach { item ->
                            cursor.addRow(
                                arrayOf(
                                    item.mediaStoreId,
                                    item.displayName,
                                    item.bucketName,
                                    item.mimeType,
                                    item.sizeBytes,
                                    item.dateTakenMillis,
                                    item.dateModifiedSec,
                                    item.width,
                                    item.height
                                )
                            )
                        }
                }
                return cursor
            }

            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    @Test
    fun reactsToRoomUpdatesFiltersLargeMediaAndProjectsLiveDuplicateStateWithoutRescan() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dup1 = mediaItem(1L, bucket = "Camera", sizeBytes = 15L * mb)
        val dup2 = mediaItem(2L, bucket = "WhatsApp", sizeBytes = 15L * mb)
        val bigVid = mediaItem(3L, bucket = "Movies", sizeBytes = 30L * mb, isVideo = true)
        var currentMedia = listOf(dup1, dup2, bigVid)
        registerFakeProvider { currentMedia }

        val db = buildInMemoryDb(app)
        db.syncItemDao().upsert(
            SyncedItemEntity(
                mediaStoreId = 3L,
                fingerprint = bigVid.fingerprint,
                bucketName = "Movies",
                mimeType = "video/mp4",
                sizeBytes = bigVid.sizeBytes,
                status = SyncStatus.FAILED,
                googleMediaItemId = null,
                googleAlbumId = null,
                errorMessage = "Network reset",
                updatedAt = 1L,
                contentSha256 = null
            )
        )
        val mediaRepo = MediaStoreRepository(app.contentResolver, testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo, testDispatcher)
        var startupCleanCalls = 0
        var hashCalls = 0

        val authSessionFlow = MutableStateFlow<Any?>("account-a")
        var authEpoch = 1L

        val vm = StorageManagerViewModel(
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            contentResolver = app.contentResolver,
            authSessionChangeSource = authSessionFlow,
            authEpochProvider = { authEpoch },
            onBeforeReadDb = { startupCleanCalls++ },
            hashContentFactory = {
                { uri, _ ->
                    hashCalls++
                    when (uri.lastPathSegment) {
                        "1", "2" -> "sha-dup-15mb"
                        else -> "sha-${uri.lastPathSegment}"
                    }
                }
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        try {
            vm.refreshMedia()
            val loaded = vm.uiState.first { it.insights.totalCount == 3 }
            assertEquals(1, startupCleanCalls)
            assertEquals(60L * mb, loaded.insights.totalBytes)
            assertEquals(2, loaded.sizeCollisionCandidateCount)
            assertEquals(1, loaded.insights.failedItems.size)
            assertEquals("Network reset", loaded.insights.failedItems.single().errorMessage)

            // Large media filter: >= 25 MB + videos only -> only bigVid
            vm.setLargeMediaPreset(LargeMediaPreset.MB_25)
            vm.setLargeVideosOnly(true)
            val filtered = vm.uiState.first { it.largeSummary.items.size == 1 }
            assertEquals(listOf(3L), filtered.largeSummary.items.map { it.media.mediaStoreId })

            // Folder sort mode update
            vm.setFolderSortMode(FolderSortMode.PENDING_COUNT)
            assertEquals(FolderSortMode.PENDING_COUNT, vm.uiState.value.folderSortMode)

            // Run duplicate scan
            vm.selectTab(StorageTab.DUPLICATES)
            vm.startDuplicateScan()
            val scanned = vm.uiState.first { it.duplicateScanState is DuplicateScanUiState.Completed }
            val completed = scanned.duplicateScanState as DuplicateScanUiState.Completed
            assertEquals(2, hashCalls)
            assertEquals(1, completed.summary.groups.size)
            assertEquals(15L * mb, completed.summary.totalReclaimableBytes)
            assertEquals(listOf(1L), completed.summary.primaryIdsNeedingBackup)
            assertFalse(completed.hasNewerMediaSinceScan)

            // P1-4: Simulate backing up ONLY the primary copy (1L) in Room -> redundant copy (2L)
            // immediately becomes Free Up eligible with 0 extra hashes, and prepareForFreeUp adopts verified proof!
            db.syncItemDao().upsert(
                SyncedItemEntity(1L, dup1.fingerprint, dup1.bucketName, dup1.mimeType, dup1.sizeBytes, SyncStatus.SYNCED, "g1", null, null, 2L, "sha-dup-15mb")
            )
            val projected = vm.uiState.first {
                (it.duplicateScanState as? DuplicateScanUiState.Completed)
                    ?.summary?.freeUpEligibleRedundantItems?.size == 1
            }
            val projectedCompleted = projected.duplicateScanState as DuplicateScanUiState.Completed
            assertEquals(2, hashCalls) // zero re-hash!
            assertEquals(listOf(2L), projectedCompleted.summary.freeUpEligibleRedundantItems.map { it.mediaStoreId })
            assertTrue(projectedCompleted.summary.primaryIdsNeedingBackup.isEmpty())

            var readyItems: List<LocalMediaItem> = emptyList()
            vm.prepareForFreeUp(projectedCompleted.summary.freeUpEligibleRedundantItems) { readyItems = it }
            assertEquals(listOf(2L), readyItems.map { it.mediaStoreId })
            val adoptedRow = db.syncItemDao().getByIds(listOf(2L)).single()
            assertEquals(SyncStatus.SYNCED, adoptedRow.status)
            assertEquals("g1", adoptedRow.googleMediaItemId)
            assertEquals("sha-dup-15mb", adoptedRow.contentSha256)

            // Simulate new media arriving -> sets hasNewerMediaSinceScan = true
            val extra = mediaItem(4L, bucket = "Camera", sizeBytes = 2L * mb)
            currentMedia = listOf(dup1, dup2, bigVid, extra)
            vm.refreshMedia()
            val staleState = vm.uiState.first {
                (it.duplicateScanState as? DuplicateScanUiState.Completed)?.hasNewerMediaSinceScan == true
            }
            assertTrue((staleState.duplicateScanState as DuplicateScanUiState.Completed).hasNewerMediaSinceScan)

            // P1-5: Direct Account A -> Account B switch (isSignedIn remains true) invalidates scan state
            authEpoch++
            authSessionFlow.value = "account-b"
            val afterSwitch = vm.uiState.first { it.duplicateScanState is DuplicateScanUiState.Idle }
            assertEquals(DuplicateScanUiState.Idle, afterSwitch.duplicateScanState)
        } finally {
            collectJob.cancel()
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun cancelThenImmediateRestartDoesNotClobberNewScanAndPersistsFiltersInSavedStateHandle() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dup1 = mediaItem(1L, sizeBytes = 10L * mb)
        val dup2 = mediaItem(2L, sizeBytes = 10L * mb)
        registerFakeProvider { listOf(dup1, dup2) }

        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo, testDispatcher)
        val firstScanGate = CompletableDeferred<Unit>()
        var scanRun = 0
        var hashStarts = 0
        val savedState = androidx.lifecycle.SavedStateHandle()

        val vm = StorageManagerViewModel(
            savedStateHandle = savedState,
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            contentResolver = app.contentResolver,
            hashContentFactory = {
                val runId = ++scanRun
                { _, _ ->
                    hashStarts++
                    if (runId == 1) firstScanGate.await()
                    "sha-same"
                }
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        try {
            vm.refreshMedia()
            vm.uiState.first { it.insights.totalCount == 2 }

            // Persist filter/tab preferences via SavedStateHandle
            vm.selectTab(StorageTab.LARGE_FILES)
            vm.setFolderSortMode(FolderSortMode.FREE_UP_SIZE)
            vm.setLargeMediaPreset(LargeMediaPreset.MB_50)
            vm.setLargeVideosOnly(true)

            val restoredVm = StorageManagerViewModel(
                savedStateHandle = savedState,
                syncItemDao = db.syncItemDao(),
                mediaCacheRepo = cacheRepo,
                contentResolver = app.contentResolver,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher
            )
            assertEquals(StorageTab.LARGE_FILES, restoredVm.uiState.value.selectedTab)
            assertEquals(FolderSortMode.FREE_UP_SIZE, restoredVm.uiState.value.folderSortMode)
            assertEquals(LargeMediaPreset.MB_50, restoredVm.uiState.value.largeMediaPreset)
            assertTrue(restoredVm.uiState.value.largeVideosOnly)
            restoredVm.viewModelScope.cancel()

            // Start scan #1 (blocked on firstScanGate)
            vm.startDuplicateScan()
            // Double tap while scanning must be ignored
            vm.startDuplicateScan()
            assertEquals(1, hashStarts)
            assertTrue(vm.uiState.value.duplicateScanState is DuplicateScanUiState.Scanning)

            // Cancel #1 and immediately start #2 -> #2 completes cleanly and is not clobbered by #1's cancellation
            vm.cancelDuplicateScan()
            vm.startDuplicateScan()
            val completed = vm.uiState.first { it.duplicateScanState is DuplicateScanUiState.Completed }
            assertEquals(1, (completed.duplicateScanState as DuplicateScanUiState.Completed).summary.groups.size)
        } finally {
            firstScanGate.complete(Unit)
            collectJob.cancel()
            vm.viewModelScope.cancel()
            db.close()
        }
    }
}
