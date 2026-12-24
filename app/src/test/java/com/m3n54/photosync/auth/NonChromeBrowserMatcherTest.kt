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
    fun rejectsChromeUnknownUnpinnedEmptyAndMultiSignerSpoofedBrowsers() {
        assertFalse(matcher.matches(descriptor("com.android.chrome")))
        assertFalse(matcher.matches(descriptor("com.chrome.beta")))
        assertFalse(matcher.matches(descriptor("com.chrome.dev")))
        assertFalse(matcher.matches(descriptor("com.chrome.canary")))
        assertFalse(matcher.matches(descriptor("com.evil.phishing.browser")))

        // Unpinned packages fail closed
        assertFalse(matcher.matches(descriptor("com.opera.browser", customTab = true)))
        assertFalse(matcher.matches(descriptor("com.brave.browser", customTab = true)))
        assertFalse(matcher.matches(descriptor("com.microsoft.emmx", customTab = true)))
        assertFalse(matcher.matches(descriptor("com.vivaldi.browser", customTab = true)))

        // Empty signatures, spoofed signatures, and extra attacker signatures fail closed
        assertFalse(matcher.matches(descriptor(Browsers.Firefox.PACKAGE_NAME, signatures = emptySet())))
        assertFalse(matcher.matches(descriptor(Browsers.Firefox.PACKAGE_NAME, signatures = setOf("evil-fake-sig"))))
        assertFalse(
            matcher.matches(
                descriptor(
                    Browsers.Firefox.PACKAGE_NAME,
                    signatures = Browsers.Firefox.SIGNATURE_SET + "evil-extra-signer"
                )
            )
        )
        assertFalse(matcher.matches(descriptor(Browsers.SBrowser.PACKAGE_NAME, signatures = setOf("evil-fake-sig"))))

        // Cryptographically pinned non-Chrome browsers pass
        assertTrue(matcher.matches(descriptor(Browsers.Firefox.PACKAGE_NAME, customTab = true)))
        assertTrue(matcher.matches(descriptor(Browsers.Firefox.PACKAGE_NAME, customTab = false)))
        assertTrue(matcher.matches(descriptor(Browsers.SBrowser.PACKAGE_NAME, customTab = true)))
    }

    @Test
    fun prioritizesPinnedFirefoxCustomTabOverSamsungInternetAndIgnoresUnpinned() {
        val browsers = listOf(
            descriptor("com.android.chrome", true),
            descriptor("com.opera.browser", true),
            descriptor(Browsers.SBrowser.PACKAGE_NAME, true),
            descriptor(Browsers.Firefox.PACKAGE_NAME, false),
            descriptor(Browsers.Firefox.PACKAGE_NAME, true)
        )
        val best = matcher.selectBestBrowser(browsers)
        assertEquals(Browsers.Firefox.PACKAGE_NAME, best?.packageName)
        assertEquals(true, best?.useCustomTab)

        val fallback = matcher.selectBestBrowser(listOf(descriptor(Browsers.SBrowser.PACKAGE_NAME, true)))
        assertEquals(Browsers.SBrowser.PACKAGE_NAME, fallback?.packageName)

        assertNull(matcher.selectBestBrowser(listOf(descriptor("com.opera.browser", true))))
    }

    @Test
    fun mapsFriendlyBrowserDisplayNames() {
        assertEquals("Firefox", matcher.browserDisplayName(Browsers.Firefox.PACKAGE_NAME))
        assertEquals("Samsung Internet", matcher.browserDisplayName(Browsers.SBrowser.PACKAGE_NAME))
    }
}
