package com.m3n54.photosync.domain

class AuthExpiredException(message: String) : Exception(message)

enum class BrowserTrustLevel {
    VERIFIED_PINNED,
    UNPINNED_WARNING
}

data class OAuthBrowserOption(
    val packageName: String,
    val displayName: String,
    val trustLevel: BrowserTrustLevel,
    val useCustomTab: Boolean
) {
    val isVerifiedPinned: Boolean
        get() = trustLevel == BrowserTrustLevel.VERIFIED_PINNED
}

data class AuthSession(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val accountSub: String? = null,
    val availableBrowsers: List<OAuthBrowserOption> = emptyList(),
    val selectedBrowser: OAuthBrowserOption? = null
) {
    val resolvedBrowserName: String?
        get() = selectedBrowser?.displayName
}

interface AuthTokenProvider {
    fun currentEpoch(): Long = 0L
    suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T
}

object OAuthClientIdValidator {
    private val CLIENT_ID_REGEX = Regex("^[0-9]+-[A-Za-z0-9_-]+\\.apps\\.googleusercontent\\.com$")

    fun isValid(clientId: String): Boolean {
        return CLIENT_ID_REGEX.matches(clientId.trim())
    }
}
