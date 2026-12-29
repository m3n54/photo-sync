package com.m3n54.photosync.auth

import com.m3n54.photosync.domain.BrowserTrustLevel
import com.m3n54.photosync.domain.OAuthBrowserOption
import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.Browsers

class NonChromeBrowserMatcher : BrowserMatcher {

    data class BrowserCandidate(
        val descriptor: BrowserDescriptor,
        val option: OAuthBrowserOption
    )

    internal data class PinnedBrowserSpec(
        val packageName: String,
        val displayName: String,
        val signaturePins: Set<String>
    )

    internal data class CuratedUnpinnedBrowserSpec(
        val packageName: String,
        val displayName: String
    )

    /**
     * Strict fail-closed BrowserMatcher contract: only cryptographically pinned non-Chrome
     * browsers pass default matching. Tier-2 curated unpinned browsers require explicit
     * classification via [classify] and user confirmation before launching OAuth.
     */
    override fun matches(descriptor: BrowserDescriptor): Boolean {
        return classify(descriptor) == BrowserTrustLevel.VERIFIED_PINNED
    }

    /**
     * Classifies a [BrowserDescriptor] into Tier-1 [BrowserTrustLevel.VERIFIED_PINNED],
     * Tier-2 [BrowserTrustLevel.UNPINNED_WARNING], or `null` (rejected).
     *
     * Anti-downgrade invariant: a pinned browser package whose certificate signature does not
     * match its cryptographic pin is always rejected (`null`) and never downgraded to Tier-2.
     */
    fun classify(descriptor: BrowserDescriptor): BrowserTrustLevel? {
        val pkg = descriptor.packageName
        if (pkg in CHROME_PACKAGES) return null
        val sigs = descriptor.signatureHashes
        if (sigs.isNullOrEmpty()) return null

        val pinnedSpec = PINNED_BROWSERS_BY_PACKAGE[pkg]
        if (pinnedSpec != null) {
            return if (sigs.all { it in pinnedSpec.signaturePins }) {
                BrowserTrustLevel.VERIFIED_PINNED
            } else {
                null
            }
        }

        if (pkg in UNPINNED_CURATED_BY_PACKAGE) {
            return BrowserTrustLevel.UNPINNED_WARNING
        }

        return null
    }

    /**
     * Returns all eligible non-Chrome browsers deduplicated by package name (preferring Custom
     * Tabs over standalone browser tabs), ordered with Tier-1 verified pinned browsers first
     * followed by Tier-2 curated unpinned browsers.
     */
    fun findEligibleBrowsers(browsers: List<BrowserDescriptor>): List<BrowserCandidate> {
        val classifiedByPackage = mutableMapOf<String, Pair<BrowserTrustLevel, MutableList<BrowserDescriptor>>>()
        for (descriptor in browsers) {
            val trust = classify(descriptor) ?: continue
            val entry = classifiedByPackage.getOrPut(descriptor.packageName) { trust to mutableListOf() }
            entry.second.add(descriptor)
        }

        fun pickBestDescriptor(descriptors: List<BrowserDescriptor>): BrowserDescriptor {
            return descriptors.firstOrNull { it.useCustomTab } ?: descriptors.first()
        }

        val result = mutableListOf<BrowserCandidate>()
        for (spec in PINNED_BROWSER_SPECS) {
            val entry = classifiedByPackage[spec.packageName] ?: continue
            val chosen = pickBestDescriptor(entry.second)
            result.add(
                BrowserCandidate(
                    descriptor = chosen,
                    option = OAuthBrowserOption(
                        packageName = spec.packageName,
                        displayName = spec.displayName,
                        trustLevel = BrowserTrustLevel.VERIFIED_PINNED,
                        useCustomTab = chosen.useCustomTab
                    )
                )
            )
        }
        for (spec in UNPINNED_CURATED_SPECS) {
            val entry = classifiedByPackage[spec.packageName] ?: continue
            val chosen = pickBestDescriptor(entry.second)
            result.add(
                BrowserCandidate(
                    descriptor = chosen,
                    option = OAuthBrowserOption(
                        packageName = spec.packageName,
                        displayName = spec.displayName,
                        trustLevel = BrowserTrustLevel.UNPINNED_WARNING,
                        useCustomTab = chosen.useCustomTab
                    )
                )
            )
        }
        return result
    }

