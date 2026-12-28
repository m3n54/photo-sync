package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.Browsers

class NonChromeBrowserMatcher : BrowserMatcher {

    override fun matches(descriptor: BrowserDescriptor): Boolean {
        val pkg = descriptor.packageName
        if (pkg in CHROME_PACKAGES) return false
        if (pkg !in TRUSTED_PACKAGES) return false
        val sigs = descriptor.signatureHashes
        if (sigs.isNullOrEmpty()) return false
        val pinned = VERIFIED_SIGNATURE_PINS[pkg] ?: return false
        return sigs.all { it in pinned }
    }

    fun selectBestBrowser(browsers: List<BrowserDescriptor>): BrowserDescriptor? {
        val eligible = browsers.filter { matches(it) }
        for (pkg in PINNED_BROWSER_PRIORITY) {
            val match = eligible.firstOrNull { it.packageName == pkg && it.useCustomTab }
                ?: eligible.firstOrNull { it.packageName == pkg }
            if (match != null) return match
        }
        return null
    }

    fun browserDisplayName(packageName: String): String = when (packageName) {
        Browsers.Firefox.PACKAGE_NAME -> "Firefox"
        Browsers.SBrowser.PACKAGE_NAME -> "Samsung Internet"
        else -> packageName
    }

    companion object {
        internal val CHROME_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary"
        )

        internal val PINNED_BROWSER_PRIORITY = listOf(
            Browsers.Firefox.PACKAGE_NAME,
            Browsers.SBrowser.PACKAGE_NAME
        )

        internal val VERIFIED_SIGNATURE_PINS: Map<String, Set<String>> = mapOf(
            Browsers.Firefox.PACKAGE_NAME to Browsers.Firefox.SIGNATURE_SET,
            Browsers.SBrowser.PACKAGE_NAME to Browsers.SBrowser.SIGNATURE_SET
        )

        internal val TRUSTED_PACKAGES: Set<String> = VERIFIED_SIGNATURE_PINS.keys
    }
}
