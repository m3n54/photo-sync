package com.m3n54.photosync.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.service.AccountDataCleaner
import com.m3n54.photosync.service.AutoBackupWorker
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.service.BackupHistoryRecovery
import com.m3n54.photosync.service.BackupProgressBus
import com.m3n54.photosync.service.BackupServiceRunner
import com.m3n54.photosync.service.DefaultBackupServiceRunner
import com.m3n54.photosync.service.SyncRunCoordinator
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext
    private val appRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    val progressBus: BackupProgressBus by lazy { BackupProgressBus() }
    private val database: SyncDatabase by lazy { SyncDatabase.getInstance(appContext) }
    private val prefsStore: SyncPreferencesStore by lazy { SyncPreferencesStore.getInstance(appContext) }
    private val authStore: AuthStore by lazy { EncryptedAuthStore(appContext) }
    val authManager: GoogleAuthManager by lazy {
        GoogleAuthManager(
            context = appContext,
            authStore = authStore,
            httpClient = httpClient,
            preferredBrowserPackageProvider = { prefsStore.currentSettings().preferredOAuthBrowserPackage }
        )
    }
    private val mediaRepo: MediaStoreRepository by lazy { MediaStoreRepository(appContext.contentResolver) }
    private val mediaCacheRepo: MediaCacheRepository by lazy { MediaCacheRepository(mediaRepo) }
    private val apiClient: PhotosApiClient by lazy { PhotosApiClient(httpClient, appContext.contentResolver) }
    private val appUpdateClient: AppUpdateClient by lazy { AppUpdateClient(httpClient = httpClient) }

    fun warmPreferences() {
        prefsStore.currentSettings()
    }

    fun currentSyncSettings() = prefsStore.currentSettings()

    fun trimMediaCacheIfUnused(forceClear: Boolean = false) {
        mediaCacheRepo.clearIfUnused(forceClear = forceClear)
    }

    fun triggerPendingRecoveryAfterPermission() {
        if (!backupHistoryRecovery.hasPendingRecoveryAfterPermission()) return
        if (!MediaPermissionsHelper.hasMediaPermissions(appContext)) return
        if (!authManager.authSession.value.isSignedIn) {
            backupHistoryRecovery.clearPendingRecoveryAfterPermission()
            return
        }
        appRecoveryScope.launch {
            try {
                if (!backupHistoryRecovery.hasPendingRecoveryAfterPermission()) return@launch
                if (!authManager.authSession.value.isSignedIn) {
                    backupHistoryRecovery.clearPendingRecoveryAfterPermission()
                    return@launch
                }
                backupHistoryRecovery.recover()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort background recovery trigger
            }
        }
    }

    val accountDataCleaner: AccountDataCleaner by lazy {
        AccountDataCleaner(
            appContext = appContext,
            authStore = authStore,
            database = database,
            progressBus = progressBus
        )
    }

    val syncRunCoordinator: SyncRunCoordinator by lazy {
        SyncRunCoordinator(
            appContext = appContext,
            tokenProvider = authManager,
            syncItemDao = database.syncItemDao(),
            folderAlbumDao = database.folderAlbumDao(),
            apiClient = apiClient,
            progressBus = progressBus
        )
    }

    val backupServiceRunner: BackupServiceRunner by lazy {
        DefaultBackupServiceRunner(
            accountDataCleaner = accountDataCleaner,
            authManager = authManager,
            mediaRepo = mediaRepo,
            syncItemDao = database.syncItemDao(),
            syncRunCoordinator = syncRunCoordinator,
            progressBus = progressBus
        )
    }

    private val backupHistoryRecovery: BackupHistoryRecovery by lazy {
        val hashBuffer = ByteArray(ContentHasher.BUFFER_SIZE)
        BackupHistoryRecovery(
            tokenProvider = authManager,
            apiClient = apiClient,
            loadLocalMedia = { mediaCacheRepo.refresh(force = true) },
            syncItemDao = database.syncItemDao(),
            progressBus = progressBus,
            hashContent = { uri, onChunkRead ->
                ContentHasher.sha256(appContext.contentResolver, uri, onChunkRead, hashBuffer)
            },
            hasMediaPermission = { MediaPermissionsHelper.hasMediaPermissions(appContext) },
            onBeforeReadDb = { heldGen -> accountDataCleaner.awaitStartupClean(heldBusGeneration = heldGen) }
        )
    }

    // Lazily subscribe to backupHistoryRecovery.isRecovering off the main thread so cold-start
    // GalleryViewModel creation does not eagerly instantiate OkHttpClient on the main thread.
    private val lazyRecoveryStateFlow = flow {
        emitAll(backupHistoryRecovery.isRecovering)
    }.flowOn(Dispatchers.IO)

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            return when {
                modelClass.isAssignableFrom(GalleryViewModel::class.java) -> GalleryViewModel(
                    savedStateHandle = extras.createSavedStateHandle(),
                    syncItemDao = database.syncItemDao(),
                    mediaCacheRepo = mediaCacheRepo,
                    mediaRepo = mediaRepo,
                    prefsStore = prefsStore,
                    contentResolver = appContext.contentResolver,
                    progressBus = progressBus,
                    isSignedInSource = authManager.authSession.map { it.isSignedIn },
                    isRecoveringHistorySource = lazyRecoveryStateFlow,
                    folderAlbumDao = database.folderAlbumDao(),
                    fetchRemoteAppAlbums = {
                        authManager.withFreshAccessToken { token ->
                            apiClient.listAppAlbums(token)
                        }
                    },
                    onRefreshAuthSession = authManager::refreshSession,
                    onStartBackupAction = { ids, albumTarget ->
                        BackupForegroundService.startBackup(
                            context = appContext,
                            mediaIds = ids,
                            albumTarget = albumTarget,
                            requestedEpoch = authManager.currentEpoch()
                        )
                    },
                    onStopBackupAction = { BackupForegroundService.stopActiveUserBackup(appContext) },
                    authEpochProvider = authManager::currentEpoch,
                    onBeforeReadDb = accountDataCleaner::awaitStartupClean,
                    onGuardedDbWrite = { expectedEpoch, block ->
                        accountDataCleaner.withDbWriteGuard(expectedEpoch, authManager::currentEpoch, block)
                    }
                ) as T

                modelClass.isAssignableFrom(SettingsViewModel::class.java) -> SettingsViewModel(
                    appContext = appContext,
                    authManager = authManager,
                    authStore = authStore,
                    prefsStore = prefsStore,
                    mediaCacheRepo = mediaCacheRepo,
                    progressBus = progressBus,
                    accountDataCleaner = accountDataCleaner,
                    appUpdateClient = appUpdateClient,
                    historyRecovery = backupHistoryRecovery,
                    recoveryScope = appRecoveryScope,
                    verifyDownloadedApk = { apkFile ->
                        ApkInstallerHelper.verifyDownloadedApk(appContext, apkFile)
                    }
                ) as T

                modelClass.isAssignableFrom(com.m3n54.photosync.ui.storage.StorageManagerViewModel::class.java) ->
                    com.m3n54.photosync.ui.storage.StorageManagerViewModel(
                        savedStateHandle = extras.createSavedStateHandle(),
                        syncItemDao = database.syncItemDao(),
                        mediaCacheRepo = mediaCacheRepo,
                        contentResolver = appContext.contentResolver,
                        authSessionChangeSource = authManager.authSession,
                        authEpochProvider = authManager::currentEpoch,
                        onBeforeReadDb = accountDataCleaner::awaitStartupClean,
                        onGuardedDbWrite = { expectedEpoch, block ->
                            accountDataCleaner.withDbWriteGuard(expectedEpoch, authManager::currentEpoch, block)
                        }
                    ) as T

                else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
    }

    val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters
        ): ListenableWorker? {
            return when (workerClassName) {
                AutoBackupWorker::class.java.name -> AutoBackupWorker(
                    appContext = appContext,
                    params = workerParameters,
                    authManager = authManager,
                    syncItemDao = database.syncItemDao(),
                    prefsStore = prefsStore,
                    mediaCacheRepo = mediaCacheRepo,
                    syncRunCoordinator = syncRunCoordinator,
                    progressBus = progressBus,
                    onBeforeReadDbWithGeneration = { gen ->
                        accountDataCleaner.awaitStartupClean(heldBusGeneration = gen)
                    }
                )
                else -> null
            }
        }
    }
}