    /**
     * Resolves the active browser from [candidates]: uses [preferredPackageName] if still
     * eligible, otherwise falls back to the highest-priority Tier-1 verified pinned browser,
     * and only falls back to Tier-2 if no Tier-1 browser is installed.
     */
    fun resolveSelectedBrowser(
        candidates: List<BrowserCandidate>,
        preferredPackageName: String? = null
    ): BrowserCandidate? {
        val preferred = preferredPackageName?.trim()?.takeIf { it.isNotEmpty() }
        if (preferred != null) {
            candidates.firstOrNull { it.option.packageName == preferred }?.let { return it }
        }
        return candidates.firstOrNull { it.option.isVerifiedPinned }
            ?: candidates.firstOrNull()
    }

    fun selectBestBrowser(
        browsers: List<BrowserDescriptor>,
        preferredPackageName: String? = null
    ): BrowserDescriptor? {
        val eligible = findEligibleBrowsers(browsers)
        return resolveSelectedBrowser(eligible, preferredPackageName)?.descriptor
    }

    fun browserDisplayName(packageName: String): String {
        return PINNED_BROWSERS_BY_PACKAGE[packageName]?.displayName
            ?: UNPINNED_CURATED_BY_PACKAGE[packageName]?.displayName
            ?: packageName
    }

    companion object {
        const val OPERA_PACKAGE_NAME = "com.opera.browser"

        /**
         * Official Google Play SourceStamp-verified Opera (`com.opera.browser`) signer certificate
         * SHA-512 digest encoded with AppAuth Base64 (`NO_WRAP | URL_SAFE`).
         * Subject DN: `CN=Opera Software, OU=Unknown, O=Opera, L=Unknown, ST=Unknown, C=NO`
         * SHA-256: `5d6afbf87f652af04647ada0df634cf22370900b164b09d50bd23aa2cb5285b8`
         */
        internal val OPERA_SIGNATURE_SET: Set<String> = setOf(
            "FIJ3IIeqB7V0qHpRNEpYNkhEGA_eJaf7ntca-Oa_6Feev3UkgnpguTNV31JdAmpEFPGNPo0RHqdlU0k-3jWJWw=="
        )

        internal val CHROME_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary"
        )

        internal val PINNED_BROWSER_SPECS: List<PinnedBrowserSpec> = listOf(
            PinnedBrowserSpec(
                packageName = OPERA_PACKAGE_NAME,
                displayName = "Opera",
                signaturePins = OPERA_SIGNATURE_SET
            ),
            PinnedBrowserSpec(
                packageName = Browsers.Firefox.PACKAGE_NAME,
                displayName = "Firefox",
                signaturePins = Browsers.Firefox.SIGNATURE_SET
            ),
            PinnedBrowserSpec(
                packageName = Browsers.SBrowser.PACKAGE_NAME,
                displayName = "Samsung Internet",
                signaturePins = Browsers.SBrowser.SIGNATURE_SET
            )
        )

        internal val UNPINNED_CURATED_SPECS: List<CuratedUnpinnedBrowserSpec> = listOf(
            CuratedUnpinnedBrowserSpec("com.opera.gx", "Opera GX"),
            CuratedUnpinnedBrowserSpec("com.opera.mini.native", "Opera Mini"),
            CuratedUnpinnedBrowserSpec("com.opera.touch", "Opera Touch"),
            CuratedUnpinnedBrowserSpec("com.brave.browser", "Brave"),
            CuratedUnpinnedBrowserSpec("com.microsoft.emmx", "Microsoft Edge"),
            CuratedUnpinnedBrowserSpec("com.vivaldi.browser", "Vivaldi"),
            CuratedUnpinnedBrowserSpec("com.duckduckgo.mobile.android", "DuckDuckGo"),
            CuratedUnpinnedBrowserSpec("org.mozilla.firefox_beta", "Firefox Beta"),
            CuratedUnpinnedBrowserSpec("org.mozilla.fenix", "Firefox Nightly")
        )

        internal val PINNED_BROWSERS_BY_PACKAGE: Map<String, PinnedBrowserSpec> =
            PINNED_BROWSER_SPECS.associateBy { it.packageName }

        internal val UNPINNED_CURATED_BY_PACKAGE: Map<String, CuratedUnpinnedBrowserSpec> =
            UNPINNED_CURATED_SPECS.associateBy { it.packageName }

        internal val PINNED_BROWSER_PRIORITY: List<String> =
            PINNED_BROWSER_SPECS.map { it.packageName }

        internal val VERIFIED_SIGNATURE_PINS: Map<String, Set<String>> =
            PINNED_BROWSER_SPECS.associate { it.packageName to it.signaturePins }

        internal val TRUSTED_PACKAGES: Set<String> = VERIFIED_SIGNATURE_PINS.keys
    }
}
