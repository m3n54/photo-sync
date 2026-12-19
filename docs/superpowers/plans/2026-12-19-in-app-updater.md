# In-App Updater (GitHub Releases) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an in-app "Cek Update" flow backed by public GitHub Releases (`m3n54/photo-sync`) with safe APK download & `FileProvider` installation, plus a GitHub Actions workflow that builds, signs, and publishes release APKs automatically on `v*` tag pushes.

**Architecture:** Place the release checker/downloader and `@Serializable` DTOs in `data/remote/AppUpdateClient.kt` (automatically covered by the existing `com.m3n54.photosync.data.remote.**` R8 keep rules). Wrap `REQUEST_INSTALL_PACKAGES` permission checks and `FileProvider` install intents inside `data/update/ApkInstallerHelper.kt`. Drive UI state (`Idle`, `Checking`, `UpToDate`, `Available`, `Downloading`, `ReadyToInstall`, `Error`) through `SettingsViewModel`, render a new "Versi & Pembaruan" card + update `AlertDialog` in `SettingsScreen.kt`, and launch system intents from `MainActivity.kt`. Add optional property/env-driven release signing + version overrides in `app/build.gradle.kts` and a tag-triggered workflow in `.github/workflows/release.yml`.

**Tech Stack:** Kotlin 2.0.21, AGP 8.7.3, Jetpack Compose (BOM 2024.10.01, Material 3), OkHttp 4.12.0, Kotlinx Serialization 1.7.3, AndroidX Core `FileProvider`, JUnit4 + Robolectric 4.14 + MockWebServer + Coroutines Test, GitHub Actions (`softprops/action-gh-release`).

**Spec:** User-confirmed design in conversation (no separate spec document):
- Public GitHub repository: `https://github.com/m3n54/photo-sync` (no GitHub token embedded in APK).
- "Cek Update" button inside the app (`SettingsScreen`).
- Download APK & prompt Android package installer via `FileProvider` + `REQUEST_INSTALL_PACKAGES`.
- GitHub Actions workflow for automated signed release APK build & upload on `v*` tag push.
- Feature branch `feat/in-app-updater` branched from `main`.

## Global Constraints

- Target directory: `C:\Menza\photo-sync`, package ID: `com.m3n54.photosync`, `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, JVM target `17`.
- Zero new Gradle dependencies (reuse existing `OkHttp`, `kotlinx.serialization.json`, and `androidx.core.content.FileProvider`).
- Never embed GitHub tokens, API keys, or keystore credentials in source code, APKs, or workflow logs.
- Enforce HTTPS only (`usesCleartextTraffic="false"`) and verify downloaded APK URL host (both initial and final redirected response URL) against an explicit GitHub allowlist (`github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `api.github.com`).
- Validate downloaded APK size (`> 0`, `<= 200 MB`, exact match when release metadata reports `size > 0`) and ZIP magic header (`50 4B 03 04`) before offering install; write to a `.part` temp file inside `cacheDir/updates/` and delete it on failure or cancellation.
- All user-visible UI strings must live in `app/src/main/res/values/strings.xml` in Indonesian.
- Release builds must stay R8-safe (`AppUpdateClient` DTOs live in `com.m3n54.photosync.data.remote`, covered by `app/proguard-rules.pro`).
- Use Windows PowerShell wrapper `.\gradlew.bat` for all Gradle commands.

---

## File Structure Map

### Files to Create
- `app/src/main/java/com/m3n54/photosync/data/remote/AppUpdateClient.kt` — DTOs, `AppUpdateInfo`, `UpdateVersionComparator`, `AppUpdateClient` (`checkLatestRelease`, `downloadApk`).
- `app/src/test/java/com/m3n54/photosync/data/remote/AppUpdateClientTest.kt` — Unit tests with `MockWebServer` for version comparison, JSON parsing, draft/prerelease/missing-APK handling, host allowlist enforcement, APK download progress, size/magic validation, and temp cleanup.
- `app/src/main/java/com/m3n54/photosync/data/update/ApkInstallerHelper.kt` — `REQUEST_INSTALL_PACKAGES` check, unknown-sources settings intent, `FileProvider` install intent, and stale update cache cleanup.
- `app/src/test/java/com/m3n54/photosync/data/update/ApkInstallerHelperTest.kt` — Robolectric tests for intent flags/MIME/URI and cache cleanup.
- `app/src/main/res/xml/file_paths.xml` — Scoped `FileProvider` `<cache-path>` exposing only `updates/`.
- `.github/workflows/release.yml` — Tag-triggered (`v*`) CI workflow running unit tests, decoding signing keystore from GitHub Secrets, building signed release APK with tag-derived `versionName`/`versionCode`, and uploading to GitHub Releases.

### Files to Modify
- `app/src/main/AndroidManifest.xml` — Add `REQUEST_INSTALL_PACKAGES` permission and `FileProvider` declaration.
- `app/src/main/res/values/strings.xml` — Add Indonesian strings for the "Versi & Pembaruan" card, update dialog, download progress, and install permission prompts.
- `app/src/main/java/com/m3n54/photosync/di/AppContainer.kt` — Provide `appUpdateClient` and inject it into `SettingsViewModel`.
- `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsViewModel.kt` — Add `AppUpdateState`, `updateState` in `SettingsUiState`, `checkForUpdates()`, `downloadUpdate()`, `dismissUpdateDialog()`, `notifyInstallPermissionNeeded()`, `notifyInstallError()`.
- `app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt` — Add tests for `checkForUpdates`, `downloadUpdate`, `dismissUpdateDialog`, and error handling.
- `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt` — Add "Versi & Pembaruan" card and update `AlertDialog` (changelog, progress bar, download/install actions).
- `app/src/main/java/com/m3n54/photosync/MainActivity.kt` — Wire `onCheckForUpdates`, `onDownloadUpdate`, `onInstallUpdate`, `onDismissUpdateDialog`, and `REQUEST_INSTALL_PACKAGES` permission launcher flow.
- `app/build.gradle.kts` — Support optional `-PversionCode` / `-PversionName` overrides and env/`local.properties`-based `release` `signingConfig` without breaking local debug builds.

---

