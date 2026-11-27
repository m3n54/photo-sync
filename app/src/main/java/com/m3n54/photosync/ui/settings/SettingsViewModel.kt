package com.m3n54.photosync.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.service.AutoBackupScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = "",
    val buildClientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val authStore = EncryptedAuthStore(application)
    val authManager = GoogleAuthManager(application, authStore)
    private val db = SyncDatabase.getInstance(application)
    private val prefsStore = SyncPreferencesStore.getInstance(application)
    private val mediaRepo = MediaStoreRepository(application.contentResolver)

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            isSignedIn = authManager.isSignedIn(),
            email = authManager.currentEmail(),
            clientId = authManager.resolveClientId(),
            syncSettings = prefsStore.currentSettings()
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            prefsStore.settings.collect { settings ->
                _uiState.value = _uiState.value.copy(syncSettings = settings)
            }
        }
        refreshBuckets()
    }

    fun refreshBuckets() {
        val app = getApplication<Application>()
        if (!MediaPermissionsHelper.hasMediaPermissions(app)) return
        viewModelScope.launch {
            val media = mediaRepo.loadAllMedia()
            val buckets = MediaStoreRepository.extractBuckets(media)
            _uiState.value = _uiState.value.copy(availableBuckets = buckets)
        }
    }

    fun refreshAuthState(message: String? = null) {
        _uiState.value = _uiState.value.copy(
            isSignedIn = authManager.isSignedIn(),
            email = authManager.currentEmail(),
            clientId = authManager.resolveClientId(),
            statusMessage = message
        )
    }

    fun updateClientId(value: String) {
        authStore.saveCustomClientId(value)
        refreshAuthState("Client ID tersimpan.")
    }

    fun signOut() {
        authManager.signOut()
        refreshAuthState("Akun terputus dari aplikasi.")
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        prefsStore.setAutoBackupEnabled(enabled)
        AutoBackupScheduler.syncSchedule(getApplication(), prefsStore.currentSettings())
        refreshAuthState(
            if (enabled) "Auto-Backup terjadwal aktif." else "Auto-Backup terjadwal dimatikan."
        )
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefsStore.setWifiOnly(wifiOnly)
        AutoBackupScheduler.syncSchedule(getApplication(), prefsStore.currentSettings())
    }

    fun setRequireCharging(requireCharging: Boolean) {
        prefsStore.setRequireCharging(requireCharging)
        AutoBackupScheduler.syncSchedule(getApplication(), prefsStore.currentSettings())
    }

    fun setIntervalHours(hours: Long) {
        prefsStore.setIntervalHours(hours)
        AutoBackupScheduler.syncSchedule(getApplication(), prefsStore.currentSettings())
    }

    fun setMonitorAllFolders(monitorAll: Boolean) {
        prefsStore.setMonitorAllFolders(monitorAll)
    }

    fun toggleMonitoredFolder(bucketName: String) {
        prefsStore.toggleMonitoredFolder(bucketName)
    }

    fun runAutoBackupNow() {
        val current = prefsStore.currentSettings()
        AutoBackupScheduler.enqueueImmediate(getApplication(), current)
        refreshAuthState(
            if (current.wifiOnly) "Auto-backup diantrekan (menunggu Wi-Fi)."
            else "Auto-backup diantrekan."
        )
    }

    fun resetSyncHistory() {
        viewModelScope.launch {
            db.syncItemDao().clearAll()
            db.folderAlbumDao().clearAll()
            refreshAuthState("Riwayat sync dan peta album direset.")
        }
    }
}
