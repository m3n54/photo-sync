package com.m3n54.photosync.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthState

class EncryptedAuthStore(context: Context) {

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun saveAuthState(state: AuthState) {
        prefs.edit().putString(KEY_AUTH_STATE, state.jsonSerializeString()).apply()
    }

    fun loadAuthState(): AuthState? {
        val raw = prefs.getString(KEY_AUTH_STATE, null) ?: return null
        return runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    fun saveUserEmail(email: String?) {
        prefs.edit().putString(KEY_USER_EMAIL, email).apply()
    }

    fun loadUserEmail(): String? = prefs.getString(KEY_USER_EMAIL, null)

    fun saveCustomClientId(clientId: String?) {
        val trimmed = clientId?.trim().orEmpty()
        prefs.edit().apply {
            if (trimmed.isEmpty()) remove(KEY_CUSTOM_CLIENT_ID)
            else putString(KEY_CUSTOM_CLIENT_ID, trimmed)
        }.apply()
    }

    fun loadCustomClientId(): String? = prefs.getString(KEY_CUSTOM_CLIENT_ID, null)

    fun clearAuth() {
        prefs.edit()
            .remove(KEY_AUTH_STATE)
            .remove(KEY_USER_EMAIL)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "photo_sync_auth_encrypted"
        const val KEY_AUTH_STATE = "auth_state_json"
        const val KEY_USER_EMAIL = "user_email"
        const val KEY_CUSTOM_CLIENT_ID = "custom_client_id"
    }
}