### Task 1: Add `AppUpdateClient` and `UpdateVersionComparator`

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/data/remote/AppUpdateClient.kt`
- Test: `app/src/test/java/com/m3n54/photosync/data/remote/AppUpdateClientTest.kt`

**Interfaces:**
- Produces:
  - `data class AppUpdateInfo(val versionTag: String, val releaseName: String, val changelog: String, val htmlUrl: String, val apkName: String, val apkDownloadUrl: String, val apkSizeBytes: Long)`
  - `sealed interface UpdateCheckResult`: `UpToDate(val currentVersion: String)`, `UpdateAvailable(val info: AppUpdateInfo)`
  - `object UpdateVersionComparator`: `fun isNewer(remoteTag: String, currentVersionName: String): Boolean`
  - `class AppUpdateClient(private val httpClient: OkHttpClient, private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL, private val currentVersionName: String = BuildConfig.VERSION_NAME, private val allowHttpForTest: Boolean = false)`
    - `suspend fun checkLatestRelease(): UpdateCheckResult`
    - `suspend fun downloadApk(info: AppUpdateInfo, destinationFile: File, onProgress: (Int) -> Unit = {}): File`
    - `companion object`: `DEFAULT_LATEST_RELEASE_URL = "https://api.github.com/repos/m3n54/photo-sync/releases/latest"`, `MAX_APK_BYTES = 200L * 1024L * 1024L`, `fun isAllowedDownloadUrl(url: String, allowHttpForTest: Boolean = false): Boolean`

- [ ] **Step 1: Write the failing unit tests in `AppUpdateClientTest.kt`**

```kotlin
package com.m3n54.photosync.data.remote

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AppUpdateClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun versionComparatorHandlesSemverAndPrefixes() {
        assertTrue(UpdateVersionComparator.isNewer("v1.0.1", "1.0.0"))
        assertTrue(UpdateVersionComparator.isNewer("V1.2.0", "1.1.9"))
        assertTrue(UpdateVersionComparator.isNewer("1.2", "1.1.9"))
        assertTrue(UpdateVersionComparator.isNewer("2.0.0", "1.99.99"))
        assertFalse(UpdateVersionComparator.isNewer("v1.0.0", "1.0.0"))
        assertFalse(UpdateVersionComparator.isNewer("v0.9.9", "1.0.0"))
        assertFalse(UpdateVersionComparator.isNewer("v1.0.0-alpha", "1.0.0"))
        assertFalse(UpdateVersionComparator.isNewer("invalid-tag", "1.0.0"))
    }

    @Test
    fun allowlistAcceptsOnlyTrustedHttpsGitHubHosts() {
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("https://github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("https://objects.githubusercontent.com/some/path/app.apk"))
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("https://release-assets.githubusercontent.com/some/path/app.apk"))
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("https://api.github.com/repos/m3n54/photo-sync/releases/assets/123"))

        assertFalse(AppUpdateClient.isAllowedDownloadUrl("http://github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com.evil.example/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("not-a-url"))
    }

    @Test
    fun checkLatestReleaseParsesNewerReleaseAndApkAsset() = runTest {
        val apkUrl = "https://github.com/m3n54/photo-sync/releases/download/v1.1.0/photo-sync-v1.1.0.apk"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v1.1.0",
                      "name": "Photo Sync v1.1.0",
                      "body": "- Configurable grid size\n- Bug fixes",
                      "html_url": "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": [
                        {
                          "name": "checksums.txt",
                          "browser_download_url": "https://github.com/m3n54/photo-sync/releases/download/v1.1.0/checksums.txt",
                          "size": 120,
                          "content_type": "text/plain"
                        },
                        {
                          "name": "photo-sync-v1.1.0.apk",
                          "browser_download_url": "$apkUrl",
                          "size": 123456,
                          "content_type": "application/vnd.android.package-archive"
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            allowHttpForTest = true
        )

        val result = client.checkLatestRelease()
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertEquals("v1.1.0", info.versionTag)
        assertEquals("Photo Sync v1.1.0", info.releaseName)
        assertEquals("photo-sync-v1.1.0.apk", info.apkName)
        assertEquals(apkUrl, info.apkDownloadUrl)
        assertEquals(123456L, info.apkSizeBytes)
        assertTrue(info.changelog.contains("Configurable grid size"))
    }

    @Test
    fun checkLatestReleaseReturnsUpToDateWhenVersionMatchesOrOlder() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v1.0.0",
                      "name": "v1.0.0",
                      "body": "Initial",
                      "html_url": "https://github.com/m3n54/photo-sync/releases/tag/v1.0.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": []
                    }
                    """.trimIndent()
                )
        )

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            allowHttpForTest = true
        )

        val result = client.checkLatestRelease()
        assertEquals(UpdateCheckResult.UpToDate("1.0.0"), result)
    }

    @Test
    fun checkLatestReleaseSkipsDraftPrereleaseAndThrowsWhenApkMissing() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v2.0.0",
                      "draft": true,
                      "prerelease": false,
                      "assets": []
                    }
                    """.trimIndent()
                )
        )
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            allowHttpForTest = true
        )
        assertEquals(UpdateCheckResult.UpToDate("1.0.0"), client.checkLatestRelease())

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v2.0.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": [
                        {
                          "name": "notes.txt",
                          "browser_download_url": "https://github.com/m3n54/photo-sync/releases/download/v2.0.0/notes.txt",
                          "size": 10
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )
        var failed = false
        try {
            client.checkLatestRelease()
        } catch (_: IOException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun downloadApkValidatesZipMagicReportsProgressAndWritesAtomically() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(2044) { (it % 127).toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(fakeApk))
        )
        val apkUrl = server.url("/download/app.apk").toString()
        val dest = File(tempFolder.root, "updates/update.apk")
        val progressSteps = mutableListOf<Int>()

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            allowHttpForTest = true
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "notes",
            htmlUrl = "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
            apkName = "app.apk",
            apkDownloadUrl = apkUrl,
            apkSizeBytes = fakeApk.size.toLong()
        )

        val downloaded = client.downloadApk(info, dest) { pct -> progressSteps.add(pct) }
        assertTrue(downloaded.exists())
        assertEquals(fakeApk.size.toLong(), downloaded.length())
        assertFalse(File(dest.parentFile, "${dest.name}.part").exists())
        assertTrue(progressSteps.last() == 100)
    }

    @Test
    fun downloadApkRejectsInvalidMagicAndCleansUpTempFile() = runTest {
        val badBytes = "not-an-apk-html-error".toByteArray()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(badBytes))
        )
        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            allowHttpForTest = true
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            htmlUrl = "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = badBytes.size.toLong()
        )

        var threw = false
        try {
            client.downloadApk(info, dest)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(dest.exists())
        assertFalse(File(dest.parentFile, "${dest.name}.part").exists())
    }

    @Test
    fun downloadApkRejectsDisallowedHostBeforeRequest() = runTest {
        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = "https://api.github.com/repos/m3n54/photo-sync/releases/latest",
            currentVersionName = "1.0.0",
            allowHttpForTest = false
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            htmlUrl = "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
            apkName = "app.apk",
            apkDownloadUrl = "https://evil.example.com/app.apk",
            apkSizeBytes = 100L
        )

        var threw = false
        try {
            client.downloadApk(info, dest)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, server.requestCount)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.remote.AppUpdateClientTest"`
