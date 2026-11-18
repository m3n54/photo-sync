package com.m3n54.photosync

import org.junit.Assert.assertTrue
import org.junit.Test

class BuildConfigTest {
    @Test
    fun oauthRedirectSchemeIsNotEmpty() {
        assertTrue(BuildConfig.OAUTH_REDIRECT_SCHEME.isNotBlank())
    }
}
