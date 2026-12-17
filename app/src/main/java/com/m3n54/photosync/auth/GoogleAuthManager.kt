package com.m3n54.photosync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.AuthSession
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.OAuthClientIdValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.NoClientAuthentication
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.BrowserSelector
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class AuthHandleOutcome(
    val email: String?,
    val accountChanged: Boolean
)

class GoogleAuthManager(
    context: Context,
    private val authStore: EncryptedAuthStore,
    private val httpClient: OkHttpClient,
    private val revokeEndpoint: String = "https://oauth2.googleapis.com/revoke",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AuthTokenProvider {

    private val appContext = context.applicationContext
    private val matcher = NonChromeBrowserMatcher()
    private val tokenMutex = Mutex()
    private val authEpoch = AtomicLong(0L)

    @Volatile
    private var cachedState: AuthState? = null

    @Volatile
    private var activeAuthService: AuthorizationService? = null
    private val serviceLock = Any()

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token")
    )

    private val _authSession = MutableStateFlow(AuthSession())
    val authSession: StateFlow<AuthSession> = _authSession.asStateFlow()

    fun refreshSession() {
        val state = loadOrCacheState()
        val browser = resolvePreferredBrowser()
        _authSession.value = AuthSession(
            isSignedIn = state?.isAuthorized == true,
            email = authStore.loadUserEmail(),
            accountSub = authStore.loadAccountSub(),
            resolvedBrowserName = browser?.let { matcher.browserDisplayName(it.packageName) }
        )
    }

    fun resolveClientId(): String = BuildConfig.GOOGLE_CLIENT_ID.trim()

    fun resolveRedirectUri(): Uri = Uri.parse("${BuildConfig.OAUTH_REDIRECT_SCHEME}:/oauth2redirect")

    fun resolvePreferredBrowser(): BrowserDescriptor? {
        val browsers = BrowserSelector.getAllBrowsers(appContext)
        return matcher.selectBestBrowser(browsers)
    }

    private fun getOrBuildAuthService(pinnedBrowser: BrowserDescriptor? = null): AuthorizationService {
        synchronized(serviceLock) {
            if (pinnedBrowser != null) {
                activeAuthService?.dispose()
                val exactMatcher = BrowserMatcher { descriptor ->
                    descriptor.packageName == pinnedBrowser.packageName &&
                        descriptor.useCustomTab == pinnedBrowser.useCustomTab
                }
                val config = AppAuthConfiguration.Builder()
                    .setBrowserMatcher(exactMatcher)
                    .build()
                return AuthorizationService(appContext, config).also { activeAuthService = it }
            }
            return activeAuthService ?: run {
                val config = AppAuthConfiguration.Builder()
                    .setBrowserMatcher(matcher)
                    .build()
                AuthorizationService(appContext, config).also { activeAuthService = it }
            }
        }
    }

    fun createAuthIntent(): Intent {
        val clientId = resolveClientId()
        require(OAuthClientIdValidator.isValid(clientId)) {
            "GOOGLE_CLIENT_ID di local.properties kosong atau tidak valid. Isi lalu rebuild APK."
        }
        val selectedBrowser = resolvePreferredBrowser()
            ?: throw IllegalStateException(
                "Tidak ditemukan browser non-Chrome tepercaya (install Opera terlebih dahulu)."
            )

        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            resolveRedirectUri()
        )
            .setScopes(SCOPES)
            .setPrompt("select_account")
            .build()

        val pinnedService = getOrBuildAuthService(selectedBrowser)
        val customTabsIntent = pinnedService.createCustomTabsIntentBuilder(request.toUri()).build()
        return pinnedService.getAuthorizationRequestIntent(request, customTabsIntent)
    }

    suspend fun handleAuthResponse(intent: Intent): Result<AuthHandleOutcome> {
        return try {
            val resp = AuthorizationResponse.fromIntent(intent)
            val ex = AuthorizationException.fromIntent(intent)
            if (ex != null) throw ex
            requireNotNull(resp) { "Authorization response kosong." }

            val state = AuthState(resp, null)
            val tokenResponse = performTokenRequest(resp.createTokenExchangeRequest())
            state.update(tokenResponse, null)

            val claims = extractIdTokenClaims(tokenResponse.idToken)
            val previousSub = withContext(ioDispatcher) { authStore.loadAccountSub() }
            val accountChanged = previousSub != null && claims.sub != null && previousSub != claims.sub

            withContext(NonCancellable + ioDispatcher) {
                authEpoch.incrementAndGet()
                cachedState = state
                authStore.saveAuthState(state)
                authStore.saveUserEmail(claims.email)
                authStore.saveAccountSub(claims.sub)
                refreshSession()
            }
            Result.success(AuthHandleOutcome(email = claims.email, accountChanged = accountChanged))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override fun currentEpoch(): Long = authEpoch.get()

    override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
        val token = obtainAccessToken(forceRefresh = false)
        return try {
            block(token)
        } catch (authEx: AuthExpiredException) {
            val refreshed = obtainAccessToken(forceRefresh = true)
            if (refreshed == token) throw authEx
            block(refreshed)
        }
    }

    private suspend fun obtainAccessToken(forceRefresh: Boolean): String = tokenMutex.withLock {
        val startEpoch = authEpoch.get()
        val state = withContext(ioDispatcher) { loadOrCacheState() }
            ?: throw AuthExpiredException("Belum login ke akun Google pribadi.")

        if (forceRefresh) {
            state.needsTokenRefresh = true
        }
        val beforeAccessToken = state.accessToken
        val beforeExpiry = state.accessTokenExpirationTime

        val freshToken = if (!state.needsTokenRefresh && !state.accessToken.isNullOrBlank()) {
            state.accessToken!!
        } else {
            val refreshRequest = try {
                state.createTokenRefreshRequest()
            } catch (_: Exception) {
                throw AuthExpiredException("Sesi login kedaluwarsa, silakan login ulang via Opera.")
            }
            try {
                val tokenResp = performTokenRequest(refreshRequest)
                state.update(tokenResp, null)
                tokenResp.accessToken
                    ?: throw AuthExpiredException("Sesi login kedaluwarsa, silakan login ulang via Opera.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: AuthorizationException) {
                state.update(null as TokenResponse?, ex)
                if (ex.type == AuthorizationException.TYPE_OAUTH_TOKEN_ERROR) {
                    withContext(ioDispatcher) {
                        if (authEpoch.get() == startEpoch) {
                            cachedState = state
                            authStore.saveAuthState(state)
                        }
                    }
                    refreshSession()
                }
                throw AuthExpiredException(
                    ex.errorDescription ?: "Sesi login kedaluwarsa, silakan login ulang via Opera."
                )
            } catch (ex: IOException) {
                throw ex
            } catch (ex: AuthExpiredException) {
                throw ex
            } catch (ex: Exception) {
                throw AuthExpiredException(
                    ex.message ?: "Sesi login kedaluwarsa, silakan login ulang via Opera."
                )
            }
        }

        if (authEpoch.get() != startEpoch) {
            throw AuthExpiredException("Sesi akun telah ditutup.")
        }

        if (state.accessToken != beforeAccessToken || state.accessTokenExpirationTime != beforeExpiry) {
            withContext(ioDispatcher) {
                if (authEpoch.get() == startEpoch) {
                    cachedState = state
                    authStore.saveAuthState(state)
                }
            }
        }
        freshToken
    }

    private suspend fun performTokenRequest(tokenRequest: TokenRequest): TokenResponse =
        withContext(ioDispatcher) {
            val endpoint = tokenRequest.configuration.tokenEndpoint
            val host = endpoint.host?.lowercase().orEmpty()
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
            require(endpoint.scheme == "https" || (endpoint.scheme == "http" && isLoopback)) {
                "Token endpoint harus menggunakan HTTPS."
            }

            val formBuilder = FormBody.Builder()
            NoClientAuthentication.INSTANCE.getRequestParameters(tokenRequest.clientId)
                ?.forEach { (k, v) -> formBuilder.add(k, v) }
            tokenRequest.requestParameters.forEach { (k, v) -> formBuilder.add(k, v) }

            val requestBuilder = Request.Builder()
                .url(endpoint.toString())
                .header("Accept", "application/json")
                .post(formBuilder.build())

            NoClientAuthentication.INSTANCE.getRequestHeaders(tokenRequest.clientId)
                ?.forEach { (k, v) -> requestBuilder.header(k, v) }

            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()
                if (response.isSuccessful && json != null && !json.has("error")) {
                    TokenResponse.Builder(tokenRequest)
                        .fromResponseJson(json)
                        .build()
                } else {
                    val errorObj = json?.optJSONObject("error")
                    val error = (json?.opt("error") as? String)?.takeIf { it.isNotBlank() }
                    val errorDesc = (json?.opt("error_description") as? String)?.takeIf { it.isNotBlank() }
                        ?: (errorObj?.opt("message") as? String)?.takeIf { it.isNotBlank() }
                        ?: "Token request failed (HTTP ${response.code})"
                    if (response.code >= 500) {
                        throw IOException(errorDesc)
                    }
                    if (error != null) {
                        val template = AuthorizationException.TokenRequestErrors.byString(error)
                        throw AuthorizationException.fromOAuthTemplate(template, error, errorDesc, null)
                    }
                    throw AuthorizationException.fromTemplate(
                        AuthorizationException.TokenRequestErrors.OTHER,
                        IllegalStateException(errorDesc)
                    )
                }
            }
        }

    fun isSignedIn(): Boolean = loadOrCacheState()?.isAuthorized == true

    fun currentEmail(): String? = authStore.loadUserEmail()

    suspend fun clearLocalAuthForSignOut(): String? = withContext(NonCancellable + ioDispatcher) {
        authEpoch.incrementAndGet()
        val state = loadOrCacheState()
        val token = state?.refreshToken ?: state?.accessToken
        authStore.clearAuth()
        cachedState = null
        refreshSession()
        token
    }

    suspend fun revokeTokenBestEffort(token: String?) {
        if (token.isNullOrBlank()) return
        withContext(ioDispatcher) {
            runCatching {
                val revokeClient = httpClient.newBuilder()
                    .callTimeout(REVOKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .build()
                val body = FormBody.Builder().add("token", token).build()
                val req = Request.Builder().url(revokeEndpoint).post(body).build()
                revokeClient.newCall(req).execute().close()
            }
        }
    }

    suspend fun revokeAndSignOut() {
        val tokenToRevoke = clearLocalAuthForSignOut()
        revokeTokenBestEffort(tokenToRevoke)
    }

    fun dispose() {
        synchronized(serviceLock) {
            activeAuthService?.dispose()
            activeAuthService = null
        }
    }

    private fun loadOrCacheState(): AuthState? {
        return cachedState ?: authStore.loadAuthState()?.also { cachedState = it }
    }

    private data class IdClaims(val sub: String?, val email: String?)

    private fun extractIdTokenClaims(idToken: String?): IdClaims {
        val payloadPart = idToken?.split(".")?.getOrNull(1) ?: return IdClaims(null, null)
        return runCatching {
            val decoded = String(Base64.decode(payloadPart, Base64.URL_SAFE or Base64.NO_WRAP))
            val obj = JSONObject(decoded)
            IdClaims(
                sub = obj.optString("sub").takeIf { it.isNotBlank() },
                email = obj.optString("email").takeIf { it.isNotBlank() }
            )
        }.getOrDefault(IdClaims(null, null))
    }

    companion object {
        private const val REVOKE_TIMEOUT_SECONDS = 5L
        val SCOPES = listOf(
            "https://www.googleapis.com/auth/photoslibrary.appendonly",
            "https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata",
            "openid",
            "email",
            "profile"
        )
    }
}