Expected: FAIL with unresolved references (`AppUpdateClient`, `UpdateVersionComparator`, `AppUpdateInfo`, `UpdateCheckResult`).

- [ ] **Step 3: Implement `AppUpdateClient.kt`**

```kotlin
package com.m3n54.photosync.data.remote

import com.m3n54.photosync.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@Serializable
internal data class GitHubReleaseResponse(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubReleaseAsset> = emptyList()
)

@Serializable
internal data class GitHubReleaseAsset(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
    @SerialName("content_type") val contentType: String = ""
)

data class AppUpdateInfo(
    val versionTag: String,
    val releaseName: String,
    val changelog: String,
    val htmlUrl: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

sealed interface UpdateCheckResult {
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult
}

object UpdateVersionComparator {
    private val coreVersionRegex = Regex("""^[vV]?(\d+(?:\.\d+)*)(?:-.*)?$""")

    fun isNewer(remoteTag: String, currentVersionName: String): Boolean {
        val remoteParts = parseCoreSegments(remoteTag.trim()) ?: return false
        val currentParts = parseCoreSegments(currentVersionName.trim()) ?: return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseCoreSegments(raw: String): List<Int>? {
        val match = coreVersionRegex.matchEntire(raw) ?: return null
        val core = match.groupValues[1]
        return core.split('.').mapNotNull { it.toIntOrNull() }
            .takeIf { it.isNotEmpty() && it.size == core.split('.').size }
    }
}

class AppUpdateClient(
    private val httpClient: OkHttpClient,
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allowHttpForTest: Boolean = false
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val checkClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(CHECK_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    suspend fun checkLatestRelease(): UpdateCheckResult = withContext(ioDispatcher) {
        val request = Request.Builder()
            .url(latestReleaseUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PersonalPhotosSync/$currentVersionName")
            .get()
            .build()

        val release = checkClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Gagal memeriksa update (HTTP ${response.code})")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IOException("Respons rilis GitHub kosong")
            }
            try {
                json.decodeFromString(GitHubReleaseResponse.serializer(), body)
            } catch (err: Exception) {
                throw IOException("Format metadata rilis tidak valid", err)
            }
        }

        if (release.draft || release.prerelease) {
            return@withContext UpdateCheckResult.UpToDate(currentVersionName)
        }

        if (!UpdateVersionComparator.isNewer(release.tagName, currentVersionName)) {
            return@withContext UpdateCheckResult.UpToDate(currentVersionName)
        }

        val apkAsset = release.assets.firstOrNull { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) ||
                asset.contentType.equals(APK_MIME_TYPE, ignoreCase = true)
        } ?: throw IOException("Rilis ${release.tagName} belum menyertakan file APK")

        if (!isAllowedDownloadUrl(apkAsset.browserDownloadUrl, allowHttpForTest)) {
            throw IOException("URL unduhan APK bukan dari host GitHub tepercaya")
        }

        if (apkAsset.size > MAX_APK_BYTES) {
            throw IOException("Ukuran APK melebihi batas aman (200 MB)")
        }

        UpdateCheckResult.UpdateAvailable(
            AppUpdateInfo(
                versionTag = release.tagName,
                releaseName = release.name.ifBlank { release.tagName },
                changelog = release.body.trim(),
                htmlUrl = release.htmlUrl,
                apkName = apkAsset.name,
                apkDownloadUrl = apkAsset.browserDownloadUrl,
                apkSizeBytes = apkAsset.size
            )
        )
    }

    suspend fun downloadApk(
        info: AppUpdateInfo,
        destinationFile: File,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(ioDispatcher) {
        if (!isAllowedDownloadUrl(info.apkDownloadUrl, allowHttpForTest)) {
            throw IOException("URL unduhan APK bukan dari host GitHub tepercaya")
        }
        if (info.apkSizeBytes > MAX_APK_BYTES) {
            throw IOException("Ukuran APK melebihi batas aman (200 MB)")
        }

        val parentDir = destinationFile.parentFile
            ?: throw IOException("Direktori cache update tidak valid")
        parentDir.mkdirs()

        val tempFile = File(parentDir, "${destinationFile.name}.part")
        if (tempFile.exists()) tempFile.delete()
        if (destinationFile.exists()) destinationFile.delete()

        val request = Request.Builder()
            .url(info.apkDownloadUrl)
            .header("User-Agent", "PersonalPhotosSync/$currentVersionName")
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val finalUrl = response.request.url.toString()
                if (!isAllowedDownloadUrl(finalUrl, allowHttpForTest)) {
                    throw IOException("Redirect unduhan APK menuju host tidak tepercaya")
                }
                if (!response.isSuccessful) {
                    throw IOException("Gagal mengunduh APK (HTTP ${response.code})")
                }
                val body = response.body ?: throw IOException("File APK kosong")
                val expectedBytes = when {
                    info.apkSizeBytes > 0L -> info.apkSizeBytes
                    body.contentLength() > 0L -> body.contentLength()
                    else -> -1L
                }
                if (expectedBytes > MAX_APK_BYTES) {
                    throw IOException("Ukuran APK melebihi batas aman (200 MB)")
                }

                var downloadedBytes = 0L
                var lastReportedPct = -1
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            downloadedBytes += read
                            if (downloadedBytes > MAX_APK_BYTES) {
                                throw IOException("Ukuran APK melebihi batas aman (200 MB)")
                            }
                            output.write(buffer, 0, read)
                            if (expectedBytes > 0L) {
                                val pct = ((downloadedBytes * 100L) / expectedBytes)
                                    .coerceIn(0L, 100L)
                                    .toInt()
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (downloadedBytes <= 0L) {
                    throw IOException("File APK yang diunduh kosong")
                }
                if (info.apkSizeBytes > 0L && downloadedBytes != info.apkSizeBytes) {
                    throw IOException("Ukuran APK tidak sesuai (${downloadedBytes}/${info.apkSizeBytes} byte)")
                }
                if (!hasZipMagicHeader(tempFile)) {
                    throw IOException("File yang diunduh bukan APK valid")
                }
                if (!tempFile.renameTo(destinationFile)) {
                    tempFile.copyTo(destinationFile, overwrite = true)
                    tempFile.delete()
                }
                if (lastReportedPct < 100) onProgress(100)
                destinationFile
            }
        } catch (err: Exception) {
            tempFile.delete()
            destinationFile.delete()
            throw err
        }
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        if (file.length() < 4L) return false
        val header = ByteArray(4)
        val read = FileInputStream(file).use { it.read(header) }
        return read == 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }

    companion object {
        const val DEFAULT_LATEST_RELEASE_URL =
            "https://api.github.com/repos/m3n54/photo-sync/releases/latest"
        const val MAX_APK_BYTES = 200L * 1024L * 1024L
        private const val CHECK_CALL_TIMEOUT_SECONDS = 15L
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        private val ALLOWED_GITHUB_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        fun isAllowedDownloadUrl(url: String, allowHttpForTest: Boolean = false): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (allowHttpForTest) {
                return parsed.scheme == "https" || parsed.scheme == "http"
            }
            return parsed.scheme == "https" && parsed.host.lowercase() in ALLOWED_GITHUB_HOSTS
        }
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.remote.AppUpdateClientTest"`
Expected: PASS (all 8 tests green).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/remote/AppUpdateClient.kt app/src/test/java/com/m3n54/photosync/data/remote/AppUpdateClientTest.kt
git commit -m "feat: add GitHub Releases update checker and APK downloader"
```

---

### Task 2: Add `ApkInstallerHelper`, `FileProvider`, and `REQUEST_INSTALL_PACKAGES`

**Files:**
- Create: `app/src/main/res/xml/file_paths.xml`
- Create: `app/src/main/java/com/m3n54/photosync/data/update/ApkInstallerHelper.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Test: `app/src/test/java/com/m3n54/photosync/data/update/ApkInstallerHelperTest.kt`

