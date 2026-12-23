package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.Browsers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NonChromeBrowserMatcherTest {

    private val matcher = NonChromeBrowserMatcher()

    private fun descriptor(
        pkg: String,
        customTab: Boolean = true,
        signatures: Set<String> = when (pkg) {
            Browsers.Firefox.PACKAGE_NAME -> Browsers.Firefox.SIGNATURE_SET
            Browsers.SBrowser.PACKAGE_NAME -> Browsers.SBrowser.SIGNATURE_SET
            else -> setOf("test-valid-sig-hash")
        }
    ): BrowserDescriptor {
        return BrowserDescriptor(pkg, signatures, "1.0", customTab)
    }

    @Test
    fun rejectsChromeUnknownEmptySignaturesAndSpoofedPinnedBrowsers() {
        assertFalse(matcher.matches(descriptor("com.android.chrome")))
        assertFalse(matcher.matches(descriptor("com.chrome.beta")))
        assertFalse(matcher.matches(descriptor("com.chrome.dev")))
        assertFalse(matcher.matches(descriptor("com.chrome.canary")))
        assertFalse(matcher.matches(descriptor("com.evil.phishing.browser")))

        // Rejects empty signatures and spoofed pinned browser signatures
        assertFalse(matcher.matches(descriptor("com.opera.browser", signatures = emptySet())))
        assertFalse(matcher.matches(descriptor("org.mozilla.firefox", signatures = setOf("evil-fake-sig"))))
        assertFalse(matcher.matches(descriptor("com.sec.android.app.sbrowser", signatures = setOf("evil-fake-sig"))))

        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = false)))
        assertTrue(matcher.matches(descriptor("org.mozilla.firefox", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.sec.android.app.sbrowser", customTab = true)))
    }

    @Test
    fun prioritizesOperaCustomTabOverFallbackBrowsers() {
        val browsers = listOf(
            descriptor("com.android.chrome", true),
            descriptor("org.mozilla.firefox", true),
            descriptor("com.opera.browser", false),
            descriptor("com.opera.browser", true)
        )
        val best = matcher.selectBestBrowser(browsers)
        assertEquals("com.opera.browser", best?.packageName)
        assertEquals(true, best?.useCustomTab)

        assertNull(matcher.selectBestBrowser(listOf(descriptor("com.evil.fake", true))))
    }

    @Test
    fun mapsFriendlyBrowserDisplayNames() {
        assertEquals("Opera", matcher.browserDisplayName("com.opera.browser"))
        assertEquals("Opera Mini", matcher.browserDisplayName("com.opera.mini.native"))
        assertEquals("Firefox", matcher.browserDisplayName("org.mozilla.firefox"))
    }
}
