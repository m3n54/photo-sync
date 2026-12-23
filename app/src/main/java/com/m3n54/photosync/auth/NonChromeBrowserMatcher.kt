package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.Browsers

class NonChromeBrowserMatcher(
    private val additionalSignaturePins: Map<String, Set<String>> = emptyMap()
) : BrowserMatcher {

    override fun matches(descriptor: BrowserDescriptor): Boolean {
        val pkg = descriptor.packageName
        if (pkg in CHROME_PACKAGES) return false
        if (pkg !in TRUSTED_PACKAGES) return false
        val sigs = descriptor.signatureHashes
        if (sigs.isNullOrEmpty()) return false
        val pinned = additionalSignaturePins[pkg] ?: VERIFIED_SIGNATURE_PINS[pkg]
        if (pinned != null) {
            return sigs.any { it in pinned }
        }
        return true
    }

    fun selectBestBrowser(browsers: List<BrowserDescriptor>): BrowserDescriptor? {
        val eligible = browsers.filter { matches(it) }
        for (pkg in OPERA_PACKAGES + TRUSTED_FALLBACK_PACKAGES) {
            val match = eligible.firstOrNull { it.packageName == pkg && it.useCustomTab }
                ?: eligible.firstOrNull { it.packageName == pkg }
            if (match != null) return match
        }
        return null
    }

    fun browserDisplayName(packageName: String): String = when (packageName) {
        "com.opera.browser" -> "Opera"
        "com.opera.touch" -> "Opera Touch"
        "com.opera.gx" -> "Opera GX"
        "com.opera.mini.native" -> "Opera Mini"
        "org.mozilla.firefox" -> "Firefox"
        "com.brave.browser" -> "Brave"
        "com.microsoft.emmx" -> "Microsoft Edge"
        "com.sec.android.app.sbrowser" -> "Samsung Internet"
        "com.vivaldi.browser" -> "Vivaldi"
        else -> packageName
    }

    companion object {
        val CHROME_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary"
        )

        val OPERA_PACKAGES = listOf(
            "com.opera.browser",
            "com.opera.touch",
            "com.opera.gx",
            "com.opera.mini.native"
        )

        val TRUSTED_FALLBACK_PACKAGES = listOf(
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.sec.android.app.sbrowser",
            "com.vivaldi.browser"
        )

        val TRUSTED_PACKAGES: Set<String> = (OPERA_PACKAGES + TRUSTED_FALLBACK_PACKAGES).toSet()

        val VERIFIED_SIGNATURE_PINS: Map<String, Set<String>> = mapOf(
            Browsers.Firefox.PACKAGE_NAME to Browsers.Firefox.SIGNATURE_SET,
            Browsers.SBrowser.PACKAGE_NAME to Browsers.SBrowser.SIGNATURE_SET
        )
    }
}
