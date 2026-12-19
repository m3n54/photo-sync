package com.m3n54.photosync.ui.settings

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.R
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.remote.AppUpdateInfo
import com.m3n54.photosync.data.remote.UpdateCheckResult
import com.m3n54.photosync.data.remote.UpdateException
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.domain.OAuthClientIdValidator
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String) : AppUpdateState
    data class Available(val info: AppUpdateInfo) : AppUpdateState
    data class Downloading(val info: AppUpdateInfo, val progressPercent: Int) : AppUpdateState
    data class ReadyToInstall(
        val info: AppUpdateInfo,
        val apkFile: File,
        val installMessage: String? = null
    ) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val isClientIdValid: Boolean = OAuthClientIdValidator.isValid(BuildConfig.GOOGLE_CLIENT_ID),
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val resolvedBrowserName: String? = null,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null,
    val currentVersionName: String = BuildConfig.VERSION_NAME,
    val updateState: AppUpdateState = AppUpdateState.Idle
)

class SettingsViewModel(
    private val appContext: Context,
    private val authManager: GoogleAuthManager,
    private val authStore: EncryptedAuthStore,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val progressBus: BackupProgressBus,
    private val appUpdateClient: AppUpdateClient? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SettingsUiState(syncSettings = prefsStore.currentSettings())
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var downloadJob: Job? = null

    init {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                authManager.refreshSession()
            }
            if (authStore.consumeRecoveryFlag()) {
                _uiState.update {
                    it.copy(statusMessage = "Penyimpanan sesi direset karena kunci keamanan berubah. Silakan login ulang.")
                }
            }
        }
        viewModelScope.launch {
            authManager.authSession.collect { session ->
                _uiState.update {
                    it.copy(
                        isSignedIn = session.isSignedIn,
                        email = session.email,
                        resolvedBrowserName = session.resolvedBrowserName
                    )
                }
            }
        }
        viewModelScope.launch {
            prefsStore.settings.collect { settings ->
                _uiState.update { it.copy(syncSettings = settings) }
            }
        }
        viewModelScope.launch {
            mediaCacheRepo.mediaFlow.collect { media ->
                val buckets = MediaStoreRepository.extractBuckets(media)
                _uiState.update { it.copy(availableBuckets = buckets) }
            }
        }
    }

    fun refreshSession() {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                authManager.refreshSession()
            }
        }
    }

    suspend fun createAuthIntent(): Result<Intent> = withContext(ioDispatcher) {
        runCatching { authManager.createAuthIntent() }
    }

    fun handleAuthResponse(intent: Intent) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                authManager.handleAuthResponse(intent)
                    .onSuccess { outcome ->
                        if (outcome.accountChanged) {
                            withContext(ioDispatcher) {
                                BackupForegroundService.stopBackup(appContext)
                                AutoBackupScheduler.cancelAll(appContext)
                                progressBus.awaitIdle(SYNC_STOP_WAIT_MS)
                                syncItemDao.clearAll()
                                folderAlbumDao.clearAll()
                                progressBus.resetAll()
                            }
                        } else {
                            progressBus.clearSummary()
                        }
                        _uiState.update {
                            val suffix = if (outcome.accountChanged) " (riwayat akun lama dibersihkan)" else ""
                            it.copy(statusMessage = "Login berhasil: ${outcome.email ?: "Terhubung"}$suffix")
                        }
                    }
                    .onFailure { err ->
                        val safeMsg = err.message?.take(120) ?: "Otentikasi gagal"
                        _uiState.update { it.copy(statusMessage = "Login gagal: $safeMsg") }
                    }
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            val tokenToRevoke = withContext(NonCancellable + ioDispatcher) {
                val token = authManager.clearLocalAuthForSignOut()
                BackupForegroundService.stopBackup(appContext)
                AutoBackupScheduler.cancelAll(appContext)
                progressBus.awaitIdle(SYNC_STOP_WAIT_MS)
                syncItemDao.clearAll()
                folderAlbumDao.clearAll()
                progressBus.resetAll()
                token
            }
            _uiState.update {
                it.copy(statusMessage = "Akun terputus dan riwayat sync lokal dibersihkan.")
            }
            authManager.revokeTokenBestEffort(tokenToRevoke)
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        prefsStore.setAutoBackupEnabled(enabled)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
        _uiState.update {
            it.copy(
                statusMessage = if (enabled) "Auto-Backup terjadwal aktif." else "Auto-Backup terjadwal dimatikan."
            )
        }
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefsStore.setWifiOnly(wifiOnly)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setRequireCharging(requireCharging: Boolean) {
        prefsStore.setRequireCharging(requireCharging)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setIntervalHours(hours: Long) {
        prefsStore.setIntervalHours(hours)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setMonitorAllFolders(monitorAll: Boolean) {
        prefsStore.setMonitorAllFolders(monitorAll)
    }

    fun toggleMonitoredFolder(bucketName: String) {
        prefsStore.toggleMonitoredFolder(bucketName)
    }

    fun runAutoBackupNow() {
        val current = prefsStore.currentSettings()
        AutoBackupScheduler.enqueueImmediate(appContext, current)
        _uiState.update {
            it.copy(
                statusMessage = if (current.wifiOnly) {
                    "Auto-backup diantrekan (menunggu Wi-Fi)."
                } else {
                    "Auto-backup diantrekan."
                }
            )
        }
    }

    fun resetSyncHistory() {
        if (progressBus.isSyncActive()) {
            _uiState.update {
                it.copy(statusMessage = "Tidak dapat mereset riwayat saat proses backup sedang berjalan.")
            }
            return
        }
        viewModelScope.launch {
            withContext(ioDispatcher) {
                syncItemDao.clearAll()
                folderAlbumDao.clearAll()
            }
            _uiState.update { it.copy(statusMessage = "Riwayat sync dan peta album direset.") }
        }
    }

    fun checkForUpdates() {
        val client = appUpdateClient ?: return
        val current = _uiState.value.updateState
        if (current is AppUpdateState.Checking || current is AppUpdateState.Downloading) return

        _uiState.update { it.copy(updateState = AppUpdateState.Checking, statusMessage = null) }
        viewModelScope.launch {
            try {
                val result = client.checkLatestRelease()
                _uiState.update {
                    when (result) {
                        is UpdateCheckResult.UpToDate -> it.copy(
                            updateState = AppUpdateState.UpToDate(result.currentVersion)
                        )
                        is UpdateCheckResult.UpdateAvailable -> it.copy(
                            updateState = AppUpdateState.Available(result.info)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                val msg = if (err is UpdateException) {
                    err.message ?: appContext.getString(R.string.settings_update_check_failed)
                } else {
                    appContext.getString(R.string.settings_update_check_failed)
                }
                _uiState.update { it.copy(updateState = AppUpdateState.Error(msg)) }
            }
        }
    }

    fun downloadUpdate() {
        val client = appUpdateClient ?: return
        val available = _uiState.value.updateState as? AppUpdateState.Available ?: return
        val info = available.info

        _uiState.update { it.copy(updateState = AppUpdateState.Downloading(info, 0)) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val selfJob = currentCoroutineContext()[Job]
            val destination = ApkInstallerHelper.targetApkFile(appContext)
            try {
                val apkFile = client.downloadApk(info, destination) { pct ->
                    if (downloadJob !== selfJob) return@downloadApk
                    _uiState.update { state ->
                        if (downloadJob === selfJob && state.updateState is AppUpdateState.Downloading) {
                            state.copy(updateState = AppUpdateState.Downloading(info, pct))
                        } else {
                            state
                        }
                    }
                }
                if (downloadJob === selfJob) {
                    _uiState.update { state ->
                        if (downloadJob === selfJob) {
                            state.copy(updateState = AppUpdateState.ReadyToInstall(info, apkFile))
                        } else {
                            state
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (downloadJob === selfJob) {
                    _uiState.update { state ->
                        if (downloadJob === selfJob && state.updateState is AppUpdateState.Downloading) {
                            state.copy(updateState = AppUpdateState.Available(info))
                        } else {
                            state
                        }
                    }
                }
                throw e
            } catch (err: Exception) {
                if (downloadJob === selfJob) {
                    val msg = if (err is UpdateException) {
                        err.message ?: appContext.getString(R.string.settings_update_download_failed)
                    } else {
                        appContext.getString(R.string.settings_update_download_failed)
                    }
                    _uiState.update { state ->
                        if (downloadJob === selfJob) {
                            state.copy(updateState = AppUpdateState.Error(msg))
                        } else {
                            state
                        }
                    }
                }
            } finally {
                if (downloadJob === selfJob) {
                    downloadJob = null
                }
            }
        }
        downloadJob = job
        job.start()
    }

    fun cancelDownload() {
        val job = downloadJob
        downloadJob = null
        job?.cancel()
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.Downloading) {
                state.copy(updateState = AppUpdateState.Available(current.info))
            } else {
                state
            }
        }
    }

    fun dismissUpdateDialog() {
        if (_uiState.value.updateState is AppUpdateState.Downloading) return
        _uiState.update { it.copy(updateState = AppUpdateState.Idle) }
    }

    fun notifyInstallPermissionNeeded() {
        val msg = "Aktifkan izin \"Izinkan dari sumber ini\", lalu tekan Install lagi."
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.ReadyToInstall) {
                state.copy(updateState = current.copy(installMessage = msg))
            } else {
                state.copy(statusMessage = msg)
            }
        }
    }

    fun notifyInstallError(message: String) {
        val safeMsg = message.take(140)
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.ReadyToInstall) {
                state.copy(updateState = current.copy(installMessage = safeMsg))
            } else {
                state.copy(statusMessage = safeMsg)
            }
        }
    }

    private companion object {
        const val SYNC_STOP_WAIT_MS = 2_000L
    }
}
