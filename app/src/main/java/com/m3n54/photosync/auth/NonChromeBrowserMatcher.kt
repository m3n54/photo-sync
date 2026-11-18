package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher

class NonChromeBrowserMatcher : BrowserMatcher {

    override fun matches(descriptor: BrowserDescriptor): Boolean {
        return descriptor.packageName !in CHROME_PACKAGES
    }

    fun isPreferredOpera(packageName: String): Boolean {
        return packageName in OPERA_PACKAGES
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
    }
}