**Interfaces:**
- Produces:
  - `object ApkInstallerHelper`:
    - `const val UPDATES_DIR_NAME = "updates"`
    - `const val UPDATE_APK_NAME = "update.apk"`
    - `fun targetApkFile(context: Context): File`
    - `fun clearUpdateCache(context: Context)`
    - `fun canRequestPackageInstalls(context: Context): Boolean`
    - `fun createUnknownSourcesSettingsIntent(context: Context): Intent`
    - `fun createInstallIntent(context: Context, apkFile: File): Intent`

- [ ] **Step 1: Create `app/src/main/res/xml/file_paths.xml`**

```xml
<?xml version="1.0" encoding="utf-8"?>
<paths>
    <cache-path
        name="apk_updates"
        path="updates/" />
</paths>
```

- [ ] **Step 2: Update `app/src/main/AndroidManifest.xml`**

Add `REQUEST_INSTALL_PACKAGES` right after `POST_NOTIFICATIONS`:

```xml
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
```

Inside `<application ...>`, add the `FileProvider` right before `</application>`:

```xml
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.fileprovider"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
```

- [ ] **Step 3: Write the failing test in `ApkInstallerHelperTest.kt`**

```kotlin
package com.m3n54.photosync.data.update

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ApkInstallerHelperTest {

    @Test
    fun targetApkFileLivesInsideScopedUpdatesCacheDir() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val target = ApkInstallerHelper.targetApkFile(context)
        assertEquals("update.apk", target.name)
        assertEquals("updates", target.parentFile?.name)
        assertEquals(context.cacheDir.canonicalPath, target.parentFile?.parentFile?.canonicalPath)
    }

    @Test
    fun clearUpdateCacheDeletesStaleFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val target = ApkInstallerHelper.targetApkFile(context)
        target.parentFile?.mkdirs()
        target.writeText("old")
        val part = File(target.parentFile, "update.apk.part").apply { writeText("partial") }

        ApkInstallerHelper.clearUpdateCache(context)

        assertFalse(target.exists())
        assertFalse(part.exists())
    }

    @Test
    fun createUnknownSourcesSettingsIntentTargetsCurrentPackage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = ApkInstallerHelper.createUnknownSourcesSettingsIntent(context)
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.action)
        assertEquals("package:${context.packageName}", intent.dataString)
    }

    @Test
    fun createInstallIntentSetsApkMimeAndReadPermissionFlags() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = ApkInstallerHelper.targetApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))

        val intent = ApkInstallerHelper.createInstallIntent(context, apk)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("content", intent.data?.scheme)
        assertEquals("${context.packageName}.fileprovider", intent.data?.authority)
    }
}
```

- [ ] **Step 4: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.update.ApkInstallerHelperTest"`
Expected: FAIL with unresolved reference `ApkInstallerHelper`.

- [ ] **Step 5: Implement `ApkInstallerHelper.kt`**

```kotlin
package com.m3n54.photosync.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

object ApkInstallerHelper {
    const val UPDATES_DIR_NAME = "updates"
    const val UPDATE_APK_NAME = "update.apk"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    fun targetApkFile(context: Context): File {
        return File(File(context.cacheDir, UPDATES_DIR_NAME), UPDATE_APK_NAME)
    }

    fun clearUpdateCache(context: Context) {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { it.delete() }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
```

- [ ] **Step 6: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.update.ApkInstallerHelperTest"`
Expected: PASS (4/4 tests green).

- [ ] **Step 7: Commit**

```bash
git add app/src/main/res/xml/file_paths.xml app/src/main/AndroidManifest.xml app/src/main/java/com/m3n54/photosync/data/update/ApkInstallerHelper.kt app/src/test/java/com/m3n54/photosync/data/update/ApkInstallerHelperTest.kt
git commit -m "feat: add FileProvider and ApkInstallerHelper for in-app updates"
```

