package com.m3n54.photosync.ui.gallery

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.RemoteAlbumInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GalleryViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setupMain() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private fun sampleItem(
        id: Long,
        bucket: String,
        sizeBytes: Long = 1024L,
        isVideo: Boolean = false,
        width: Int = 4000,
        height: Int = 3000
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = "file_$id.jpg",
        bucketName = bucket,
        mimeType = if (isVideo) "video/mp4" else "image/jpeg",
        sizeBytes = sizeBytes,
        dateTakenMillis = 1700000000000L + id,
        dateModifiedSec = 1700000000L,
        isVideo = isVideo,
        width = width,
        height = height
    )

    private fun registerFakeMediaProvider(itemsProvider: () -> List<LocalMediaItem>) {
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
                val requestedIds = selectionArgs?.mapNotNull { it.toLongOrNull() }?.toSet()
                if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                    itemsProvider()
                        .filter { !it.isVideo }
                        .filter { requestedIds == null || it.mediaStoreId in requestedIds }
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

    private fun registerFakeMediaProvider(items: List<LocalMediaItem>) =
        registerFakeMediaProvider { items }

    private fun buildInMemoryDb(app: Application): SyncDatabase =
        Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    @Test
    fun mergesMediaItemsComputesDateSectionsAndRequiresVerifiedRecordForFreeUp() {
        val item1 = sampleItem(1L, "Camera", 1024L)
        val item2 = sampleItem(2L, "All", 2048L, isVideo = true)
        val item3 = sampleItem(3L, "Camera", 1024L)
        val item4 = sampleItem(4L, "Camera", 1024L)
        val synced = listOf(
            SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1"),
            // No googleMediaItemId -> must NOT be eligible for Free Up
            SyncedItemEntity(3L, item3.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, null, "a1", null, 1L, "sha-3"),
            // Missing contentSha256 (v1 row) -> must NOT be eligible for Free Up
            SyncedItemEntity(4L, item4.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g4", "a1", null, 1L, null)
        )

        val merged = GalleryStateMapper.merge(listOf(item1, item2, item3, item4), synced, selectedBucket = null)
        assertEquals(4, merged.items.size)
        assertEquals(listOf("All", "Camera"), merged.buckets)
        assertEquals(1, merged.groupedSections.size)
        assertEquals(listOf(2L), merged.pendingBackupIds)
        assertEquals(1, merged.freeUpEligibleItems.size)
        assertEquals(1024L, merged.freeUpBytes)
        assertTrue(merged.items.first { it.media.mediaStoreId == 1L }.canDeleteLocal)
        assertFalse(merged.items.first { it.media.mediaStoreId == 4L }.canDeleteLocal)
    }

    @Test
    fun selectBucketClearsSelectionAndHandlesRealFolderNamedAll() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        registerFakeMediaProvider(
            listOf(
                sampleItem(10L, "Camera"),
                sampleItem(20L, "All")
            )
        )
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            vm.refreshGallery()
            val loaded = vm.uiState.first { it.items.size == 2 }
            assertEquals(listOf("All", "Camera"), loaded.buckets)

            // Visible item ID is retained; invisible ID (999L) is filtered out by selection safety.
            vm.toggleSelection(10L)
            vm.toggleSelection(999L)
            val afterSelect = vm.uiState.first { it.selectedIds == setOf(10L) }
            assertEquals(setOf(10L), afterSelect.selectedIds)

            vm.selectBucket("Camera")
            val cameraState = vm.uiState.first { it.selectedBucket == "Camera" && it.selectedIds.isEmpty() }
            assertEquals(listOf(10L), cameraState.items.map { it.media.mediaStoreId })

            vm.selectBucket("All")
            val realAllBucketState = vm.uiState.first { it.selectedBucket == "All" }
            assertEquals(listOf(20L), realAllBucketState.items.map { it.media.mediaStoreId })

            vm.selectBucket(null)
            val allFoldersState = vm.uiState.first { it.selectedBucket == null && it.items.size == 2 }
            assertNull(allFoldersState.selectedBucket)

            vm.setPartialAccess(true)
            val partialState = vm.uiState.first { it.hasPartialMediaAccess }
            assertTrue(partialState.hasPartialMediaAccess)

            assertTrue(vm.pendingDeleteIds.isEmpty())
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun pendingDeleteIdsRestoresFromSavedStateHandleAndFreeUpEventsBufferWithoutSubscriber() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        registerFakeMediaProvider(emptyList())
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val handle = SavedStateHandle(mapOf(GalleryViewModel.KEY_PENDING_DELETE_IDS to longArrayOf(10L, 20L)))
        val vm = GalleryViewModel(
            savedStateHandle = handle,
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            assertEquals(listOf(10L, 20L), vm.pendingDeleteIds)

            // Emit event while NO collector is attached (simulating Activity recreation).
            vm.onSystemDeleteLaunchFailed()
            assertTrue(vm.pendingDeleteIds.isEmpty())

            // Re-attaching a collector later must still receive the buffered event.
            val received = vm.freeUpEvents.first()
            assertTrue(received is FreeUpEvent.ShowToast)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun activeSelectionTargetsUpdateInOSelectionWithoutFullScan() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val item1 = sampleItem(10L, "Camera", 1024L)
        val item2 = sampleItem(20L, "Camera", 2048L)
        registerFakeMediaProvider(listOf(item1, item2))
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            db.syncItemDao().upsert(
                SyncedItemEntity(10L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-10")
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }
            vm.refreshGallery()
            val initial = vm.uiState.first { it.items.size == 2 && it.freeUpEligibleItems.size == 1 }
            assertEquals(listOf(20L), initial.activePendingBackupIds)
            assertEquals(listOf(10L), initial.activeFreeUpTargets.map { it.mediaStoreId })
            assertEquals(1024L, initial.activeFreeUpBytes)

            vm.toggleSelection(20L)
            val selectedPending = vm.uiState.first { it.selectedIds == setOf(20L) }
            assertEquals(listOf(20L), selectedPending.activePendingBackupIds)
            assertTrue(selectedPending.activeFreeUpTargets.isEmpty())
            assertEquals(0L, selectedPending.activeFreeUpBytes)

            vm.toggleSelection(10L)
            val selectedBoth = vm.uiState.first { it.selectedIds == setOf(20L, 10L) }
            assertEquals(listOf(20L), selectedBoth.activePendingBackupIds)
            assertEquals(listOf(10L), selectedBoth.activeFreeUpTargets.map { it.mediaStoreId })
            assertEquals(1024L, selectedBoth.activeFreeUpBytes)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun mergePropagatesAndClampsGridColumnsFromSettings() {
        val item1 = sampleItem(1L, "Camera", 1024L)

        val defaultState = GalleryStateMapper.merge(listOf(item1), emptyList(), selectedBucket = null)
        assertEquals(SyncSettings.DEFAULT_GRID_COLUMNS, defaultState.gridColumns)

        val fiveColState = GalleryStateMapper.merge(
            listOf(item1),
            emptyList(),
            selectedBucket = null,
            settings = SyncSettings(galleryGridColumns = 5)
        )
        assertEquals(5, fiveColState.gridColumns)

        val clampedState = GalleryStateMapper.merge(
            listOf(item1),
            emptyList(),
            selectedBucket = null,
            settings = SyncSettings(galleryGridColumns = 10)
        )
        assertEquals(SyncSettings.MAX_GRID_COLUMNS, clampedState.gridColumns)
    }

    @Test
    fun setGalleryGridColumnsUpdatesUiStateAndPersistsPreference() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("photo_sync_prefs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        registerFakeMediaProvider(listOf(sampleItem(10L, "Camera")))
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val prefsStore = SyncPreferencesStore(app)
        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = prefsStore,
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            assertEquals(3, vm.uiState.first { it.gridColumns == 3 }.gridColumns)

            vm.setGalleryGridColumns(4)
            assertEquals(4, vm.uiState.first { it.gridColumns == 4 }.gridColumns)
            assertEquals(4, prefsStore.currentSettings().galleryGridColumns)

            vm.setGalleryGridColumns(1)
            assertEquals(2, vm.uiState.first { it.gridColumns == 2 }.gridColumns)
            assertEquals(2, prefsStore.currentSettings().galleryGridColumns)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun selectFreeUpTargetsFiltersBySelectionAndFallsBackToAllWhenEmpty() {
        val item1 = sampleItem(1L, "Camera", 1000L)
        val item2 = sampleItem(2L, "Camera", 2000L)
        val item3 = sampleItem(3L, "Camera", 3000L)
        val eligible = listOf(item1, item2, item3)

        assertEquals(eligible, GalleryStateMapper.selectFreeUpTargets(eligible, emptySet()))
        assertEquals(listOf(item1, item3), GalleryStateMapper.selectFreeUpTargets(eligible, setOf(1L, 3L)))
        assertEquals(listOf(item2), GalleryStateMapper.selectFreeUpTargets(eligible, setOf(2L, 99L)))
        assertTrue(GalleryStateMapper.selectFreeUpTargets(eligible, setOf(99L, 100L)).isEmpty())
    }

    @Test
    fun markLocalDeletedRemovesDeletedIdsFromSelectionAndMarksOnlyRemovedMediaStoreRows() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val item1 = sampleItem(10L, "Camera", 1024L)
        val item2 = sampleItem(20L, "Camera", 2048L)
        var liveMedia = listOf(item1, item2)
        registerFakeMediaProvider { liveMedia }
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            db.syncItemDao().upsertAll(
                listOf(
                    SyncedItemEntity(10L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-10"),
                    SyncedItemEntity(20L, item2.fingerprint, "Camera", "image/jpeg", 2048L, SyncStatus.SYNCED, "g2", "a1", null, 1L, "sha-20")
                )
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            vm.refreshGallery()
            vm.uiState.first { it.items.size == 2 }

            vm.toggleSelection(10L)
            vm.toggleSelection(20L)
            assertEquals(setOf(10L, 20L), vm.uiState.first { it.selectedIds == setOf(10L, 20L) }.selectedIds)

            // Simulate item 10 actually deleted from MediaStore while item 20 survived.
            liveMedia = listOf(item2)
            vm.markLocalDeleted(listOf(10L))
            val updated = vm.uiState.first { it.selectedIds == setOf(20L) }
            assertEquals(setOf(20L), updated.selectedIds)

            // Wait for Room transaction to persist LOCAL_DELETED for item 10 before asserting & closing DB.
            val rowsAfterFirstDelete = db.syncItemDao().observeAll().first { rows ->
                rows.any { it.mediaStoreId == 10L && it.status == SyncStatus.LOCAL_DELETED }
            }
            assertEquals(
                SyncStatus.LOCAL_DELETED,
                rowsAfterFirstDelete.first { it.mediaStoreId == 10L }.status
            )

            // Calling markLocalDeleted on surviving item 20 keeps it SYNCED.
            vm.markLocalDeleted(listOf(20L))
            vm.uiState.first { it.selectedIds.isEmpty() }
            assertEquals(SyncStatus.SYNCED, db.syncItemDao().getByIds(listOf(20L)).single().status)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun reconcileOrphanedPendingDeleteUnwedgesRestoredStateAndMarksRemovedItems() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val removedItem = sampleItem(31L, "Camera", 1024L)
        registerFakeMediaProvider { emptyList() }
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val savedState = SavedStateHandle(
            mapOf(GalleryViewModel.KEY_PENDING_DELETE_IDS to longArrayOf(31L))
        )
        val vm = GalleryViewModel(
            savedStateHandle = savedState,
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            db.syncItemDao().upsert(
                SyncedItemEntity(31L, removedItem.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g31", "a1", null, 1L, "sha-31")
            )
            assertEquals(listOf(31L), vm.pendingDeleteIds)

            vm.reconcileOrphanedPendingDelete()

            assertTrue(vm.pendingDeleteIds.isEmpty())
            val rows = db.syncItemDao().observeAll().first { list ->
                list.any { it.mediaStoreId == 31L && it.status == SyncStatus.LOCAL_DELETED }
            }
            assertEquals(SyncStatus.LOCAL_DELETED, rows.single { it.mediaStoreId == 31L }.status)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun mergeRecordsBuildsFlattenedGridItemsMatchingGroupedSections() {
        val item1 = sampleItem(1L, "Camera", 1000L)
        val item2 = sampleItem(2L, "Screenshots", 2000L)
        val state = GalleryStateMapper.merge(
            media = listOf(item1, item2),
            records = emptyList(),
            selectedBucket = "Camera"
        )
        assertEquals(listOf(1L), state.items.map { it.media.mediaStoreId })
        assertEquals(2, state.gridItems.size)
        assertTrue(state.gridItems[0] is GalleryGridItem.DateHeader)
        assertTrue(state.gridItems[1] is GalleryGridItem.MediaTile)
        assertEquals(1L, (state.gridItems[1] as GalleryGridItem.MediaTile).entry.media.mediaStoreId)
    }

    @Test
    fun refreshAvailableAlbumsMergesRemoteRespectsEpochAndStartBackupForwardsTarget() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        db.folderAlbumDao().upsert(
            FolderAlbumEntity("Camera", "alb-cam", "Camera", 100L)
        )
        var epoch = 1L
        var remoteCallCount = 0
        var startedIds: List<Long> = emptyList()
        var startedTarget: BackupAlbumTarget? = null

        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, testDispatcher), testDispatcher),
            mediaRepo = MediaStoreRepository(app.contentResolver, testDispatcher),
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            folderAlbumDao = db.folderAlbumDao(),
            fetchRemoteAppAlbums = {
                remoteCallCount++
                if (remoteCallCount == 1) {
                    listOf(
                        RemoteAlbumInfo("alb-bali", "Liburan Bali"),
                        RemoteAlbumInfo("alb-cam", "Camera")
                    )
                } else {
                    // Simulate account switch mid-flight -> must not persist
                    epoch++
                    listOf(RemoteAlbumInfo("alb-other", "Account Lain"))
                }
            },
            onStartBackupAction = { ids, target ->
                startedIds = ids
                startedTarget = target
                true
            },
            authEpochProvider = { epoch },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val collectJob = launch { vm.albumPickerState.collect {} }
        try {
            vm.refreshAvailableAlbums()
            val afterFirst = vm.albumPickerState.first { "Liburan Bali" in it.albumTitles }
            assertTrue("Camera" in afterFirst.albumTitles)
            assertFalse(afterFirst.remoteError)

            vm.startBackup(
                ids = listOf(10L, 11L),
                albumTarget = BackupAlbumTarget.CustomAlbum("Liburan Bali"),
                clearCurrentSelection = true
            )
            assertEquals(listOf(10L, 11L), startedIds)
            assertEquals(BackupAlbumTarget.CustomAlbum("Liburan Bali"), startedTarget)
            assertEquals("Liburan Bali", vm.albumPickerState.value.albumTitles.first())

            // Second refresh switches epoch mid-flight -> "Account Lain" must NOT be persisted
            vm.refreshAvailableAlbums()
            val dbTitles = db.folderAlbumDao().getAll().map { it.albumTitle }
            assertFalse("Account Lain" in dbTitles)
        } finally {
            collectJob.cancel()
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun backupHistoryRecoveryImmediatelyUpdatesGalleryFreeUpTargets() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val item1 = sampleItem(101L, "Camera", sizeBytes = 4096L)
        val item2 = sampleItem(102L, "Camera", sizeBytes = 2048L)
        registerFakeMediaProvider(listOf(item1, item2))

        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = testDispatcher)
        val cacheRepo = MediaCacheRepository(mediaRepo, ioDispatcher = testDispatcher)
        val bus = com.m3n54.photosync.service.BackupProgressBus()
        val recovery = com.m3n54.photosync.service.BackupHistoryRecovery(
            tokenProvider = object : com.m3n54.photosync.domain.AuthTokenProvider {
                override fun currentEpoch(): Long = 1L
                override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("tok")
            },
            apiClient = object : com.m3n54.photosync.domain.PhotosRemoteGateway {
                override suspend fun uploadResumable(
                    accessToken: String,
                    contentUri: Uri,
                    fileName: String,
                    mimeType: String,
                    sizeBytes: Long,
                    onProgress: (Long, Long) -> Unit
                ) = throw UnsupportedOperationException()

                override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
                override suspend fun createAlbum(accessToken: String, title: String) = throw UnsupportedOperationException()
                override suspend fun batchCreateMediaItems(
                    accessToken: String,
                    albumId: String?,
                    items: List<com.m3n54.photosync.domain.BatchUploadItem>
                ) = throw UnsupportedOperationException()

                override suspend fun listAppMediaItems(accessToken: String) = listOf(
                    com.m3n54.photosync.domain.RemoteMediaInfo(
                        id = "remote-101",
                        fileName = item1.displayName,
                        mimeType = item1.mimeType,
                        creationTimeMillis = item1.dateTakenMillis,
                        width = item1.width,
                        height = item1.height
                    )
                )
            },
            loadLocalMedia = { cacheRepo.refresh(force = true) },
            syncItemDao = db.syncItemDao(),
            progressBus = bus,
            hashContent = { uri, _ -> "verified-sha-${uri.lastPathSegment}" },
            ioDispatcher = testDispatcher
        )

        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = cacheRepo,
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            progressBus = bus,
            isRecoveringHistorySource = recovery.isRecovering,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        try {
            vm.refreshGallery()
            val before = vm.uiState.first { it.items.size == 2 }
            assertTrue(before.activeFreeUpTargets.isEmpty())
            assertEquals(listOf(102L, 101L), before.pendingBackupIds)

            val res = recovery.recover()
            assertEquals(
                com.m3n54.photosync.service.BackupRecoveryResult.Recovered(
                    remoteCount = 1,
                    recoveredCount = 1,
                    freeUpReadyCount = 1
                ),
                res
            )

            val after = vm.uiState.first { it.activeFreeUpTargets.size == 1 }
            assertEquals(listOf(101L), after.activeFreeUpTargets.map { it.mediaStoreId })
            assertEquals(4096L, after.activeFreeUpBytes)
            assertEquals(listOf(102L), after.pendingBackupIds)
            assertTrue(after.items.first { it.media.mediaStoreId == 101L }.canDeleteLocal)
            assertFalse(after.items.first { it.media.mediaStoreId == 102L }.canDeleteLocal)
            assertFalse(after.isRecoveringHistory)
        } finally {
            collectJob.cancel()
            vm.viewModelScope.cancel()
            bus.resetAll()
            db.close()
        }
    }

    @Test
    fun startBackupFailurePreservesSelectionAndEmitsFailureToast() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        registerFakeMediaProvider(listOf(sampleItem(10L, "Camera")))
        val db = buildInMemoryDb(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver, testDispatcher)
        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = MediaCacheRepository(mediaRepo, testDispatcher),
            mediaRepo = mediaRepo,
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            onStartBackupAction = { _, _ -> false },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val uiJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        val toasts = mutableListOf<FreeUpEvent>()
        val toastJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.freeUpEvents.collect { toasts.add(it) }
        }
        try {
            vm.refreshGallery()
            vm.uiState.first { it.items.size == 1 }
            vm.toggleSelection(10L)
            val selected = vm.uiState.first { 10L in it.selectedIds }
            assertEquals(setOf(10L), selected.selectedIds)

            vm.startBackup(
                ids = listOf(10L),
                albumTarget = BackupAlbumTarget.MatchLocalFolder,
                clearCurrentSelection = true
            )

            assertEquals(setOf(10L), vm.uiState.value.selectedIds)
            assertEquals(
                listOf(FreeUpEvent.ShowToast(com.m3n54.photosync.R.string.sync_start_failed)),
                toasts
            )
        } finally {
            uiJob.cancel()
            toastJob.cancel()
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun refreshAvailableAlbumsPreservesExistingAlbumIdWhenDuplicateRemoteTitlesExist() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = buildInMemoryDb(app)
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "alb-existing", "Camera", 10L))

        val vm = GalleryViewModel(
            savedStateHandle = SavedStateHandle(),
            syncItemDao = db.syncItemDao(),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, testDispatcher), testDispatcher),
            mediaRepo = MediaStoreRepository(app.contentResolver, testDispatcher),
            prefsStore = SyncPreferencesStore.getInstance(app),
            contentResolver = app.contentResolver,
            folderAlbumDao = db.folderAlbumDao(),
            fetchRemoteAppAlbums = {
                listOf(
                    RemoteAlbumInfo("alb-duplicate-new", "Camera"),
                    RemoteAlbumInfo("alb-existing", "Camera")
                )
            },
            authEpochProvider = { 1L },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        try {
            vm.refreshAvailableAlbums()
            val saved = db.folderAlbumDao().getByBucket("Camera")
            assertEquals("alb-existing", saved?.googleAlbumId)
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }
}
