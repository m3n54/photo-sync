package com.m3n54.photosync.auth

import com.m3n54.photosync.domain.BrowserTrustLevel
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
            NonChromeBrowserMatcher.OPERA_PACKAGE_NAME -> NonChromeBrowserMatcher.OPERA_SIGNATURE_SET
            Browsers.Firefox.PACKAGE_NAME -> Browsers.Firefox.SIGNATURE_SET
            Browsers.SBrowser.PACKAGE_NAME -> Browsers.SBrowser.SIGNATURE_SET
            else -> setOf("test-valid-sig-hash")
        }
    ): BrowserDescriptor {
        return BrowserDescriptor(pkg, signatures, "1.0", customTab)
    }

    @Test
    fun rejectsChromeUnknownSpoofedAndEmptySignatureBrowsersWithoutDowngrade() {
        assertNull(matcher.classify(descriptor("com.android.chrome")))
        assertNull(matcher.classify(descriptor("com.chrome.beta")))
        assertNull(matcher.classify(descriptor("com.chrome.dev")))
        assertNull(matcher.classify(descriptor("com.chrome.canary")))
        assertNull(matcher.classify(descriptor("com.evil.phishing.browser")))
        assertNull(matcher.classify(descriptor("com.brave.browser", signatures = emptySet())))

        // Anti-downgrade: pinned packages with wrong, empty, or extra signatures fail closed
        assertNull(matcher.classify(descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, signatures = emptySet())))
        assertNull(matcher.classify(descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, signatures = setOf("evil-fake-sig"))))
        assertNull(
            matcher.classify(
                descriptor(
                    NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
                    signatures = NonChromeBrowserMatcher.OPERA_SIGNATURE_SET + "evil-extra-signer"
                )
            )
        )
        assertNull(matcher.classify(descriptor(Browsers.Firefox.PACKAGE_NAME, signatures = emptySet())))
        assertNull(matcher.classify(descriptor(Browsers.Firefox.PACKAGE_NAME, signatures = setOf("evil-fake-sig"))))
        assertNull(
            matcher.classify(
                descriptor(
                    Browsers.Firefox.PACKAGE_NAME,
                    signatures = Browsers.Firefox.SIGNATURE_SET + "evil-extra-signer"
                )
            )
        )
        assertNull(matcher.classify(descriptor(Browsers.SBrowser.PACKAGE_NAME, signatures = setOf("evil-fake-sig"))))

        // Strict BrowserMatcher.matches returns true ONLY for cryptographically pinned Tier-1 browsers
        assertTrue(matcher.matches(descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, customTab = true)))
        assertTrue(matcher.matches(descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, customTab = false)))
        assertTrue(matcher.matches(descriptor(Browsers.Firefox.PACKAGE_NAME, customTab = true)))
        assertTrue(matcher.matches(descriptor(Browsers.SBrowser.PACKAGE_NAME, customTab = true)))

        assertFalse(matcher.matches(descriptor("com.brave.browser", customTab = true)))
        assertFalse(matcher.matches(descriptor("com.opera.gx", customTab = true)))
        assertFalse(matcher.matches(descriptor("com.android.chrome", customTab = true)))
    }

    @Test
    fun classifiesTier1PinnedAndTier2CuratedUnpinnedCorrectly() {
        assertEquals(
            BrowserTrustLevel.VERIFIED_PINNED,
            matcher.classify(descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME))
        )
        assertEquals(
            BrowserTrustLevel.VERIFIED_PINNED,
            matcher.classify(descriptor(Browsers.Firefox.PACKAGE_NAME))
        )
        assertEquals(
            BrowserTrustLevel.VERIFIED_PINNED,
            matcher.classify(descriptor(Browsers.SBrowser.PACKAGE_NAME))
        )

        for (pkg in listOf(
            "com.opera.gx",
            "com.opera.mini.native",
            "com.opera.touch",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.vivaldi.browser",
            "com.duckduckgo.mobile.android",
            "org.mozilla.firefox_beta",
            "org.mozilla.fenix"
        )) {
            assertEquals(
                "Expected UNPINNED_WARNING for $pkg",
                BrowserTrustLevel.UNPINNED_WARNING,
                matcher.classify(descriptor(pkg))
            )
        }
    }

    @Test
    fun deduplicatesCustomTabsOrdersTier1BeforeTier2AndHonorsPreferredSelection() {
        val browsers = listOf(
            descriptor("com.android.chrome", true),
            descriptor("com.evil.phishing.browser", true),
            descriptor("com.brave.browser", false),
            descriptor("com.brave.browser", true),
            descriptor(Browsers.SBrowser.PACKAGE_NAME, true),
            descriptor(Browsers.Firefox.PACKAGE_NAME, false),
            descriptor(Browsers.Firefox.PACKAGE_NAME, true),
            descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, false),
            descriptor(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME, true)
        )

        val eligible = matcher.findEligibleBrowsers(browsers)
        assertEquals(
            listOf(
                NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
                Browsers.Firefox.PACKAGE_NAME,
                Browsers.SBrowser.PACKAGE_NAME,
                "com.brave.browser"
            ),
            eligible.map { it.option.packageName }
        )
        assertTrue(eligible.all { it.option.useCustomTab })
        assertEquals(BrowserTrustLevel.VERIFIED_PINNED, eligible[0].option.trustLevel)
        assertEquals(BrowserTrustLevel.VERIFIED_PINNED, eligible[1].option.trustLevel)
        assertEquals(BrowserTrustLevel.VERIFIED_PINNED, eligible[2].option.trustLevel)
        assertEquals(BrowserTrustLevel.UNPINNED_WARNING, eligible[3].option.trustLevel)

        // Default priority: Opera first
        assertEquals(
            NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
            matcher.selectBestBrowser(browsers)?.packageName
        )

        // User prefers Firefox -> honors Firefox
        assertEquals(
            Browsers.Firefox.PACKAGE_NAME,
            matcher.selectBestBrowser(browsers, preferredPackageName = Browsers.Firefox.PACKAGE_NAME)?.packageName
        )

        // User prefers Brave (Tier-2) -> honors Brave explicitly
        assertEquals(
            "com.brave.browser",
            matcher.selectBestBrowser(browsers, preferredPackageName = "com.brave.browser")?.packageName
        )

        // Preferred browser uninstalled -> falls back to Tier-1 Opera, never silently to Tier-2
        assertEquals(
            NonChromeBrowserMatcher.OPERA_PACKAGE_NAME,
            matcher.selectBestBrowser(browsers, preferredPackageName = "com.vivaldi.browser")?.packageName
        )

        // Only Tier-2 installed -> falls back to Tier-2 candidate (caller gates with confirmation)
        val onlyBrave = matcher.findEligibleBrowsers(listOf(descriptor("com.brave.browser", false)))
        val resolvedOnlyBrave = matcher.resolveSelectedBrowser(onlyBrave, preferredPackageName = null)
        assertEquals("com.brave.browser", resolvedOnlyBrave?.option?.packageName)
        assertEquals(BrowserTrustLevel.UNPINNED_WARNING, resolvedOnlyBrave?.option?.trustLevel)
        assertEquals(false, resolvedOnlyBrave?.option?.useCustomTab)
    }

    @Test
    fun mapsFriendlyBrowserDisplayNames() {
        assertEquals("Opera", matcher.browserDisplayName(NonChromeBrowserMatcher.OPERA_PACKAGE_NAME))
        assertEquals("Firefox", matcher.browserDisplayName(Browsers.Firefox.PACKAGE_NAME))
        assertEquals("Samsung Internet", matcher.browserDisplayName(Browsers.SBrowser.PACKAGE_NAME))
        assertEquals("Brave", matcher.browserDisplayName("com.brave.browser"))
        assertEquals("Opera GX", matcher.browserDisplayName("com.opera.gx"))
        assertEquals("Microsoft Edge", matcher.browserDisplayName("com.microsoft.emmx"))
    }
}
