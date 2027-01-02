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
    private val dbWriteMutex = Mutex()
    private val startupReadyDeferred = CompletableDeferred<Unit>()

    /**
     * Serializes non-bus DB writes (such as remote album catalog refresh) against account wipe
     * and history reset so cleared account rows can never be re-inserted by a racing coroutine.
     */
    suspend fun <T> withDbWriteGuard(
        expectedEpoch: Long,
        currentEpoch: () -> Long,
        block: suspend () -> T
    ): T? = withContext(ioDispatcher) {
        dbWriteMutex.withLock {
            if (currentEpoch() != expectedEpoch || authStore.hasPendingAccountDbWipe()) {
                return@withLock null
            }
            block()
        }
    }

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
        BackupForegroundService.clearPendingRequests()
        val deadlineNanos = System.nanoTime() + SYNC_STOP_WAIT_MS * 1_000_000L
        var wipeGen: Long? = null

        if (stopActiveSync) {
            AutoBackupScheduler.cancelAll(appContext)
            while (wipeGen == null) {
                val wasActive = progressBus.isSyncActive()
                progressBus.requestStop()
                if (wasActive) {
                    BackupForegroundService.stopBackup(appContext)
                }
                val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                val isIdle = if (!progressBus.isSyncActive()) true
                else if (remainingMs > 0L) progressBus.awaitIdle(remainingMs)
                else false
                if (!isIdle) break
                wipeGen = progressBus.tryAcquireGeneration()
                if (wipeGen == null && System.nanoTime() >= deadlineNanos) break
            }
        } else {
            if (!progressBus.isSyncActive()) {
                wipeGen = progressBus.tryAcquireGeneration()
            }
        }

        if (wipeGen == null) {
            BackupNotificationHelper.cancelNotification(appContext)
            return@withContext false
        }

        var didResetAll = false
        try {
            clearTablesAtomically()
            BackupNotificationHelper.cancelNotification(appContext)
            authStore.clearPendingAccountDbWipe()
            progressBus.resetAll()
            didResetAll = true
            true
        } finally {
            if (!didResetAll) {
                progressBus.releaseIfGeneration(wipeGen)
            }
        }
    }

    private suspend fun clearTablesAtomically() {
        dbWriteMutex.withLock {
            runInTransaction {
                syncItemDao.clearAll()
                folderAlbumDao.clearAll()
            }
        }
    }

    private companion object {
        const val SYNC_STOP_WAIT_MS = 2_000L
    }
}