---

### Task 3: Add Update State & Actions to `SettingsViewModel` and `AppContainer`

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsViewModel.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/di/AppContainer.kt`
- Test: `app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt`

**Interfaces:**
- Consumes: `AppUpdateClient`, `AppUpdateInfo`, `UpdateCheckResult`, `ApkInstallerHelper.targetApkFile`, `BuildConfig.VERSION_NAME`
- Produces:
  - `sealed interface AppUpdateState`:
    - `data object Idle : AppUpdateState`
    - `data object Checking : AppUpdateState`
    - `data class UpToDate(val currentVersion: String) : AppUpdateState`
    - `data class Available(val info: AppUpdateInfo) : AppUpdateState`
    - `data class Downloading(val info: AppUpdateInfo, val progressPercent: Int) : AppUpdateState`
    - `data class ReadyToInstall(val info: AppUpdateInfo, val apkFile: File) : AppUpdateState`
    - `data class Error(val message: String) : AppUpdateState`
  - `SettingsUiState.currentVersionName: String = BuildConfig.VERSION_NAME`
  - `SettingsUiState.updateState: AppUpdateState = AppUpdateState.Idle`
  - `SettingsViewModel` constructor param `appUpdateClient: AppUpdateClient? = null` (backward compatible with existing tests)
  - `SettingsViewModel.checkForUpdates()`
  - `SettingsViewModel.downloadUpdate()`
  - `SettingsViewModel.dismissUpdateDialog()`
  - `SettingsViewModel.notifyInstallPermissionNeeded()`
  - `SettingsViewModel.notifyInstallError(message: String)`

- [ ] **Step 1: Write the failing tests in `SettingsViewModelTest.kt`**

Add imports:

```kotlin
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.update.ApkInstallerHelper
import okio.Buffer
```

Add two unit tests inside `SettingsViewModelTest`:

```kotlin
    @Test
    fun checkForUpdatesReportsAvailableDownloadsAndTransitionsToReadyToInstall() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(512) { 1 }
            val apkUrl = server.url("/download/photo-sync.apk").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "tag_name": "v9.0.0",
                          "name": "Photo Sync v9.0.0",
                          "body": "Perbaikan performa",
                          "html_url": "https://github.com/m3n54/photo-sync/releases/tag/v9.0.0",
                          "draft": false,
                          "prerelease": false,
                          "assets": [
                            {
                              "name": "photo-sync.apk",
                              "browser_download_url": "$apkUrl",
                              "size": ${apkBytes.size},
                              "content_type": "application/vnd.android.package-archive"
                            }
                          ]
                        }
                        """.trimIndent()
                    )
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(apkBytes))
            )

            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                allowHttpForTest = true
            )
            val store = EncryptedAuthStore(app, usePlainFallbackForTest = true)
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            val available = vm.uiState.value.updateState
            assertTrue(available is AppUpdateState.Available)
            assertEquals("v9.0.0", (available as AppUpdateState.Available).info.versionTag)

            vm.downloadUpdate()
            val ready = vm.uiState.value.updateState
            assertTrue(ready is AppUpdateState.ReadyToInstall)
            val readyFile = (ready as AppUpdateState.ReadyToInstall).apkFile
            assertEquals(ApkInstallerHelper.targetApkFile(app).canonicalPath, readyFile.canonicalPath)
            assertTrue(readyFile.exists())

            vm.dismissUpdateDialog()
            assertEquals(AppUpdateState.Idle, vm.uiState.value.updateState)
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun checkForUpdatesHandlesNetworkErrorCleanly() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503))
            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                allowHttpForTest = true
            )
            val store = EncryptedAuthStore(app, usePlainFallbackForTest = true)
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            assertTrue(vm.uiState.value.updateState is AppUpdateState.Error)
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.settings.SettingsViewModelTest"`
Expected: FAIL with unresolved references (`AppUpdateState`, `appUpdateClient`, `checkForUpdates`, `downloadUpdate`, `dismissUpdateDialog`).

- [ ] **Step 3: Implement `AppUpdateState` and actions in `SettingsViewModel.kt`**

Add imports:

```kotlin
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.remote.AppUpdateInfo
import com.m3n54.photosync.data.remote.UpdateCheckResult
import com.m3n54.photosync.data.update.ApkInstallerHelper
import java.io.File
```

Add `AppUpdateState` and extend `SettingsUiState`:

```kotlin
sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String) : AppUpdateState
    data class Available(val info: AppUpdateInfo) : AppUpdateState
    data class Downloading(val info: AppUpdateInfo, val progressPercent: Int) : AppUpdateState
    data class ReadyToInstall(val info: AppUpdateInfo, val apkFile: File) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val isClientIdValid: Boolean = OAuthClientIdValidator.isValid(BuildConfig.GOOGLE_CLIENT_ID),
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val resolvedBrowserName: String? = null,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null,
    val currentVersionName: String = BuildConfig.VERSION_NAME,
    val updateState: AppUpdateState = AppUpdateState.Idle
)
```

Update `SettingsViewModel` constructor:

```kotlin
class SettingsViewModel(
    private val appContext: Context,
    private val authManager: GoogleAuthManager,
    private val authStore: EncryptedAuthStore,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val progressBus: BackupProgressBus,
    private val appUpdateClient: AppUpdateClient? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {
```

Add update actions right before `private companion object`:

```kotlin
    fun checkForUpdates() {
        val client = appUpdateClient ?: return
        val current = _uiState.value.updateState
        if (current is AppUpdateState.Checking || current is AppUpdateState.Downloading) return

        _uiState.update { it.copy(updateState = AppUpdateState.Checking, statusMessage = null) }
        viewModelScope.launch {
            runCatching { client.checkLatestRelease() }
                .onSuccess { result ->
                    _uiState.update {
                        when (result) {
                            is UpdateCheckResult.UpToDate -> it.copy(
                                updateState = AppUpdateState.UpToDate(result.currentVersion)
                            )
                            is UpdateCheckResult.UpdateAvailable -> it.copy(
                                updateState = AppUpdateState.Available(result.info)
                            )
                        }
                    }
                }
                .onFailure { err ->
                    val safeMsg = err.message?.take(140) ?: "Gagal memeriksa pembaruan."
                    _uiState.update { it.copy(updateState = AppUpdateState.Error(safeMsg)) }
                }
        }
    }

    fun downloadUpdate() {
        val client = appUpdateClient ?: return
        val available = _uiState.value.updateState as? AppUpdateState.Available ?: return
        val info = available.info

        _uiState.update { it.copy(updateState = AppUpdateState.Downloading(info, 0)) }
        viewModelScope.launch {
            val destination = ApkInstallerHelper.targetApkFile(appContext)
            runCatching {
                client.downloadApk(info, destination) { pct ->
                    _uiState.update { state ->
                        if (state.updateState is AppUpdateState.Downloading) {
                            state.copy(updateState = AppUpdateState.Downloading(info, pct))
                        } else {
                            state
                        }
                    }
                }
            }.onSuccess { apkFile ->
                _uiState.update { it.copy(updateState = AppUpdateState.ReadyToInstall(info, apkFile)) }
            }.onFailure { err ->
                val safeMsg = err.message?.take(140) ?: "Gagal mengunduh file APK."
                _uiState.update { it.copy(updateState = AppUpdateState.Error(safeMsg)) }
            }
        }
    }

    fun dismissUpdateDialog() {
        if (_uiState.value.updateState is AppUpdateState.Downloading) return
        _uiState.update { it.copy(updateState = AppUpdateState.Idle) }
    }

    fun notifyInstallPermissionNeeded() {
        _uiState.update {
            it.copy(
                statusMessage = "Aktifkan izin \"Izinkan dari sumber ini\", lalu tekan Install lagi."
            )
        }
    }

    fun notifyInstallError(message: String) {
        _uiState.update { it.copy(statusMessage = message.take(140)) }
    }
```

- [ ] **Step 4: Wire `appUpdateClient` in `AppContainer.kt`**

Add import `import com.m3n54.photosync.data.remote.AppUpdateClient`, add lazy property:

```kotlin
    val appUpdateClient: AppUpdateClient by lazy { AppUpdateClient(httpClient = httpClient) }
```

And pass `appUpdateClient = appUpdateClient` into `SettingsViewModel(...)`.

- [ ] **Step 5: Run tests to verify they pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.settings.SettingsViewModelTest"`
Expected: PASS (all tests green).

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/settings/SettingsViewModel.kt app/src/main/java/com/m3n54/photosync/di/AppContainer.kt app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt
git commit -m "feat: add in-app update state and actions to SettingsViewModel"
```

---

### Task 4: Add Update Card, Update Dialog, and Installer Wiring in `SettingsScreen` and `MainActivity`

**Files:**
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/MainActivity.kt`

**Interfaces:**
- Consumes: `SettingsUiState.currentVersionName`, `SettingsUiState.updateState`, `AppUpdateState`, `ApkInstallerHelper`
- Produces:
  - `SettingsScreen(..., onCheckForUpdates: () -> Unit = {}, onDownloadUpdate: () -> Unit = {}, onInstallUpdate: (File) -> Unit = {}, onDismissUpdateDialog: () -> Unit = {})`

- [ ] **Step 1: Add Indonesian strings to `app/src/main/res/values/strings.xml`**

Add right before `notif_channel_name`:

```xml
    <string name="settings_update_title">Versi &amp; Pembaruan</string>
    <string name="settings_update_current_version">Versi saat ini: v%1$s</string>
    <string name="settings_update_check_button">Cek Update</string>
    <string name="settings_update_checking">Memeriksa pembaruan...</string>
    <string name="settings_update_up_to_date">Aplikasi sudah versi terbaru (v%1$s).</string>
    <string name="settings_update_dialog_title">Update tersedia: %1$s</string>
    <string name="settings_update_size_label">Ukuran file: %1$s MB</string>
    <string name="settings_update_no_changelog">Tidak ada catatan rilis.</string>
    <string name="settings_update_downloading">Mengunduh APK... %1$d%%</string>
    <string name="settings_update_ready">Unduhan selesai. Siap dipasang.</string>
    <string name="settings_update_btn_download">Download &amp; Install</string>
    <string name="settings_update_btn_install">Install</string>
    <string name="settings_update_btn_later">Nanti</string>
    <string name="settings_update_install_error">Gagal membuka installer APK.</string>
```

- [ ] **Step 2: Add the "Versi & Pembaruan" card and update `AlertDialog` to `SettingsScreen.kt`**

Add imports:

```kotlin
import androidx.compose.material3.LinearProgressIndicator
import java.io.File
import java.util.Locale
```

Add optional callback parameters to `SettingsScreen`:

```kotlin
    onResetHistory: () -> Unit,
    onCheckForUpdates: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onInstallUpdate: (File) -> Unit = {},
    onDismissUpdateDialog: () -> Unit = {}
```

Add the update `Card` directly above the `Reset Riwayat Sync Lokal` button:

```kotlin
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_update_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_update_current_version, uiState.currentVersionName),
                        style = MaterialTheme.typography.bodySmall
                    )
                    when (val state = uiState.updateState) {
                        is AppUpdateState.UpToDate -> Text(
                            stringResource(R.string.settings_update_up_to_date, state.currentVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        is AppUpdateState.Error -> Text(
                            state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        else -> Unit
                    }
                    OutlinedButton(
                        onClick = onCheckForUpdates,
                        enabled = uiState.updateState !is AppUpdateState.Checking &&
                            uiState.updateState !is AppUpdateState.Downloading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (uiState.updateState is AppUpdateState.Checking) {
                                stringResource(R.string.settings_update_checking)
                            } else {
                                stringResource(R.string.settings_update_check_button)
                            }
                        )
                    }
                }
            }
```

At the end of `SettingsScreen`, render the update dialog when state is `Available`, `Downloading`, or `ReadyToInstall`:

```kotlin
    val activeUpdateState = uiState.updateState
    if (
        activeUpdateState is AppUpdateState.Available ||
        activeUpdateState is AppUpdateState.Downloading ||
        activeUpdateState is AppUpdateState.ReadyToInstall
    ) {
        val info = when (activeUpdateState) {
            is AppUpdateState.Available -> activeUpdateState.info
            is AppUpdateState.Downloading -> activeUpdateState.info
            is AppUpdateState.ReadyToInstall -> activeUpdateState.info
            else -> return
        }
        val sizeMb = if (info.apkSizeBytes > 0L) {
            String.format(Locale.US, "%.1f", info.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "?"
        }

        AlertDialog(
            onDismissRequest = {
                if (activeUpdateState !is AppUpdateState.Downloading) onDismissUpdateDialog()
            },
            title = { Text(stringResource(R.string.settings_update_dialog_title, info.versionTag)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.settings_update_size_label, sizeMb),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        info.changelog.ifBlank { stringResource(R.string.settings_update_no_changelog) },
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (activeUpdateState is AppUpdateState.Downloading) {
                        Text(
                            stringResource(R.string.settings_update_downloading, activeUpdateState.progressPercent),
                            style = MaterialTheme.typography.bodySmall
                        )
                        LinearProgressIndicator(
                            progress = { activeUpdateState.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (activeUpdateState is AppUpdateState.ReadyToInstall) {
                        Text(
                            stringResource(R.string.settings_update_ready),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            },
            confirmButton = {
                when (activeUpdateState) {
                    is AppUpdateState.Available -> Button(onClick = onDownloadUpdate) {
                        Text(stringResource(R.string.settings_update_btn_download))
                    }
                    is AppUpdateState.ReadyToInstall -> Button(
                        onClick = { onInstallUpdate(activeUpdateState.apkFile) }
                    ) {
                        Text(stringResource(R.string.settings_update_btn_install))
                    }
                    is AppUpdateState.Downloading -> Unit
                    else -> Unit
                }
            },
            dismissButton = {
                if (activeUpdateState !is AppUpdateState.Downloading) {
                    TextButton(onClick = onDismissUpdateDialog) {
                        Text(stringResource(R.string.settings_update_btn_later))
                    }
                }
            }
        )
    }
```

- [ ] **Step 3: Wire update callbacks and `REQUEST_INSTALL_PACKAGES` flow in `MainActivity.kt`**

Add import `import com.m3n54.photosync.data.update.ApkInstallerHelper`.

Inside `composable<SettingsRoute>`, wire the new callbacks on `SettingsScreen(...)`:

```kotlin
                            onResetHistory = settingsVm::resetSyncHistory,
                            onCheckForUpdates = settingsVm::checkForUpdates,
                            onDownloadUpdate = settingsVm::downloadUpdate,
                            onInstallUpdate = { apkFile ->
                                if (!ApkInstallerHelper.canRequestPackageInstalls(this@MainActivity)) {
                                    settingsVm.notifyInstallPermissionNeeded()
                                    runCatching {
                                        startActivity(ApkInstallerHelper.createUnknownSourcesSettingsIntent(this@MainActivity))
                                    }.onFailure {
                                        settingsVm.notifyInstallError(getString(R.string.settings_update_install_error))
                                    }
                                } else {
                                    runCatching {
                                        startActivity(ApkInstallerHelper.createInstallIntent(this@MainActivity, apkFile))
                                    }.onFailure {
                                        settingsVm.notifyInstallError(getString(R.string.settings_update_install_error))
                                    }
                                }
                            },
                            onDismissUpdateDialog = settingsVm::dismissUpdateDialog
```

- [ ] **Step 4: Run full unit test suite and assemble debug APK**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
Expected: `BUILD SUCCESSFUL` with all tests passing.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/res/values/strings.xml app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt app/src/main/java/com/m3n54/photosync/MainActivity.kt
git commit -m "feat: add update check card and install dialog in Settings"
```

---

### Task 5: Configure Optional Release Signing/Versioning and GitHub Actions Release Workflow

**Files:**
- Modify: `app/build.gradle.kts`
- Create: `.github/workflows/release.yml`

**Interfaces:**
- Consumes: Gradle properties/env vars (`VERSION_CODE`, `VERSION_NAME`, `RELEASE_KEYSTORE_PATH`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`) and GitHub Secrets (`GOOGLE_CLIENT_ID`, `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`).
- Produces: Signed release APK `photo-sync-vX.Y.Z.apk` attached to the matching GitHub Release on `vX.Y.Z` tag pushes.

- [ ] **Step 1: Update `app/build.gradle.kts` for optional version overrides and release signing**

Replace the `googleClientId` block and `defaultConfig` / `buildTypes` versioning & signing sections with:

```kotlin
val googleClientId = (
    localProps.getProperty("GOOGLE_CLIENT_ID")?.takeIf { it.isNotBlank() }
        ?: System.getenv("GOOGLE_CLIENT_ID")
        ?: ""
    ).trim()

val releaseVersionName = (findProperty("versionName") as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0.0"
val releaseVersionCode = (findProperty("versionCode") as String?)?.trim()?.toIntOrNull() ?: 1

val releaseKeystorePath = (
    localProps.getProperty("RELEASE_KEYSTORE_PATH")
        ?: System.getenv("RELEASE_KEYSTORE_PATH")
        ?: ""
    ).trim()
val releaseKeystorePassword = (
    localProps.getProperty("RELEASE_KEYSTORE_PASSWORD")
        ?: System.getenv("RELEASE_KEYSTORE_PASSWORD")
        ?: ""
    )
val releaseKeyAlias = (
    localProps.getProperty("RELEASE_KEY_ALIAS")
        ?: System.getenv("RELEASE_KEY_ALIAS")
        ?: ""
    )
val releaseKeyPassword = (
    localProps.getProperty("RELEASE_KEY_PASSWORD")
        ?: System.getenv("RELEASE_KEY_PASSWORD")
        ?: ""
    )
val hasReleaseSigning = releaseKeystorePath.isNotEmpty() &&
    file(releaseKeystorePath).exists() &&
    releaseKeystorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()
```

Inside `android { ... }`:
- In `defaultConfig`:
  ```kotlin
        versionCode = releaseVersionCode
        versionName = releaseVersionName
  ```
- Add `signingConfigs` block (only applied when `hasReleaseSigning` is true, so local unsigned dev builds never break):
  ```kotlin
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
  ```
- In `buildTypes.release`:
  ```kotlin
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
  ```

- [ ] **Step 2: Create `.github/workflows/release.yml`**

```yaml
name: Build & Publish Android Release

on:
  push:
    tags:
      - "v*.*.*"

permissions:
  contents: write

jobs:
  release:
    runs-on: ubuntu-latest

    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Validate tag format and derive version
        id: version
        shell: bash
        run: |
          TAG="${GITHUB_REF_NAME}"
          if [[ ! "$TAG" =~ ^v([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
            echo "Invalid tag format: $TAG (expected vMAJOR.MINOR.PATCH)" >&2
            exit 1
          fi
          MAJOR="${BASH_REMATCH[1]}"
          MINOR="${BASH_REMATCH[2]}"
          PATCH="${BASH_REMATCH[3]}"
          if (( MINOR >= 100 || PATCH >= 100 )); then
            echo "MINOR and PATCH must be < 100 for deterministic versionCode formula" >&2
            exit 1
          fi
          VERSION_NAME="${MAJOR}.${MINOR}.${PATCH}"
          VERSION_CODE=$(( MAJOR * 10000 + MINOR * 100 + PATCH ))
          echo "tag=${TAG}" >> "$GITHUB_OUTPUT"
          echo "version_name=${VERSION_NAME}" >> "$GITHUB_OUTPUT"
          echo "version_code=${VERSION_CODE}" >> "$GITHUB_OUTPUT"

      - name: Validate required secrets
        shell: bash
        env:
          GOOGLE_CLIENT_ID: ${{ secrets.GOOGLE_CLIENT_ID }}
          RELEASE_KEYSTORE_BASE64: ${{ secrets.RELEASE_KEYSTORE_BASE64 }}
          RELEASE_KEYSTORE_PASSWORD: ${{ secrets.RELEASE_KEYSTORE_PASSWORD }}
          RELEASE_KEY_ALIAS: ${{ secrets.RELEASE_KEY_ALIAS }}
          RELEASE_KEY_PASSWORD: ${{ secrets.RELEASE_KEY_PASSWORD }}
        run: |
          for name in GOOGLE_CLIENT_ID RELEASE_KEYSTORE_BASE64 RELEASE_KEYSTORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD; do
            if [[ -z "${!name}" ]]; then
              echo "Missing required GitHub secret: $name" >&2
              exit 1
            fi
          done

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"

      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@v4

      - name: Decode release keystore
        shell: bash
        env:
          RELEASE_KEYSTORE_BASE64: ${{ secrets.RELEASE_KEYSTORE_BASE64 }}
        run: |
          printf '%s' "$RELEASE_KEYSTORE_BASE64" | base64 --decode > "${RUNNER_TEMP}/release.jks"

      - name: Run unit tests
        run: ./gradlew :app:testDebugUnitTest --no-daemon

      - name: Build signed release APK
        env:
          GOOGLE_CLIENT_ID: ${{ secrets.GOOGLE_CLIENT_ID }}
          RELEASE_KEYSTORE_PATH: ${{ runner.temp }}/release.jks
          RELEASE_KEYSTORE_PASSWORD: ${{ secrets.RELEASE_KEYSTORE_PASSWORD }}
          RELEASE_KEY_ALIAS: ${{ secrets.RELEASE_KEY_ALIAS }}
          RELEASE_KEY_PASSWORD: ${{ secrets.RELEASE_KEY_PASSWORD }}
        run: |
          ./gradlew :app:assembleRelease \
            -PversionName="${{ steps.version.outputs.version_name }}" \
            -PversionCode="${{ steps.version.outputs.version_code }}" \
            --no-daemon

      - name: Prepare versioned APK artifact
        shell: bash
        run: |
          cp app/build/outputs/apk/release/app-release.apk "photo-sync-${{ steps.version.outputs.tag }}.apk"

      - name: Create GitHub Release and upload APK
        uses: softprops/action-gh-release@v2
        with:
          files: photo-sync-${{ steps.version.outputs.tag }}.apk
          generate_release_notes: true

      - name: Clean up decoded keystore
        if: always()
        shell: bash
        run: rm -f "${RUNNER_TEMP}/release.jks"
```

- [ ] **Step 3: Verify Gradle config locally**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
Expected: `BUILD SUCCESSFUL` with zero regressions (note: CI release APK will also need the 5 GitHub Secrets configured once in repository settings).

- [ ] **Step 4: Manual Setup Checklist (One-Time, Outside Code)**

1. Generate one persistent release keystore (`keytool -genkeypair -v -keystore release.jks -alias photosync -keyalg RSA -keysize 2048 -validity 10000`) and back it up safely.
2. Register the keystore's **SHA-1** fingerprint in Google Cloud Console for the Android OAuth client (`com.m3n54.photosync`).
3. Add these 5 GitHub Repository Secrets in `m3n54/photo-sync`:
   - `GOOGLE_CLIENT_ID`
   - `RELEASE_KEYSTORE_BASE64` (base64-encoded contents of `release.jks`)
   - `RELEASE_KEYSTORE_PASSWORD`
   - `RELEASE_KEY_ALIAS`
   - `RELEASE_KEY_PASSWORD`
4. Push a release tag (`git tag v1.0.1 && git push origin v1.0.1`) to publish the first auto-signed release APK.
5. On the phone, install `photo-sync-v1.0.1.apk` once (subsequent releases like `v1.0.2` update directly via **Pengaturan → Cek Update** without uninstalling).

- [ ] **Step 5: Commit**

```bash
git add app/build.gradle.kts .github/workflows/release.yml
git commit -m "ci: add release signing config and GitHub Actions release workflow"
```

---

## Self-Review Checklist

- **Spec coverage:** Public GitHub Releases checker (`Task 1`), `REQUEST_INSTALL_PACKAGES` + `FileProvider` APK installer (`Task 2`), `SettingsViewModel` state machine & DI (`Task 3`), "Cek Update" button + changelog/progress/install dialog in Indonesian (`Task 4`), release signing + GitHub Actions workflow on `v*` tag push (`Task 5`).
- **Security review:** Zero hardcoded secrets/tokens, HTTPS-only + GitHub host allowlist on both initial and final redirected URLs, size cap (`200 MB`) + exact size match + ZIP magic check before install, scoped `FileProvider` (`cacheDir/updates/` only), temp `.part` cleanup on error, fail-fast secret validation in CI, keystore cleanup with `if: always()`.
- **No placeholders:** Every file path, DTO, method signature, test case, XML resource, Compose UI block, Gradle snippet, and GitHub Actions YAML is complete.
- **Type consistency:** `AppUpdateInfo`, `UpdateCheckResult`, `AppUpdateState`, `ApkInstallerHelper`, `SettingsUiState.updateState`, `SettingsUiState.currentVersionName`, and all callback signatures match across Tasks 1–4.
