package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NonChromeBrowserMatcherTest {

    private val matcher = NonChromeBrowserMatcher()

    private fun descriptor(pkg: String, customTab: Boolean = true): BrowserDescriptor {
        return BrowserDescriptor(pkg, emptySet(), "1.0", customTab)
    }

    @Test
    fun rejectsAllChromePackages() {
        assertFalse(matcher.matches(descriptor("com.android.chrome")))
        assertFalse(matcher.matches(descriptor("com.chrome.beta")))
        assertFalse(matcher.matches(descriptor("com.chrome.dev")))
        assertFalse(matcher.matches(descriptor("com.chrome.canary")))
    }

    @Test
    fun acceptsOperaAndOtherBrowsers() {
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = false)))
        assertTrue(matcher.matches(descriptor("org.mozilla.firefox", customTab = true)))
    }

    @Test
    fun identifiesPreferredOperaPackages() {
        assertTrue(matcher.isPreferredOpera("com.opera.browser"))
        assertTrue(matcher.isPreferredOpera("com.opera.mini.native"))
        assertFalse(matcher.isPreferredOpera("org.mozilla.firefox"))
    }
}
