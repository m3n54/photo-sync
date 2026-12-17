package com.m3n54.photosync.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthState
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

class EncryptedAuthStore(
    private val context: Context,
    private val usePlainFallbackForTest: Boolean = false
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    @Volatile
    private var recoveredFromCorruption = false

    private val prefs: SharedPreferences by lazy {
        synchronized(lock) {
            if (usePlainFallbackForTest) {
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                createEncryptedPrefsWithRecovery()
            }
        }
    }

    private fun createEncryptedPrefsWithRecovery(): SharedPreferences {
        return try {
            buildEncryptedPrefs()
        } catch (_: GeneralSecurityException) {
            wipeCorruptedStore()
            recoveredFromCorruption = true
            buildEncryptedPrefs()
        } catch (_: IOException) {
            wipeCorruptedStore()
            recoveredFromCorruption = true
            buildEncryptedPrefs()
        }
    }

    private fun buildEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun wipeCorruptedStore() {
        runCatching {
            appContext.deleteSharedPreferences(PREFS_NAME)
        }
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }
    }

    fun consumeRecoveryFlag(): Boolean {
        val wasRecovered = recoveredFromCorruption
        recoveredFromCorruption = false
        return wasRecovered
    }

    fun saveAuthState(state: AuthState) {
        synchronized(lock) {
            prefs.edit().putString(KEY_AUTH_STATE, state.jsonSerializeString()).apply()
        }
    }

    fun loadAuthState(): AuthState? = synchronized(lock) {
        val raw = prefs.getString(KEY_AUTH_STATE, null) ?: return null
        runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    fun saveUserEmail(email: String?) {
        synchronized(lock) {
            prefs.edit().putString(KEY_USER_EMAIL, email).apply()
        }
    }

    fun loadUserEmail(): String? = synchronized(lock) { prefs.getString(KEY_USER_EMAIL, null) }

    fun saveAccountSub(sub: String?) {
        synchronized(lock) {
            prefs.edit().putString(KEY_ACCOUNT_SUB, sub).apply()
        }
    }

    fun loadAccountSub(): String? = synchronized(lock) { prefs.getString(KEY_ACCOUNT_SUB, null) }

    @Deprecated("Replaced in Task 11")
    fun saveCustomClientId(clientId: String?) {}

    @Deprecated("Replaced in Task 11")
    fun loadCustomClientId(): String? = null

    fun clearAuth() {
        synchronized(lock) {
            prefs.edit()
                .remove(KEY_AUTH_STATE)
                .remove(KEY_USER_EMAIL)
                .remove(KEY_ACCOUNT_SUB)
                .commit()
        }
    }

    private companion object {
        const val PREFS_NAME = "photo_sync_auth_encrypted"
        const val KEY_AUTH_STATE = "auth_state_json"
        const val KEY_USER_EMAIL = "user_email"
        const val KEY_ACCOUNT_SUB = "account_sub"
    }
}
