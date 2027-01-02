package com.m3n54.photosync.auth

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthState
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean

interface AuthStore {
    fun consumeRecoveryFlag(): Boolean
    fun markPendingAccountDbWipe()
    fun clearPendingAccountDbWipe()
    fun hasPendingAccountDbWipe(): Boolean
    fun saveSession(state: AuthState, email: String?, sub: String?)
    fun saveAuthState(state: AuthState)
    fun loadAuthState(): AuthState?
    fun saveUserEmail(email: String?)
    fun loadUserEmail(): String?
    fun saveAccountSub(sub: String?)
    fun loadAccountSub(): String?
    fun clearAuth()
}

class EncryptedAuthStore(
    context: Context
) : AuthStore {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val recoveredFromCorruption = AtomicBoolean(false)

    private val flagsPrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(FLAGS_PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun getOrCreatePrefsLocked(): SharedPreferences {
        return cachedPrefs ?: createEncryptedPrefsWithRecovery().also { cachedPrefs = it }
    }

    private fun <T> withPrefsReadRecoveryLocked(defaultValue: T, block: (SharedPreferences) -> T): T {
        return try {
            block(getOrCreatePrefsLocked())
        } catch (err: Exception) {
            if (!isCryptoCorruptionError(err)) throw err
            recoverFromCorruptionLocked()
            defaultValue
        }
    }

    private fun withPrefsWriteRecoveryLocked(block: (SharedPreferences) -> Unit) {
        try {
            block(getOrCreatePrefsLocked())
        } catch (err: Exception) {
            if (!isCryptoCorruptionError(err)) throw err
            recoverFromCorruptionLocked()
            block(getOrCreatePrefsLocked())
        }
    }

    private fun isCryptoCorruptionError(err: Throwable): Boolean {
        return err is SecurityException || err is GeneralSecurityException || err is IOException
    }

    private fun recoverFromCorruptionLocked() {
        cachedPrefs = null
        wipeCorruptedStore()
        recoveredFromCorruption.set(true)
        markPendingAccountDbWipe()
    }

    private fun createEncryptedPrefsWithRecovery(): SharedPreferences {
        return try {
            buildEncryptedPrefs()
        } catch (err: Exception) {
            if (!isCryptoCorruptionError(err)) throw err
            recoverFromCorruptionLocked()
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

    override fun consumeRecoveryFlag(): Boolean = recoveredFromCorruption.getAndSet(false)

    // Synchronous commit is required so crash/process-death preserves account isolation markers.
    @SuppressLint("ApplySharedPref")
    override fun markPendingAccountDbWipe() {
        if (!flagsPrefs.edit().putBoolean(KEY_PENDING_ACCOUNT_DB_WIPE, true).commit()) {
            throw IOException("Gagal menyimpan penanda pembersihan akun.")
        }
    }

    @SuppressLint("ApplySharedPref")
    override fun clearPendingAccountDbWipe() {
        if (!flagsPrefs.edit().remove(KEY_PENDING_ACCOUNT_DB_WIPE).commit()) {
            throw IOException("Gagal menghapus penanda pembersihan akun.")
        }
    }

    override fun hasPendingAccountDbWipe(): Boolean {
        return flagsPrefs.getBoolean(KEY_PENDING_ACCOUNT_DB_WIPE, false)
    }

    @SuppressLint("ApplySharedPref")
    override fun saveSession(state: AuthState, email: String?, sub: String?) {
        synchronized(lock) {
            withPrefsWriteRecoveryLocked { prefs ->
                val ok = prefs.edit()
                    .putString(KEY_AUTH_STATE, state.jsonSerializeString())
                    .putString(KEY_USER_EMAIL, email)
                    .putString(KEY_ACCOUNT_SUB, sub)
                    .commit()
                if (!ok) throw IOException("Gagal menyimpan sesi login terenkripsi.")
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    override fun saveAuthState(state: AuthState) {
        synchronized(lock) {
            withPrefsWriteRecoveryLocked { prefs ->
                val ok = prefs.edit().putString(KEY_AUTH_STATE, state.jsonSerializeString()).commit()
                if (!ok) throw IOException("Gagal menyimpan token login terenkripsi.")
            }
        }
    }

    override fun loadAuthState(): AuthState? = synchronized(lock) {
        val raw = withPrefsReadRecoveryLocked(null) { prefs ->
            prefs.getString(KEY_AUTH_STATE, null)
        } ?: return null
        runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    override fun saveUserEmail(email: String?) {
        synchronized(lock) {
            withPrefsWriteRecoveryLocked { prefs ->
                prefs.edit().putString(KEY_USER_EMAIL, email).apply()
            }
        }
    }

    override fun loadUserEmail(): String? = synchronized(lock) {
        withPrefsReadRecoveryLocked(null) { prefs -> prefs.getString(KEY_USER_EMAIL, null) }
    }

    override fun saveAccountSub(sub: String?) {
        synchronized(lock) {
            withPrefsWriteRecoveryLocked { prefs ->
                prefs.edit().putString(KEY_ACCOUNT_SUB, sub).apply()
            }
        }
    }

    override fun loadAccountSub(): String? = synchronized(lock) {
        withPrefsReadRecoveryLocked(null) { prefs -> prefs.getString(KEY_ACCOUNT_SUB, null) }
    }

    @SuppressLint("ApplySharedPref")
    override fun clearAuth() {
        synchronized(lock) {
            withPrefsWriteRecoveryLocked { prefs ->
                val ok = prefs.edit()
                    .remove(KEY_AUTH_STATE)
                    .remove(KEY_USER_EMAIL)
                    .remove(KEY_ACCOUNT_SUB)
                    .commit()
                if (!ok) throw IOException("Gagal membersihkan sesi login terenkripsi.")
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "photo_sync_auth_encrypted"
        const val FLAGS_PREFS_NAME = "photo_sync_auth_flags"
        const val KEY_AUTH_STATE = "auth_state_json"
        const val KEY_USER_EMAIL = "user_email"
        const val KEY_ACCOUNT_SUB = "account_sub"
        const val KEY_PENDING_ACCOUNT_DB_WIPE = "pending_account_db_wipe"
    }
}
