package com.m3n54.photosync.service

import android.content.Context
import androidx.room.withTransaction
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncItemDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AccountDataCleaner(
    private val appContext: Context,
    private val authStore: AuthStore,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val progressBus: BackupProgressBus,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit = { block -> block() }
) {
    constructor(
        appContext: Context,
        authStore: AuthStore,
        database: SyncDatabase,
        progressBus: BackupProgressBus
    ) : this(
        appContext = appContext,
        authStore = authStore,
        syncItemDao = database.syncItemDao(),
        folderAlbumDao = database.folderAlbumDao(),
        progressBus = progressBus,
        runInTransaction = { block -> database.withTransaction { block() } }
    )

    private val startupMutex = Mutex()
    private val startupReadyDeferred = CompletableDeferred<Unit>()

    suspend fun awaitStartupClean() {
        ensureStartupClean()
        startupReadyDeferred.await()
    }

    suspend fun ensureStartupClean() {
        if (startupReadyDeferred.isCompleted) return
        startupMutex.withLock {
            if (startupReadyDeferred.isCompleted) return
            try {
                if (authStore.hasPendingAccountDbWipe()) {
                    val gen = progressBus.tryAcquireGeneration()
                    if (gen != null) {
                        try {
                            clearTablesAtomically()
                            authStore.clearPendingAccountDbWipe()
                        } finally {
                            progressBus.releaseIfGeneration(gen)
                        }
                    } else {
                        // A sync is already active; stop and wipe cleanly.
                        wipeAccountData(stopActiveSync = true)
                    }
                }
            } finally {
                startupReadyDeferred.complete(Unit)
            }
        }
    }

    suspend fun wipeAccountData(stopActiveSync: Boolean = true): Boolean {
        val isIdle = if (stopActiveSync) {
            val wasActive = progressBus.isSyncActive()
            progressBus.requestStop()
            if (wasActive) {
                BackupForegroundService.stopBackup(appContext)
            }
            AutoBackupScheduler.cancelAll(appContext)
            progressBus.awaitIdle(SYNC_STOP_WAIT_MS)
        } else {
            !progressBus.isSyncActive()
        }

        clearTablesAtomically()
        BackupNotificationHelper.cancelNotification(appContext)

        if (isIdle) {
            authStore.clearPendingAccountDbWipe()
            progressBus.resetAll()
        }
        return isIdle
    }

    private suspend fun clearTablesAtomically() {
        runInTransaction {
            syncItemDao.clearAll()
            folderAlbumDao.clearAll()
        }
    }

    private companion object {
        const val SYNC_STOP_WAIT_MS = 2_000L
    }
}
