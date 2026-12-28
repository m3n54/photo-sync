package com.m3n54.photosync.service

import android.content.Context
import androidx.room.withTransaction
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncItemDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AccountDataCleaner internal constructor(
    private val appContext: Context,
    private val authStore: AuthStore,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val progressBus: BackupProgressBus,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        appContext: Context,
        authStore: AuthStore,
        database: SyncDatabase,
        progressBus: BackupProgressBus,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        appContext = appContext,
        authStore = authStore,
        syncItemDao = database.syncItemDao(),
        folderAlbumDao = database.folderAlbumDao(),
        progressBus = progressBus,
        runInTransaction = { block -> database.withTransaction { block() } },
        ioDispatcher = ioDispatcher
    )

    private val startupMutex = Mutex()
    private val startupReadyDeferred = CompletableDeferred<Unit>()

    suspend fun awaitStartupClean(heldBusGeneration: Long? = null) = withContext(ioDispatcher) {
        if (startupReadyDeferred.isCompleted && !authStore.hasPendingAccountDbWipe()) return@withContext
        ensureStartupClean(heldBusGeneration)
        startupReadyDeferred.await()
    }

    suspend fun ensureStartupClean(heldBusGeneration: Long? = null) = withContext(ioDispatcher) {
        startupMutex.withLock {
            // Probe EncryptedAuthStore before checking flags so Keystore corruption marks pending_account_db_wipe.
            runCatching { authStore.loadAccountSub() }
            if (authStore.hasPendingAccountDbWipe()) {
                withContext(NonCancellable) {
                    val callerOwnsBus = heldBusGeneration != null &&
                        progressBus.currentGeneration() == heldBusGeneration &&
                        progressBus.isSyncActive()
                    if (callerOwnsBus) {
                        clearTablesAtomically()
                        BackupNotificationHelper.cancelNotification(appContext)
                        authStore.clearPendingAccountDbWipe()
                    } else {
                        val gen = progressBus.tryAcquireGeneration()
                        if (gen != null) {
                            try {
                                clearTablesAtomically()
                                BackupNotificationHelper.cancelNotification(appContext)
                                authStore.clearPendingAccountDbWipe()
                            } finally {
                                progressBus.releaseIfGeneration(gen)
                            }
                        } else {
                            val isIdle = wipeAccountData(stopActiveSync = true)
                            if (!isIdle) {
                                throw IllegalStateException("Active sync did not stop before DB wipe.")
                            }
                        }
                    }
                }
            }
            if (!startupReadyDeferred.isCompleted) {
                startupReadyDeferred.complete(Unit)
            }
        }
    }

    suspend fun resetSyncHistoryIfIdle(): Boolean = withContext(ioDispatcher) {
        val gen = progressBus.tryAcquireGeneration() ?: return@withContext false
        try {
            clearTablesAtomically()
            true
        } finally {
            progressBus.releaseIfGeneration(gen)
        }
    }

    suspend fun wipeAccountData(stopActiveSync: Boolean = true): Boolean = withContext(ioDispatcher) {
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

        val wipeGen = if (isIdle) progressBus.tryAcquireGeneration() else null
        try {
            clearTablesAtomically()
            BackupNotificationHelper.cancelNotification(appContext)

            if (isIdle && (wipeGen != null || !progressBus.isSyncActive())) {
                authStore.clearPendingAccountDbWipe()
                progressBus.resetAll()
                true
            } else {
                false
            }
        } finally {
            if (wipeGen != null) {
                progressBus.releaseIfGeneration(wipeGen)
            }
        }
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
