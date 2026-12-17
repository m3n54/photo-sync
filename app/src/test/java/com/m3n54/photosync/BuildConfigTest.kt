package com.m3n54.photosync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildConfigTest {
    @Test
    fun oauthRedirectSchemeHasNoWhitespaceAndValidPrefix() {
        val scheme = BuildConfig.OAUTH_REDIRECT_SCHEME
        assertTrue(scheme.isNotBlank())
        assertEquals(scheme.trim(), scheme)
        assertFalse(scheme.contains(" "))
        assertTrue(
            scheme == "com.m3n54.photosync" ||
                scheme.startsWith("com.googleusercontent.apps.")
        )
    }
}
