package com.m3n54.photosync

import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.auth.TokenEndpointPolicy
import com.m3n54.photosync.data.remote.UpdateUrlPolicy
import net.openid.appauth.AuthState
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

class InMemoryAuthStore : AuthStore {
    private var authStateJson: String? = null
    private var email: String? = null
    private var accountSub: String? = null
    private var recoveryFlag: Boolean = false
    private var pendingDbWipe: Boolean = false

    fun setRecoveryFlagForTest(value: Boolean) {
        recoveryFlag = value
    }

    override fun consumeRecoveryFlag(): Boolean {
        val current = recoveryFlag
        recoveryFlag = false
        return current
    }

    override fun markPendingAccountDbWipe() {
        pendingDbWipe = true
    }

    override fun clearPendingAccountDbWipe() {
        pendingDbWipe = false
    }

    override fun hasPendingAccountDbWipe(): Boolean = pendingDbWipe

    override fun saveSession(state: AuthState, email: String?, sub: String?) {
        this.authStateJson = state.jsonSerializeString()
        this.email = email
        this.accountSub = sub
    }

    override fun saveAuthState(state: AuthState) {
        this.authStateJson = state.jsonSerializeString()
    }

    override fun loadAuthState(): AuthState? {
        val raw = authStateJson ?: return null
        return runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    override fun saveUserEmail(email: String?) {
        this.email = email
    }

    override fun loadUserEmail(): String? = email

    override fun saveAccountSub(sub: String?) {
        this.accountSub = sub
    }

    override fun loadAccountSub(): String? = accountSub

    override fun clearAuth() {
        authStateJson = null
        email = null
        accountSub = null
    }
}

object LoopbackUpdateUrlPolicy : UpdateUrlPolicy {
    private val loopbackHosts = setOf("127.0.0.1", "localhost", "::1")

    override fun isAllowed(url: String, allowCdnHosts: Boolean): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase(Locale.ROOT)
        if ((parsed.scheme == "http" || parsed.scheme == "https") && host in loopbackHosts) {
            return true
        }
        return false
    }
}

object LoopbackTokenEndpointPolicy : TokenEndpointPolicy {
    private val loopbackHosts = setOf("127.0.0.1", "localhost", "::1")

    override fun isAllowed(endpoint: Uri): Boolean {
        val scheme = endpoint.scheme?.lowercase(Locale.ROOT)
        val host = endpoint.host?.lowercase(Locale.ROOT)
        return (scheme == "http" || scheme == "https") && host in loopbackHosts
    }
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

fun buildTestIdToken(
    sub: String = "sub-123",
    email: String? = "user@example.com",
    aud: String = "123-abc.apps.googleusercontent.com",
    nonce: String? = null,
    iss: String = "https://accounts.google.com",
    expSeconds: Long = (System.currentTimeMillis() / 1000L) + 3600L
): String {
    val header = Base64.encodeToString(
        """{"alg":"RS256","typ":"JWT"}""".toByteArray(),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
    val payloadObj = JSONObject().apply {
        put("iss", iss)
        put("aud", aud)
        put("sub", sub)
        put("exp", expSeconds)
        if (email != null) put("email", email)
        if (nonce != null) put("nonce", nonce)
    }
    val payload = Base64.encodeToString(
        payloadObj.toString().toByteArray(),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
    return "$header.$payload.test-signature"
}
