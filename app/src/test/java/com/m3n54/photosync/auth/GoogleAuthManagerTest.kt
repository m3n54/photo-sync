package com.m3n54.photosync.auth

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.InMemoryAuthStore
import com.m3n54.photosync.LoopbackTokenEndpointPolicy
import com.m3n54.photosync.buildTestIdToken
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BrowserTrustLevel
import com.m3n54.photosync.domain.OAuthClientIdValidator
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse
import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.Browsers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class GoogleAuthManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    private fun seedSignedInStore(
        baseUrl: String,
        accessToken: String = "initial-tok",
        refreshToken: String = "refresh-tok",
        expiresAtMillis: Long = System.currentTimeMillis() + 3_600_000L
    ): InMemoryAuthStore {
        val store = InMemoryAuthStore()
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq)
            .setAuthorizationCode("code-1")
            .build()
        val state = AuthState(authResp, null as AuthorizationException?)
        val tokenResp = TokenResponse.Builder(
            net.openid.appauth.TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code")
                .setAuthorizationCode("code-1")
                .setRedirectUri(Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect"))
                .build()
        )
            .setAccessToken(accessToken)
            .setRefreshToken(refreshToken)
            .setAccessTokenExpirationTime(expiresAtMillis)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("user@example.com")
        store.saveAccountSub("sub-123")
        return store
    }

    @Test
    fun validatesGoogleAndroidClientIdsStrictly() {
        assertTrue(OAuthClientIdValidator.isValid("1234567890-abcDef_123.apps.googleusercontent.com"))
        assertFalse(OAuthClientIdValidator.isValid(""))
        assertFalse(OAuthClientIdValidator.isValid("   "))
        assertFalse(OAuthClientIdValidator.isValid("12345.googleusercontent.com"))
        assertFalse(OAuthClientIdValidator.isValid("bad space-123.apps.googleusercontent.com"))
    }

    @Test
    fun rejectsProductionHttpLoopbackTokenEndpointByDefault() {
        assertTrue(GoogleTokenEndpointPolicy.isAllowed(Uri.parse("https://oauth2.googleapis.com/token")))
        assertFalse(GoogleTokenEndpointPolicy.isAllowed(Uri.parse("http://127.0.0.1:8080/token")))
        assertFalse(GoogleTokenEndpointPolicy.isAllowed(Uri.parse("http://localhost:8080/token")))
        assertFalse(GoogleTokenEndpointPolicy.isAllowed(Uri.parse("https://evil.example.com/token")))
    }

    @Test
    fun validateAndExtractIdTokenClaimsEnforcesOidcClaims() {
        val manager = GoogleAuthManager(
            context = context,
            authStore = InMemoryAuthStore(),
            httpClient = OkHttpClient(),
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val clientId = "123-abc.apps.googleusercontent.com"
        val validToken = buildTestIdToken(
            sub = "sub-valid",
            email = "valid@example.com",
            aud = clientId,
            nonce = "nonce-1"
        )
        val claims = manager.validateAndExtractIdTokenClaims(validToken, clientId, "nonce-1")
        assertEquals("sub-valid", claims.sub)
        assertEquals("valid@example.com", claims.email)

        val invalidCases = listOf(
            null,
            "not.a.valid.jwt.token",
            buildTestIdToken(iss = "https://evil.example.com", aud = clientId, nonce = "nonce-1"),
            buildTestIdToken(aud = "other-client.apps.googleusercontent.com", nonce = "nonce-1"),
            buildTestIdToken(aud = clientId, nonce = "wrong-nonce"),
            buildTestIdToken(aud = clientId, nonce = "nonce-1", expSeconds = 100L),
            buildTestIdToken(sub = "", aud = clientId, nonce = "nonce-1")
        )
        for (bad in invalidCases) {
            var threw = false
            try {
                manager.validateAndExtractIdTokenClaims(bad, clientId, "nonce-1")
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected failure for invalid idToken: $bad", threw)
        }
        manager.dispose()
    }

    @Test
    fun validateAndExtractIdTokenClaimsRejectsJsonNullSubAndTreatsJsonNullEmailAsNull() {
        val manager = GoogleAuthManager(
            context = context,
            authStore = InMemoryAuthStore(),
            httpClient = OkHttpClient(),
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val clientId = "123-abc.apps.googleusercontent.com"
        val futureExp = (System.currentTimeMillis() / 1000L) + 3600L

        fun jwtWithRawPayload(payloadJson: String): String {
            val header = android.util.Base64.encodeToString(
                """{"alg":"RS256","typ":"JWT"}""".toByteArray(),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            val payload = android.util.Base64.encodeToString(
                payloadJson.toByteArray(),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            return "$header.$payload.sig"
        }

        val nullEmailJwt = jwtWithRawPayload(
            """{"iss":"https://accounts.google.com","aud":"$clientId","exp":$futureExp,"sub":"sub-real","email":null}"""
        )
        val claims = manager.validateAndExtractIdTokenClaims(nullEmailJwt, clientId, null)
        assertEquals("sub-real", claims.sub)
        assertNull(claims.email)

        val nullSubJwt = jwtWithRawPayload(
            """{"iss":"https://accounts.google.com","aud":"$clientId","exp":$futureExp,"sub":null,"email":"a@b.com"}"""
        )
        var threwForNullSub = false
        try {
            manager.validateAndExtractIdTokenClaims(nullSubJwt, clientId, null)
        } catch (_: IllegalStateException) {
            threwForNullSub = true
        }
        assertTrue(threwForNullSub)
        manager.dispose()
    }

    @Test
    fun handleAuthResponseAbortsAccountSwitchWhenPreviousSyncIsNotIdle() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("code-2").build()
        val idToken = buildTestIdToken(
            sub = "sub-account-b",
            email = "b@example.com",
            aud = "123-abc.apps.googleusercontent.com",
            nonce = authReq.nonce
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"access_token":"b-at","refresh_token":"b-rt","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}"""
                )
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val result = manager.handleAuthResponse(
            intent = authResp.toIntent(),
            onBeforePublishAccountSwitch = { false }
        )

        assertTrue(result.isFailure)
        assertEquals("sub-123", store.loadAccountSub())
        assertEquals("user@example.com", store.loadUserEmail())
        assertTrue(store.hasPendingAccountDbWipe())
        manager.dispose()
    }

    @Test
    fun forcesSingleRefreshWhenBlockThrows401BeforeLocalExpiry() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"access_token":"refreshed-tok","token_type":"Bearer","expires_in":3600}""")
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )

        val seenTokens = mutableListOf<String>()
        val result = manager.withFreshAccessToken { token ->
            seenTokens.add(token)
            if (seenTokens.size == 1) throw AuthExpiredException("HTTP 401")
            "ok-after-refresh"
        }

        assertEquals("ok-after-refresh", result)
        assertEquals(listOf("initial-tok", "refreshed-tok"), seenTokens)
        manager.dispose()
    }

    @Test
    fun withFreshAccessTokenDoesNotRefreshNewAccountWhenEpochChangesInBlock() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )

        try {
            manager.withFreshAccessToken {
                manager.clearLocalAuthForSignOut()
                throw AuthExpiredException("epoch changed")
            }
            fail("Expected AuthExpiredException")
        } catch (_: AuthExpiredException) {
            // expected
        }
        assertEquals(0, server.requestCount)
        manager.dispose()
    }

    @Test
    fun http5xxWithJsonErrorObjectThrowsTransientIoAndKeepsSignedIn() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":{"code":503,"message":"unavailable"}}""")
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.refreshSession()
        assertTrue(manager.authSession.value.isSignedIn)

        try {
            manager.withFreshAccessToken {
                throw AuthExpiredException("HTTP 401")
            }
            fail("Expected IOException on 503 token endpoint failure")
        } catch (ex: IOException) {
            assertTrue(ex.message?.contains("unavailable") == true)
        }

        assertTrue(manager.isSignedIn())
        assertTrue(manager.authSession.value.isSignedIn)
        manager.dispose()
    }

    @Test
    fun invalidGrantTokenErrorUpdatesAuthSessionToSignedOut() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":"invalid_grant","error_description":"Token has been revoked."}""")
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.refreshSession()
        assertTrue(manager.authSession.value.isSignedIn)

        try {
            manager.withFreshAccessToken {
                throw AuthExpiredException("HTTP 401")
            }
            fail("Expected AuthExpiredException on invalid_grant")
        } catch (_: AuthExpiredException) {
            // expected
        }

        assertFalse(manager.isSignedIn())
        assertFalse(manager.authSession.value.isSignedIn)
        manager.dispose()
    }

    @Test
    fun revokeAndSignOutRevokesTokenAndClearsStore() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val baseUrl = server.url("/").toString().trimEnd('/')
        val store = seedSignedInStore(baseUrl, accessToken = "at-secret", refreshToken = "rt-secret")

        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.revokeAndSignOut()

        assertFalse(manager.isSignedIn())
        assertNull(store.loadAuthState())
        assertNull(store.loadAccountSub())
        val req = server.takeRequest()
        assertTrue(req.body.readUtf8().contains("token=rt-secret"))
        manager.dispose()
    }

    @Test
    fun revokeAndSignOutClearsLocalStoreBeforeNetworkCallEvenIfRevokeFails() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val store = seedSignedInStore(baseUrl, accessToken = "at-secret", refreshToken = "rt-secret")

        var observedSignedInDuringNetworkCall = true
        var observedStoredStateDuringNetworkCall: AuthState? = store.loadAuthState()
        var observedSessionDuringNetworkCall = true

        lateinit var manager: GoogleAuthManager
        val interceptingClient = OkHttpClient.Builder()
            .addInterceptor {
                observedSignedInDuringNetworkCall = manager.isSignedIn()
                observedStoredStateDuringNetworkCall = store.loadAuthState()
                observedSessionDuringNetworkCall = manager.authSession.value.isSignedIn
                throw IOException("Network failure during revoke")
            }
            .build()

        manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = interceptingClient,
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.refreshSession()
        assertTrue(manager.authSession.value.isSignedIn)

        manager.revokeAndSignOut()

        assertFalse(observedSignedInDuringNetworkCall)
        assertNull(observedStoredStateDuringNetworkCall)
        assertFalse(observedSessionDuringNetworkCall)
        assertFalse(manager.isSignedIn())
        assertFalse(manager.authSession.value.isSignedIn)
        assertNull(store.loadAuthState())
        assertNull(store.loadAccountSub())
        manager.dispose()
    }

    @Test
    fun http429AndCaptivePortalHtmlKeepUserSignedIn() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":"rate_limit_exceeded"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/html")
                .setBody("<html>captive portal</html>")
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.refreshSession()

        repeat(2) {
            var threwIo = false
            try {
                manager.withFreshAccessToken { throw AuthExpiredException("HTTP 401") }
            } catch (_: IOException) {
                threwIo = true
            }
            assertTrue(threwIo)
            assertTrue(manager.isSignedIn())
            assertTrue(manager.authSession.value.isSignedIn)
        }
        manager.dispose()
    }

    @Test
    fun nonTerminalOAuthErrorTemporarilyUnavailableKeepsSignedIn() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":"temporarily_unavailable","error_description":"Retry later"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":"temporarily_unavailable","error_description":"Busy"}""")
        )

        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        manager.refreshSession()

        try {
            manager.withFreshAccessToken { throw AuthExpiredException("HTTP 401") }
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }
        assertTrue(manager.isSignedIn())

        try {
            manager.withFreshAccessToken { throw AuthExpiredException("HTTP 401") }
            fail("Expected AuthExpiredException")
        } catch (_: AuthExpiredException) {
            // expected
        }
        assertTrue(manager.isSignedIn())
        assertTrue(manager.authSession.value.isSignedIn)
        manager.dispose()
    }

    @Test
    fun accountSwitchHidesSignedInDuringWipeIncrementsEpochOnPublishAndRevokesNewTokenOnFailure() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("code-switch").build()
        val idToken = buildTestIdToken(
            sub = "sub-account-b",
            email = "b@example.com",
            aud = "123-abc.apps.googleusercontent.com",
            nonce = authReq.nonce
        )

        // Case 1: Successful account switch blocks isSignedIn during wipe and increments epoch BOTH before and after publish.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"access_token":"b-at","refresh_token":"b-rt","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}""")
        )
        val store = seedSignedInStore(baseUrl)
        store.saveAccountSub("sub-account-a")
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val initialEpoch = manager.currentEpoch()
        var signedInDuringWipe: Boolean? = null
        var epochDuringWipe: Long = -1L

        val ok = manager.handleAuthResponse(authResp.toIntent()) {
            signedInDuringWipe = manager.isSignedIn()
            epochDuringWipe = manager.currentEpoch()
            true
        }

        assertTrue(ok.isSuccess)
        assertEquals(false, signedInDuringWipe)
        assertTrue("Epoch must advance before wipe", epochDuringWipe > initialEpoch)
        assertTrue("Epoch must advance again on Account B publish", manager.currentEpoch() > epochDuringWipe)
        assertTrue(manager.isSignedIn())

        // Case 2: Failed wipe revokes newly exchanged Account B refresh token and leaves Account B unpublished.
        val authReq2 = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp2 = AuthorizationResponse.Builder(authReq2).setAuthorizationCode("code-fail").build()
        val idTokenC = buildTestIdToken(
            sub = "sub-account-c",
            email = "c@example.com",
            aud = "123-abc.apps.googleusercontent.com",
            nonce = authReq2.nonce
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"access_token":"c-at","refresh_token":"c-rt-to-revoke","token_type":"Bearer","expires_in":3600,"id_token":"$idTokenC"}""")
        )
        server.enqueue(MockResponse().setResponseCode(200)) // revoke endpoint

        val failResult = manager.handleAuthResponse(authResp2.toIntent()) { false }
        assertTrue(failResult.isFailure)
        assertEquals("sub-account-b", store.loadAccountSub())
        server.takeRequest() // token exchange 1
        server.takeRequest() // token exchange 2
        val revokeReq = server.takeRequest()
        assertEquals("/revoke", revokeReq.path)
        assertTrue(revokeReq.body.readUtf8().contains("token=c-rt-to-revoke"))
        manager.dispose()
    }

    @Test
    fun reLoginWithSameEmailAndMissingStoredSubKeepsLocalHistoryButDifferentEmailWipes() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        fun intentFor(code: String, sub: String, email: String): android.content.Intent {
            val req = AuthorizationRequest.Builder(
                serviceConfig,
                "123-abc.apps.googleusercontent.com",
                ResponseTypeValues.CODE,
                Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
            ).build()
            val resp = AuthorizationResponse.Builder(req).setAuthorizationCode(code).build()
            val idToken = buildTestIdToken(
                sub = sub,
                email = email,
                aud = "123-abc.apps.googleusercontent.com",
                nonce = req.nonce
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(
                        """{"access_token":"at-$code","refresh_token":"rt-$code","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}"""
                    )
            )
            return resp.toIntent()
        }

        val store = seedSignedInStore(baseUrl) // email user@example.com, sub-123
        store.saveAccountSub(null) // session saved by an older version without a stored sub
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        var wipeCalls = 0

        val same = manager.handleAuthResponse(intentFor("c1", "sub-123", "USER@example.com")) {
            wipeCalls++
            true
        }
        assertTrue(same.isSuccess)
        assertEquals(false, same.getOrThrow().accountChanged)
        assertEquals(0, wipeCalls)
        assertEquals("sub-123", store.loadAccountSub())

        store.saveAccountSub(null)
        val other = manager.handleAuthResponse(intentFor("c2", "sub-999", "other@example.com")) {
            wipeCalls++
            true
        }
        assertTrue(other.isSuccess)
        assertEquals(true, other.getOrThrow().accountChanged)
        assertEquals(1, wipeCalls)
        manager.dispose()
    }

    @Test
    fun authExpiryErrorMessageDoesNotDirectUserToBlockedOperaBrowser() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":"invalid_grant"}""")
        )
        val store = seedSignedInStore(baseUrl)
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val err = try {
            manager.withFreshAccessToken { throw AuthExpiredException("HTTP 401") }
            null
        } catch (ex: AuthExpiredException) {
            ex
        }
        assertTrue(err != null)
        assertFalse(err!!.message.orEmpty().contains("Opera", ignoreCase = true))
        manager.dispose()
    }

    @Test
    fun refreshSessionPublishesAvailableBrowsersAndHonorsPreferredSelection() {
        var preferredPkg: String? = null
        val browsers = listOf(
            BrowserDescriptor(
                NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
                NonChromeBrowserMatcher.OPERA_SIGNATURE_SET,
                "105.1",
                true
            ),
            BrowserDescriptor(
                Browsers.Firefox.PACKAGE_NAME,
                Browsers.Firefox.SIGNATURE_SET,
                "120.0",
                true
            ),
            BrowserDescriptor(
                "com.brave.browser",
                setOf("brave-test-sig"),
                "1.70",
                true
            )
        )
        val manager = GoogleAuthManager(
            context = context,
            authStore = InMemoryAuthStore(),
            httpClient = OkHttpClient(),
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy,
            browsersProvider = { browsers },
            preferredBrowserPackageProvider = { preferredPkg }
        )

        manager.refreshSession()
        val initial = manager.authSession.value
        assertEquals(
            listOf(
                NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
                Browsers.Firefox.PACKAGE_NAME,
                "com.brave.browser"
            ),
            initial.availableBrowsers.map { it.packageName }
        )
        assertEquals(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, initial.selectedBrowser?.packageName)
        assertEquals("Opera", initial.resolvedBrowserName)
        assertEquals(BrowserTrustLevel.VERIFIED_PINNED, initial.selectedBrowser?.trustLevel)

        preferredPkg = Browsers.Firefox.PACKAGE_NAME
        manager.refreshSession()
        assertEquals(Browsers.Firefox.PACKAGE_NAME, manager.authSession.value.selectedBrowser?.packageName)
        assertEquals("Firefox", manager.authSession.value.resolvedBrowserName)

        preferredPkg = "com.brave.browser"
        manager.refreshSession()
        assertEquals("com.brave.browser", manager.authSession.value.selectedBrowser?.packageName)
        assertEquals(BrowserTrustLevel.UNPINNED_WARNING, manager.authSession.value.selectedBrowser?.trustLevel)

        manager.dispose()
    }

    @Test
    fun createAuthIntentRejectsUnpinnedBrowserWithoutExplicitConfirmationAndRejectsPackageMismatch() {
        val browsers = listOf(
            BrowserDescriptor("com.brave.browser", setOf("brave-sig"), "1.70", true)
        )
        val manager = GoogleAuthManager(
            context = context,
            authStore = InMemoryAuthStore(),
            httpClient = OkHttpClient(),
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy,
            browsersProvider = { browsers },
            preferredBrowserPackageProvider = { "com.brave.browser" },
            clientIdProvider = { "123456-testclient.apps.googleusercontent.com" }
        )

        var threwUnconfirmed = false
        try {
            manager.createAuthIntent(allowUnpinned = false, expectedPackageName = "com.brave.browser")
        } catch (ex: IllegalStateException) {
            threwUnconfirmed = ex.message.orEmpty().contains("belum terverifikasi", ignoreCase = true)
        }
        assertTrue("Expected unpinned browser without confirmation to fail closed", threwUnconfirmed)

        var threwMismatch = false
        try {
            manager.createAuthIntent(allowUnpinned = true, expectedPackageName = "com.opera.browser")
        } catch (ex: IllegalStateException) {
            threwMismatch = ex.message.orEmpty().contains("berubah", ignoreCase = true)
        }
        assertTrue("Expected mismatched expectedPackageName to fail closed", threwMismatch)

        manager.dispose()
    }

    @Test
    fun legacyInvalidatedSessionWithoutSubTriggersAccountSwitchAndUnverifiedEmailDoesNotMatch() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("code-legacy").build()

        // Legacy store had email saved (no accountSub), and AuthState was cleared (invalidated session)
        val store = InMemoryAuthStore().apply {
            saveUserEmail("legacy@example.com")
        }
        val futureExp = (System.currentTimeMillis() / 1000L) + 3600L
        val header = android.util.Base64.encodeToString(
            """{"alg":"RS256","typ":"JWT"}""".toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        // Same email as legacy, but email_verified=false -> must still treat as account switch!
        val unverifiedPayload = android.util.Base64.encodeToString(
            """{"iss":"https://accounts.google.com","aud":"123-abc.apps.googleusercontent.com","exp":$futureExp,"sub":"sub-new-user","email":"legacy@example.com","email_verified":false,"nonce":"${authReq.nonce}"}""".toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        val unverifiedIdToken = "$header.$unverifiedPayload.sig"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"access_token":"new-at","refresh_token":"new-rt","token_type":"Bearer","expires_in":3600,"id_token":"$unverifiedIdToken"}"""
                )
        )

        var wipeTriggered = false
        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val result = manager.handleAuthResponse(
            intent = authResp.toIntent(),
            onBeforePublishAccountSwitch = {
                wipeTriggered = true
                true
            }
        )
        assertTrue(result.isSuccess)
        assertTrue("Legacy invalidated session with unverified email must trigger account switch", result.getOrThrow().accountChanged)
        assertTrue(wipeTriggered)
        manager.dispose()
    }

    @Test
    fun signOutDuringTokenExchangeAbortsLoginCommitAndLeavesSignedOut() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("$baseUrl/auth"),
            Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("code-race").build()
        val idToken = buildTestIdToken(
            sub = "sub-race",
            email = "race@example.com",
            aud = "123-abc.apps.googleusercontent.com",
            nonce = authReq.nonce
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"access_token":"race-at","refresh_token":"race-rt","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}"""
                )
        )
        server.enqueue(MockResponse().setResponseCode(200))

        val store = InMemoryAuthStore()
        lateinit var manager: GoogleAuthManager
        val interceptingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                if (chain.request().url.encodedPath.endsWith("/token")) {
                    // Simulate concurrent sign-out while token exchange HTTP call is in flight
                    kotlinx.coroutines.runBlocking {
                        manager.clearLocalAuthForSignOut()
                    }
                }
                resp
            }
            .build()
        manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = interceptingClient,
            revokeEndpoint = "$baseUrl/revoke",
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )

        val result = manager.handleAuthResponse(authResp.toIntent())
        assertTrue(result.isFailure)
        assertFalse(manager.isSignedIn())
        assertNull(store.loadAccountSub())
        manager.dispose()
    }

    @Test
    fun validateAndExtractIdTokenClaimsRejectsMismatchedAzpOnSingleAud() {
        val manager = GoogleAuthManager(
            context = context,
            authStore = InMemoryAuthStore(),
            httpClient = OkHttpClient(),
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val clientId = "123-abc.apps.googleusercontent.com"
        val futureExp = (System.currentTimeMillis() / 1000L) + 3600L
        val header = android.util.Base64.encodeToString(
            """{"alg":"RS256","typ":"JWT"}""".toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        val payload = android.util.Base64.encodeToString(
            """{"iss":"https://accounts.google.com","aud":"$clientId","azp":"other-client.apps.googleusercontent.com","exp":$futureExp,"sub":"sub-1","email":"a@b.com"}""".toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        var threw = false
        try {
            manager.validateAndExtractIdTokenClaims("$header.$payload.sig", clientId, null)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Expected mismatched azp on single-string aud to be rejected", threw)
        manager.dispose()
    }
}
