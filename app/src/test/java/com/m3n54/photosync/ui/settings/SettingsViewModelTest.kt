package com.m3n54.photosync.ui.settings

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var app: Application
    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        BackupProgressBus.resetAll()
    }

    @After
    fun teardown() {
        BackupProgressBus.resetAll()
        db.close()
        Dispatchers.resetMain()
    }

    private fun buildVm(): Pair<SettingsViewModel, GoogleAuthManager> {
        val store = EncryptedAuthStore(app, usePlainFallbackForTest = true)
        val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
        val vm = SettingsViewModel(
            appContext = app,
            authManager = auth,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            prefsStore = SyncPreferencesStore.getInstance(app),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver)),
            progressBus = BackupProgressBus,
            ioDispatcher = dispatcher
        )
        return vm to auth
    }

    @Test
    fun resetSyncHistoryIsBlockedWhileSyncActiveAndWipesDbWhenIdle() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        assertTrue(BackupProgressBus.tryAcquire())
        vm.resetSyncHistory()
        assertEquals(1, db.syncItemDao().getAll().size)

        BackupProgressBus.release()
        vm.resetSyncHistory()
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        auth.dispose()
    }

    @Test
    fun signOutWipesLocalSyncTablesAndAuthState() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        vm.signOut()

        assertFalse(vm.uiState.value.isSignedIn)
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        auth.dispose()
    }
}
