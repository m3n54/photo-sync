package com.m3n54.photosync.service

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.InMemoryAuthStore
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountDataCleanerTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var app: Application
    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun ensureStartupCleanProbesEncryptedStoreSoKeystoreCorruptionWipesDbImmediately() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val delegate = InMemoryAuthStore()
        var probed = false
        val corruptingStore = object : AuthStore by delegate {
            override fun loadAccountSub(): String? {
                if (!probed) {
                    probed = true
                    // Simulate EncryptedAuthStore lazy Keystore recovery setting the wipe flag on first access.
                    delegate.markPendingAccountDbWipe()
                }
                return null
            }
        }
        val bus = BackupProgressBus()
        val cleaner = AccountDataCleaner(app, corruptingStore, db, bus, dispatcher)

        cleaner.ensureStartupClean()

        assertTrue(probed)
        assertFalse(delegate.hasPendingAccountDbWipe())
        assertEquals(0, db.syncItemDao().getAll().size)
        assertNull(db.folderAlbumDao().getByBucket("Camera"))
    }

    @Test
    fun ensureStartupCleanDoesNotLatchCompleteWhenWipeThrowsAndRetriesNextCall() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        val store = InMemoryAuthStore().apply { markPendingAccountDbWipe() }
        val bus = BackupProgressBus()
        var attempts = 0
        val cleaner = AccountDataCleaner(
            appContext = app,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            progressBus = bus,
            runInTransaction = { block ->
                attempts++
                if (attempts == 1) throw RuntimeException("transient sqlite lock")
                block()
            },
            ioDispatcher = dispatcher
        )

        val firstErr = runCatching { cleaner.ensureStartupClean() }.exceptionOrNull()
        assertTrue(firstErr is RuntimeException)
        assertTrue(store.hasPendingAccountDbWipe())
        assertEquals(1, db.syncItemDao().getAll().size)

        // Second call must retry and succeed instead of being skipped by a prematurely latched Deferred.
        cleaner.awaitStartupClean()
        assertEquals(2, attempts)
        assertFalse(store.hasPendingAccountDbWipe())
        assertEquals(0, db.syncItemDao().getAll().size)
    }

    @Test
    fun resetSyncHistoryIfIdleRunsInsideTransactionAndRejectsWhenBusy() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val store = InMemoryAuthStore()
        val bus = BackupProgressBus()
        var transactionCount = 0
        val cleaner = AccountDataCleaner(
            appContext = app,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            progressBus = bus,
            runInTransaction = { block ->
                transactionCount++
                block()
            },
            ioDispatcher = dispatcher
        )

        assertTrue(bus.tryAcquire())
        assertFalse(cleaner.resetSyncHistoryIfIdle())
        assertEquals(0, transactionCount)
        assertEquals(1, db.syncItemDao().getAll().size)

        bus.release()
        assertTrue(cleaner.resetSyncHistoryIfIdle())
        assertEquals(1, transactionCount)
        assertEquals(0, db.syncItemDao().getAll().size)
        assertNull(db.folderAlbumDao().getByBucket("Camera"))
    }

    @Test
    fun awaitStartupCleanWithCallerOwnedBusGenerationWipesWithoutSelfDeadlock() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))
        val store = InMemoryAuthStore().apply { markPendingAccountDbWipe() }
        val bus = BackupProgressBus()
        val heldGen = bus.tryAcquireForBackup(initialTotalCount = 1)!!
        val cleaner = AccountDataCleaner(app, store, db, bus, dispatcher)

        cleaner.awaitStartupClean(heldBusGeneration = heldGen)

        assertFalse(store.hasPendingAccountDbWipe())
        assertEquals(0, db.syncItemDao().getAll().size)
        assertNull(db.folderAlbumDao().getByBucket("Camera"))
        assertTrue(bus.isSyncActive())
        assertEquals(heldGen, bus.currentGeneration())
        bus.releaseIfGeneration(heldGen)
    }
}
