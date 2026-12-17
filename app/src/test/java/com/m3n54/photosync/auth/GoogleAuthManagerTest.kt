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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
            .setAccessToken("initial-tok")
            .setRefreshToken("refresh-tok")
            .setAccessTokenExpirationTime(System.currentTimeMillis() + 3_600_000L)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("user@example.com")
        store.saveAccountSub("sub-123")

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
    fun revokeAndSignOutRevokesTokenAndClearsStore() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val baseUrl = server.url("/").toString().trimEnd('/')
        val store = EncryptedAuthStore(context, usePlainFallbackForTest = true)
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("$baseUrl/auth"),
            android.net.Uri.parse("$baseUrl/token")
        )
        val state = AuthState(serviceConfig)
        val tokenResp = TokenResponse.Builder(
            net.openid.appauth.TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("refresh_token")
                .setRefreshToken("rt-secret")
                .build()
        )
            .setAccessToken("at-secret")
            .setRefreshToken("rt-secret")
            .setAccessTokenExpirationTime(System.currentTimeMillis() + 3_600_000L)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("user@example.com")
        store.saveAccountSub("sub-123")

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
}
