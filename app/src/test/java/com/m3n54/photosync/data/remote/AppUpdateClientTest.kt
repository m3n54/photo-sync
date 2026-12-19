package com.m3n54.photosync.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.TimeUnit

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
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com:8443/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://user:pass@github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://user@github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("not-a-url"))

        assertTrue(AppUpdateClient.isAllowedDownloadUrl("http://127.0.0.1:8080/app.apk", allowHttpForTest = true))
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("http://localhost:8080/app.apk", allowHttpForTest = true))
        assertTrue(AppUpdateClient.isAllowedDownloadUrl("http://[::1]:8080/app.apk", allowHttpForTest = true))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://evil.example.com/app.apk", allowHttpForTest = true))
    }

    @Test
    fun checkLatestReleaseParsesNewerReleaseAndApkAsset() = runTest {
        val apkUrl = server.url("/download/photo-sync-v1.1.0.apk").toString()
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

    @Test
    fun downloadApkRejectsRedirectToDisallowedHostWithoutFollowing() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://evil.example.com/bad.apk")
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
            apkSizeBytes = 100L
        )

        var threw: Throwable? = null
        try {
            client.downloadApk(info, dest)
        } catch (err: Throwable) {
            threw = err
        }
        assertTrue(threw is UpdateException)
        assertEquals(1, server.requestCount)
        assertFalse(dest.exists())
        assertFalse(File(dest.parentFile, "${dest.name}.part").exists())
    }

    @Test
    fun negativeApkSizeIsRejectedInCheckAndDownload() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v1.1.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": [
                        {
                          "name": "photo-sync.apk",
                          "browser_download_url": "https://github.com/m3n54/photo-sync/releases/download/v1.1.0/photo-sync.apk",
                          "size": -1,
                          "content_type": "application/vnd.android.package-archive"
                        }
                      ]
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

        var checkThrew: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            checkThrew = err
        }
        assertTrue(checkThrew is UpdateException)

        val dest = File(tempFolder.root, "updates/update.apk")
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            htmlUrl = "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = -1L
        )
        var downloadThrew: Throwable? = null
        try {
            client.downloadApk(info, dest)
        } catch (err: Throwable) {
            downloadThrew = err
        }
        assertTrue(downloadThrew is UpdateException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancellingDownloadApkThrowsCancellationAndDeletesPartFile() = runBlocking {
        val chunk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64 * 1024) { 1 }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(chunk))
                .throttleBody(1024L, 500L, TimeUnit.MILLISECONDS)
        )
        val dest = File(tempFolder.root, "updates/update.apk")
        val partFile = File(dest.parentFile, "${dest.name}.part")
        val firstProgress = CompletableDeferred<Unit>()
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            ioDispatcher = Dispatchers.IO,
            allowHttpForTest = true
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            htmlUrl = "https://github.com/m3n54/photo-sync/releases/tag/v1.1.0",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = chunk.size.toLong()
        )

        var caught: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                client.downloadApk(info, dest) {
                    firstProgress.complete(Unit)
                }
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        firstProgress.await()
        assertTrue(partFile.exists())
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
        assertFalse(partFile.exists())
        assertFalse(dest.exists())
    }
}
