package com.m3n54.photosync.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.OAuthClientIdValidator
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse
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
    ): EncryptedAuthStore {
        val store = EncryptedAuthStore(context, usePlainFallbackForTest = true)
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("$baseUrl/auth"),
            android.net.Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq)
            .setAuthorizationCode("code-1")
            .build()
        val state = AuthState(authResp, null as AuthorizationException?)
        val tokenResp = TokenResponse.Builder(
            net.openid.appauth.TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code")
                .setAuthorizationCode("code-1")
                .setRedirectUri(android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect"))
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
            revokeEndpoint = "$baseUrl/revoke"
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
            revokeEndpoint = "$baseUrl/revoke"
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
            revokeEndpoint = "$baseUrl/revoke"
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
            revokeEndpoint = "$baseUrl/revoke"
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
            .addInterceptor { chain ->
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
            revokeEndpoint = "$baseUrl/revoke"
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
}
