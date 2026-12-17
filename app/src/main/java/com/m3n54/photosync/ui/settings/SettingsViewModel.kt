package com.m3n54.photosync.ui.settings

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.OAuthClientIdValidator
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val isClientIdValid: Boolean = OAuthClientIdValidator.isValid(BuildConfig.GOOGLE_CLIENT_ID),
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val resolvedBrowserName: String? = null,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SettingsUiState(syncSettings = prefsStore.currentSettings())
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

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

    private companion object {
        const val SYNC_STOP_WAIT_MS = 2_000L
    }
}
