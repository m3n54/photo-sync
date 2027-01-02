package com.m3n54.photosync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.core.network.awaitResponse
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class AuthHandleOutcome(
    val email: String?,
    val accountChanged: Boolean,
    val previousTokenToRevoke: String? = null
)

fun interface TokenEndpointPolicy {
    fun isAllowed(endpoint: Uri): Boolean
}

object GoogleTokenEndpointPolicy : TokenEndpointPolicy {
    override fun isAllowed(endpoint: Uri): Boolean {
        val scheme = endpoint.scheme?.lowercase(Locale.ROOT)
        val host = endpoint.host?.lowercase(Locale.ROOT)
        val port = endpoint.port
        return scheme == "https" &&
            host == "oauth2.googleapis.com" &&
            (port == -1 || port == 443) &&
            endpoint.userInfo.isNullOrEmpty()
    }
}

class GoogleAuthManager(
    context: Context,
    private val authStore: AuthStore,
    private val httpClient: OkHttpClient,
    private val revokeEndpoint: String = "https://oauth2.googleapis.com/revoke",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val tokenEndpointPolicy: TokenEndpointPolicy = GoogleTokenEndpointPolicy,
    private val nowSecondsProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    private val browsersProvider: () -> List<BrowserDescriptor> = {
        BrowserSelector.getAllBrowsers(context.applicationContext)
    },
    private val preferredBrowserPackageProvider: () -> String? = { null },
    private val clientIdProvider: () -> String = { BuildConfig.GOOGLE_CLIENT_ID }
) : AuthTokenProvider {

    private val appContext = context.applicationContext
    private val matcher = NonChromeBrowserMatcher()
    private val tokenMutex = Mutex()
    private val authEpoch = AtomicLong(0L)
    private val stateLock = Any()

    private val tokenHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val revokeHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(REVOKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    @Volatile
    private var cachedState: AuthState? = null

    @Volatile
    private var accountSwitchInProgress: Boolean = false

    @Volatile
    private var activeAuthService: AuthorizationService? = null
    private val serviceLock = Any()
    private val authIntentGeneration = AtomicLong(0L)

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token")
    )

    private val _authSession = MutableStateFlow(AuthSession())
    val authSession: StateFlow<AuthSession> = _authSession.asStateFlow()

    fun refreshSession() {
        val (eligible, selected) = resolveBrowserSelection()
        synchronized(stateLock) {
            val state = loadOrCacheStateLocked()
            _authSession.value = AuthSession(
                isSignedIn = state?.isAuthorized == true,
                email = authStore.loadUserEmail(),
                accountSub = authStore.loadAccountSub(),
                availableBrowsers = eligible.map { it.option },
                selectedBrowser = selected?.option
            )
        }
    }

    private fun resolveClientId(): String = clientIdProvider().trim()

    private fun resolveRedirectUri(): Uri = Uri.parse("${BuildConfig.OAUTH_REDIRECT_SCHEME}:/oauth2redirect")

    private fun resolveBrowserSelection(): Pair<List<NonChromeBrowserMatcher.BrowserCandidate>, NonChromeBrowserMatcher.BrowserCandidate?> {
        val eligible = matcher.findEligibleBrowsers(browsersProvider())
        val selected = matcher.resolveSelectedBrowser(eligible, preferredBrowserPackageProvider())
        return eligible to selected
    }

    private fun buildPinnedAuthService(selected: NonChromeBrowserMatcher.BrowserCandidate): AuthorizationService {
        val target = selected.descriptor
        val expectedTrust = selected.option.trustLevel
        val exactMatcher = BrowserMatcher { descriptor ->
            descriptor.packageName == target.packageName &&
                descriptor.useCustomTab == target.useCustomTab &&
                descriptor.signatureHashes == target.signatureHashes &&
                matcher.classify(descriptor) == expectedTrust
        }
        val config = AppAuthConfiguration.Builder()
            .setBrowserMatcher(exactMatcher)
            .build()
        return AuthorizationService(appContext, config)
    }

    fun createAuthIntent(
        allowUnpinned: Boolean = false,
        expectedPackageName: String? = null
    ): Intent {
        val intentGen = authIntentGeneration.get()
        val clientId = resolveClientId()
        require(OAuthClientIdValidator.isValid(clientId)) {
            "GOOGLE_CLIENT_ID di local.properties kosong atau tidak valid. Isi lalu rebuild APK."
        }
        val (_, selectedBrowser) = resolveBrowserSelection()
        if (selectedBrowser == null) {
            throw IllegalStateException(
                "Tidak ditemukan browser non-Chrome yang didukung (install Opera, Firefox, atau Samsung Internet terlebih dahulu)."
            )
        }
        if (expectedPackageName != null && selectedBrowser.option.packageName != expectedPackageName) {
            throw IllegalStateException(
                "Pilihan browser berubah. Silakan pilih ulang browser di Pengaturan."
            )
        }
        if (!selectedBrowser.option.isVerifiedPinned && !allowUnpinned) {
            throw IllegalStateException(
                "Browser ${selectedBrowser.option.displayName} belum terverifikasi signature-nya. Konfirmasi terlebih dahulu sebelum login."
            )
        }

        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            resolveRedirectUri()
        )
            .setScopes(SCOPES)
            .setPrompt("select_account")
            .build()

        val pinnedService = buildPinnedAuthService(selectedBrowser)
        val authIntent = try {
            val customTabsIntent = pinnedService.createCustomTabsIntentBuilder(request.toUri()).build()
            pinnedService.getAuthorizationRequestIntent(request, customTabsIntent)
        } catch (t: Throwable) {
            runCatching { pinnedService.dispose() }
            throw t
        }

        val previousService: AuthorizationService?
        val cancelledConcurrently: Boolean
        synchronized(serviceLock) {
            if (authIntentGeneration.get() != intentGen) {
                previousService = null
                cancelledConcurrently = true
            } else {
                previousService = activeAuthService
                activeAuthService = pinnedService
                cancelledConcurrently = false
            }
        }
        if (cancelledConcurrently) {
            runCatching { pinnedService.dispose() }
            throw CancellationException("Sesi login dibatalkan.")
        }
        if (previousService != null) {
            runCatching { previousService.dispose() }
        }
        return authIntent
    }

    private val sessionTransitionMutex = Mutex()
    private val signOutSeq = AtomicLong(0L)

    suspend fun handleAuthResponse(
        intent: Intent,
        onBeforePublishAccountSwitch: (suspend () -> Boolean)? = null
    ): Result<AuthHandleOutcome> {
        val startSignOutSeq = signOutSeq.get()
        return try {
            val resp = AuthorizationResponse.fromIntent(intent)
            val ex = AuthorizationException.fromIntent(intent)
            if (ex != null) throw ex
            requireNotNull(resp) { "Authorization response kosong." }
            val configuredClientId = resolveClientId()
            if (OAuthClientIdValidator.isValid(configuredClientId)) {
                require(resp.request.clientId == configuredClientId) {
                    "Client ID respons otentikasi tidak cocok dengan konfigurasi aplikasi."
                }
            }

            val state = AuthState(resp, null)
            val tokenResponse = performTokenRequest(resp.createTokenExchangeRequest())
            state.update(tokenResponse, null)
            val newTokenForRollback = tokenResponse.refreshToken ?: tokenResponse.accessToken

            val claims = validateAndExtractIdTokenClaims(
                idToken = tokenResponse.idToken,
                expectedClientId = resp.request.clientId,
                expectedNonce = resp.request.nonce
            )

            sessionTransitionMutex.withLock {
                if (signOutSeq.get() != startSignOutSeq) {
                    revokeTokenBestEffort(newTokenForRollback)
                    throw IllegalStateException("Login dibatalkan karena pengguna keluar dari akun.")
                }

                val previous = withContext(ioDispatcher) {
                    synchronized(stateLock) {
                        val prev = loadOrCacheStateLocked()
                        PreviousSessionSnapshot(
                            sub = authStore.loadAccountSub(),
                            email = authStore.loadUserEmail(),
                            token = prev?.refreshToken ?: prev?.accessToken,
                            authorized = prev?.isAuthorized == true,
                            hasStoredState = prev != null
                        )
                    }
                }
                val previousSub = previous.sub
                val previousToken = previous.token
                val hadPreviousSession = previous.authorized ||
                    previousSub != null ||
                    !previous.email.isNullOrBlank() ||
                    previous.hasStoredState
                // Sessions saved before accountSub existed have no stored sub; fall back to a
                // case-insensitive verified email match so re-login of the same account keeps local history.
                val sameAccount = if (previousSub != null) {
                    previousSub == claims.sub
                } else {
                    claims.emailVerified &&
                        !previous.email.isNullOrBlank() &&
                        !claims.email.isNullOrBlank() &&
                        previous.email.equals(claims.email, ignoreCase = true)
                }
                val accountChanged = hadPreviousSession && !sameAccount

                withContext(NonCancellable + ioDispatcher) {
                    val needsWipe = synchronized(stateLock) {
                        if (signOutSeq.get() != startSignOutSeq) {
                            throw IllegalStateException("Login dibatalkan karena pengguna keluar dari akun.")
                        }
                        val pendingWipe = authStore.hasPendingAccountDbWipe()
                        val shouldWipe = accountChanged || pendingWipe
                        if (shouldWipe) {
                            accountSwitchInProgress = true
                            authEpoch.incrementAndGet()
                            authStore.markPendingAccountDbWipe()
                        }
                        shouldWipe
                    }
                    try {
                        if (needsWipe) {
                            val cleanedCleanly = try {
                                onBeforePublishAccountSwitch?.invoke() ?: true
                            } catch (err: Throwable) {
                                revokeTokenBestEffort(newTokenForRollback)
                                throw err
                            }
                            if (!cleanedCleanly) {
                                revokeTokenBestEffort(newTokenForRollback)
                                throw IllegalStateException(
                                    "Backup akun sebelumnya belum berhenti. Coba ganti akun lagi beberapa saat."
                                )
                            }
                        }
                        if (signOutSeq.get() != startSignOutSeq) {
                            revokeTokenBestEffort(newTokenForRollback)
                            throw IllegalStateException("Login dibatalkan karena pengguna keluar dari akun.")
                        }
                        try {
                            synchronized(stateLock) {
                                authStore.saveSession(state, claims.email, claims.sub)
                                authEpoch.incrementAndGet()
                                cachedState = state
                                accountSwitchInProgress = false
                            }
                        } catch (err: Throwable) {
                            revokeTokenBestEffort(newTokenForRollback)
                            throw err
                        }
                    } finally {
                        synchronized(stateLock) {
                            accountSwitchInProgress = false
                        }
                    }
                    refreshSession()
                }
                Result.success(
                    AuthHandleOutcome(
                        email = claims.email,
                        accountChanged = accountChanged,
                        previousTokenToRevoke = if (accountChanged) previousToken else null
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            dispose()
        }
    }

    override fun currentEpoch(): Long = authEpoch.get()

    override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
        val beforeEpoch = authEpoch.get()
        val token = obtainAccessToken(forceRefresh = false)
        return try {
            block(token)
        } catch (authEx: AuthExpiredException) {
            if (authEpoch.get() != beforeEpoch) throw authEx
            val refreshed = obtainAccessToken(forceRefresh = true)
            if (refreshed == token || authEpoch.get() != beforeEpoch) throw authEx
            block(refreshed)
        }
    }

    private suspend fun obtainAccessToken(forceRefresh: Boolean): String = tokenMutex.withLock {
        val startEpoch = authEpoch.get()
        val snapshotInfo = withContext(ioDispatcher) {
            synchronized(stateLock) {
                if (accountSwitchInProgress) {
                    throw AuthExpiredException("Sedang mengganti akun, silakan tunggu sebentar.")
                }
                val state = loadOrCacheStateLocked()
                    ?: throw AuthExpiredException("Belum login ke akun Google pribadi.")
                val currentToken = state.accessToken
                // Fast path: avoid JSON serialize/deserialize cloning when the cached access token is still valid.
                if (!forceRefresh && !state.needsTokenRefresh && !currentToken.isNullOrBlank()) {
                    return@synchronized TokenRefreshSnapshot(
                        needsRefresh = false,
                        existingToken = currentToken,
                        beforeAccessToken = currentToken,
                        beforeExpiry = state.accessTokenExpirationTime,
                        refreshRequest = null
                    )
                }
                val snapshot = AuthState.jsonDeserialize(state.jsonSerializeString())
                if (forceRefresh) {
                    snapshot.needsTokenRefresh = true
                }
                val needs = snapshot.needsTokenRefresh || snapshot.accessToken.isNullOrBlank()
                val req = if (needs) {
                    try {
                        snapshot.createTokenRefreshRequest()
                    } catch (_: Exception) {
                        throw AuthExpiredException("Sesi login kedaluwarsa, silakan login ulang di Pengaturan.")
                    }
                } else {
                    null
                }
                TokenRefreshSnapshot(
                    needsRefresh = needs,
                    existingToken = snapshot.accessToken,
                    beforeAccessToken = snapshot.accessToken,
                    beforeExpiry = snapshot.accessTokenExpirationTime,
                    refreshRequest = req
                )
            }
        }

        val (needsRefresh, existingToken, beforeAccessToken, beforeExpiry, refreshRequest) = snapshotInfo
        val (freshToken, updatedState) = if (!needsRefresh && !existingToken.isNullOrBlank()) {
            existingToken to null
        } else {
            val req = refreshRequest
                ?: throw AuthExpiredException("Sesi login kedaluwarsa, silakan login ulang di Pengaturan.")
            try {
                val tokenResp = performTokenRequest(req)
                val updated = withContext(ioDispatcher) {
                    synchronized(stateLock) {
                        if (authEpoch.get() != startEpoch || accountSwitchInProgress) {
                            throw AuthExpiredException("Sesi akun telah ditutup.")
                        }
                        val current = loadOrCacheStateLocked()
                            ?: throw AuthExpiredException("Sesi akun telah ditutup.")
                        val copy = AuthState.jsonDeserialize(current.jsonSerializeString())
                        copy.update(tokenResp, null)
                        copy
                    }
                }
                val newTok = tokenResp.accessToken
                    ?: throw AuthExpiredException("Sesi login kedaluwarsa, silakan login ulang di Pengaturan.")
                newTok to updated
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: AuthorizationException) {
                val isTerminalOAuthError = ex.type == AuthorizationException.TYPE_OAUTH_TOKEN_ERROR &&
                    ex.error in TERMINAL_OAUTH_ERRORS
                if (isTerminalOAuthError) {
                    val updated = withContext(ioDispatcher) {
                        val didSave = synchronized(stateLock) {
                            if (authEpoch.get() == startEpoch && !accountSwitchInProgress) {
                                val current = loadOrCacheStateLocked()
                                if (current != null) {
                                    val copy = AuthState.jsonDeserialize(current.jsonSerializeString())
                                    copy.update(null as TokenResponse?, ex)
                                    authStore.saveAuthState(copy)
                                    cachedState = copy
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        }
                        if (didSave) {
                            refreshSession()
                        }
                        didSave
                    }
                    if (!updated) {
                        // Already cleared or switched concurrently.
                    }
                }
                throw AuthExpiredException(
                    ex.errorDescription ?: "Sesi login kedaluwarsa, silakan login ulang di Pengaturan."
                )
            } catch (ex: IOException) {
                throw ex
            } catch (ex: AuthExpiredException) {
                throw ex
            } catch (ex: Exception) {
                throw AuthExpiredException(
                    ex.message ?: "Sesi login kedaluwarsa, silakan login ulang di Pengaturan."
                )
            }
        }

        if (authEpoch.get() != startEpoch) {
            throw AuthExpiredException("Sesi akun telah ditutup.")
        }

        if (updatedState != null &&
            (updatedState.accessToken != beforeAccessToken || updatedState.accessTokenExpirationTime != beforeExpiry)
        ) {
            withContext(ioDispatcher) {
                synchronized(stateLock) {
                    if (authEpoch.get() == startEpoch) {
                        authStore.saveAuthState(updatedState)
                        cachedState = updatedState
                    }
                }
            }
        }
        freshToken
    }

    private suspend fun performTokenRequest(tokenRequest: TokenRequest): TokenResponse =
        withContext(ioDispatcher) {
            val endpoint = tokenRequest.configuration.tokenEndpoint
            require(tokenEndpointPolicy.isAllowed(endpoint)) {
                "Token endpoint tidak diizinkan."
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

            tokenHttpClient.newCall(requestBuilder.build()).awaitResponse().use { response ->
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
                    if (response.code >= 500 || response.code == 429 || response.code == 408 || json == null || error == null) {
                        throw IOException(errorDesc)
                    }
                    val template = AuthorizationException.TokenRequestErrors.byString(error)
                    throw AuthorizationException.fromOAuthTemplate(template, error, errorDesc, null)
                }
            }
        }

    fun isSignedIn(): Boolean = synchronized(stateLock) {
        !accountSwitchInProgress && loadOrCacheStateLocked()?.isAuthorized == true
    }

    suspend fun clearLocalAuthForSignOut(): String? {
        signOutSeq.incrementAndGet()
        return sessionTransitionMutex.withLock {
            withContext(NonCancellable + ioDispatcher) {
                val token = synchronized(stateLock) {
                    authEpoch.incrementAndGet()
                    val state = loadOrCacheStateLocked()
                    val existing = state?.refreshToken ?: state?.accessToken
                    authStore.markPendingAccountDbWipe()
                    authStore.clearAuth()
                    cachedState = null
                    existing
                }
                refreshSession()
                token
            }
        }
    }

    suspend fun revokeTokenBestEffort(token: String?) {
        if (token.isNullOrBlank()) return
        withContext(ioDispatcher) {
            try {
                val uri = Uri.parse(revokeEndpoint)
                if (!tokenEndpointPolicy.isAllowed(uri)) return@withContext
                val body = FormBody.Builder().add("token", token).build()
                val req = Request.Builder().url(revokeEndpoint).post(body).build()
                revokeHttpClient.newCall(req).awaitResponse().close()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best effort only
            }
        }
    }

    internal suspend fun revokeAndSignOut() {
        val tokenToRevoke = clearLocalAuthForSignOut()
        revokeTokenBestEffort(tokenToRevoke)
    }

    fun dispose() {
        authIntentGeneration.incrementAndGet()
        val toDispose = synchronized(serviceLock) {
            activeAuthService.also { activeAuthService = null }
        }
        if (toDispose != null) {
            runCatching { toDispose.dispose() }
        }
    }

    private fun loadOrCacheStateLocked(): AuthState? {
        return cachedState ?: authStore.loadAuthState()?.also { cachedState = it }
    }

    internal data class IdClaims(
        val sub: String,
        val email: String?,
        val emailVerified: Boolean = true
    )

    private data class PreviousSessionSnapshot(
        val sub: String?,
        val email: String?,
        val token: String?,
        val authorized: Boolean,
        val hasStoredState: Boolean
    )

    private data class TokenRefreshSnapshot(
        val needsRefresh: Boolean,
        val existingToken: String?,
        val beforeAccessToken: String?,
        val beforeExpiry: Long?,
        val refreshRequest: TokenRequest?
    )

    internal fun validateAndExtractIdTokenClaims(
        idToken: String?,
        expectedClientId: String,
        expectedNonce: String?
    ): IdClaims {
        val raw = idToken?.trim()
            ?: throw IllegalStateException("ID token tidak ditemukan dalam respons otentikasi.")
        val parts = raw.split(".")
        if (parts.size != 3 || parts.any { it.isBlank() }) {
            throw IllegalStateException("Format ID token tidak valid.")
        }
        val obj = runCatching {
            val decoded = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            JSONObject(decoded)
        }.getOrElse {
            throw IllegalStateException("Payload ID token tidak dapat dibaca.", it)
        }

        val issuer = obj.optNonBlankString("iss")
        if (issuer == null || issuer !in ALLOWED_ISSUERS) {
            throw IllegalStateException("Issuer ID token tidak valid.")
        }

        val azp = obj.optNonBlankString("azp")
        val audRaw = obj.opt("aud")
        val audienceValid = when (audRaw) {
            is String -> audRaw == expectedClientId && (azp == null || azp == expectedClientId)
            is JSONArray -> {
                val audiences = (0 until audRaw.length()).mapNotNull {
                    (audRaw.opt(it) as? String)?.trim()?.takeIf { s -> s.isNotEmpty() }
                }
                expectedClientId in audiences && (audiences.size == 1 || azp == expectedClientId) &&
                    (azp == null || azp == expectedClientId)
            }
            else -> false
        }
        if (!audienceValid) {
            throw IllegalStateException("Audience ID token tidak cocok dengan Client ID aplikasi.")
        }

        val exp = obj.optLong("exp", -1L)
        val nowSeconds = nowSecondsProvider()
        if (exp <= 0L || exp + ID_TOKEN_CLOCK_SKEW_SECONDS <= nowSeconds) {
            throw IllegalStateException("ID token sudah kedaluwarsa.")
        }

        if (!expectedNonce.isNullOrBlank()) {
            val actualNonce = obj.optNonBlankString("nonce")
            if (actualNonce != expectedNonce) {
                throw IllegalStateException("Nonce ID token tidak cocok.")
            }
        }

        val sub = obj.optNonBlankString("sub")
            ?: throw IllegalStateException("Subject (sub) ID token kosong.")
        val email = obj.optNonBlankString("email")
        val emailVerified = obj.opt("email_verified") != false
        return IdClaims(sub = sub, email = email, emailVerified = emailVerified)
    }

    private fun JSONObject.optNonBlankString(key: String): String? =
        (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val REVOKE_TIMEOUT_SECONDS = 5L
        private const val TOKEN_TIMEOUT_SECONDS = 20L
        private const val ID_TOKEN_CLOCK_SKEW_SECONDS = 300L
        private val ALLOWED_ISSUERS = setOf(
            "https://accounts.google.com",
            "accounts.google.com"
        )
        private val TERMINAL_OAUTH_ERRORS = setOf(
            "invalid_grant",
            "invalid_client",
            "unauthorized_client",
            "invalid_scope"
        )
        val SCOPES = listOf(
            "https://www.googleapis.com/auth/photoslibrary.appendonly",
            "https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata",
            "openid",
            "email",
            "profile"
        )
    }
}
