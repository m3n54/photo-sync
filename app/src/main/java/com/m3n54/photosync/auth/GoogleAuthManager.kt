package com.m3n54.photosync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.browser.BrowserSelector
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class AuthExpiredException(message: String) : Exception(message)

class GoogleAuthManager(
    private val context: Context,
    private val authStore: EncryptedAuthStore
) {
    private val matcher = NonChromeBrowserMatcher()

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token")
    )

    private val authService: AuthorizationService by lazy {
        val config = AppAuthConfiguration.Builder()
            .setBrowserMatcher(matcher)
            .build()
        AuthorizationService(context.applicationContext, config)
    }

    fun resolveClientId(): String {
        return authStore.loadCustomClientId()?.takeIf { it.isNotBlank() }
            ?: BuildConfig.GOOGLE_CLIENT_ID
    }

    fun resolveRedirectUri(clientId: String = resolveClientId()): Uri {
        val prefix = clientId.substringBefore(".apps.googleusercontent.com", "")
        val scheme = if (prefix.isNotBlank()) "com.googleusercontent.apps.$prefix"
        else BuildConfig.OAUTH_REDIRECT_SCHEME
        return Uri.parse("$scheme:/oauth2redirect")
    }

    fun createAuthIntent(): Intent {
        val clientId = resolveClientId()
        require(clientId.isNotBlank()) {
            "Google Android OAuth Client ID belum diisi."
        }
        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            resolveRedirectUri(clientId)
        )
            .setScopes(SCOPES)
            .setPrompt("select_account")
            .build()

        val browsers = BrowserSelector.getAllBrowsers(context)
            .filter { matcher.matches(it) }
        val operaBrowser = browsers.firstOrNull { matcher.isPreferredOpera(it.packageName) }
            ?: browsers.firstOrNull()
        requireNotNull(operaBrowser) {
            "Tidak ditemukan browser selain Chrome (install Opera terlebih dahulu)."
        }

        val customTabsIntent = authService.createCustomTabsIntentBuilder(request.toUri())
            .build()
        customTabsIntent.intent.setPackage(operaBrowser.packageName)
        return authService.getAuthorizationRequestIntent(request, customTabsIntent)
    }

    suspend fun handleAuthResponse(intent: Intent): Result<String?> = runCatching {
        val resp = AuthorizationResponse.fromIntent(intent)
        val ex = AuthorizationException.fromIntent(intent)
        if (ex != null) throw ex
        requireNotNull(resp) { "Authorization response kosong." }

        val state = AuthState(resp, null)
        val tokenResponse = suspendCancellableCoroutine { cont ->
            authService.performTokenRequest(resp.createTokenExchangeRequest()) { tokenResp, tokenEx ->
                if (tokenEx != null) {
                    cont.resumeWithException(tokenEx)
                } else if (tokenResp != null) {
                    state.update(tokenResp, null)
                    cont.resume(tokenResp)
                } else {
                    cont.resumeWithException(IllegalStateException("Token exchange kosong."))
                }
            }
        }

        val email = extractEmailFromIdToken(tokenResponse.idToken)
        authStore.saveAuthState(state)
        authStore.saveUserEmail(email)
        email
    }

    suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
        val state = authStore.loadAuthState()
            ?: throw AuthExpiredException("Belum login ke akun Google pribadi.")

        val accessToken = suspendCancellableCoroutine<String> { cont ->
            state.performActionWithFreshTokens(authService) { token, _, ex ->
                if (ex != null || token.isNullOrBlank()) {
                    cont.resumeWithException(
                        AuthExpiredException(ex?.errorDescription ?: "Sesi login kedaluwarsa, silakan login ulang via Opera.")
                    )
                } else {
                    authStore.saveAuthState(state)
                    cont.resume(token)
                }
            }
        }
        return block(accessToken)
    }

    fun isSignedIn(): Boolean = authStore.loadAuthState()?.isAuthorized == true

    fun currentEmail(): String? = authStore.loadUserEmail()

    fun signOut() {
        authStore.clearAuth()
    }

    private fun extractEmailFromIdToken(idToken: String?): String? {
        val payloadPart = idToken?.split(".")?.getOrNull(1) ?: return null
        return runCatching {
            val decoded = String(Base64.decode(payloadPart, Base64.URL_SAFE or Base64.NO_WRAP))
            JSONObject(decoded).optString("email").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    companion object {
        val SCOPES = listOf(
            "https://www.googleapis.com/auth/photoslibrary.appendonly",
            "https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata",
            "openid",
            "email",
            "profile"
        )
    }
}
