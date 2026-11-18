package com.m3n54.photosync.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = "",
    val statusMessage: String? = null
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val authStore = EncryptedAuthStore(application)
    val authManager = GoogleAuthManager(application, authStore)
    private val db = SyncDatabase.getInstance(application)

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            isSignedIn = authManager.isSignedIn(),
            email = authManager.currentEmail(),
            clientId = authManager.resolveClientId()
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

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

    fun resetSyncHistory() {
        viewModelScope.launch {
            db.syncItemDao().clearAll()
            db.folderAlbumDao().clearAll()
            refreshAuthState("Riwayat sync dan peta album direset.")
        }
    }
}
