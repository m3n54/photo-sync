package com.m3n54.photosync.data.remote

import com.m3n54.photosync.LoopbackUpdateUrlPolicy
import com.m3n54.photosync.sha256Hex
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
import org.junit.Assert.assertNull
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

        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com/other/repo/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://api.github.com/repos/other/repo/releases/latest"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://api.github.com/repos/m3n54/photo-sync/releases-evil/latest"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com/m3n54/photo-sync/releases/download/%2e%2e/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com/m3n54/photo-sync/releases//download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://objects.githubusercontent.com/some/path/app.apk", allowCdnHosts = false))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("http://github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("http://127.0.0.1:8080/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com.evil.example/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://github.com:8443/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://user:pass@github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("https://user@github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk"))
        assertFalse(AppUpdateClient.isAllowedDownloadUrl("not-a-url"))
    }

    @Test
    fun checkLatestReleaseParsesNewerReleaseAndApkAndSha256Assets() = runTest {
        val apkUrl = server.url("/download/photo-sync-v1.1.0.apk").toString()
        val shaUrl = server.url("/download/photo-sync-v1.1.0.apk.sha256").toString()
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
                          "name": "photo-sync-v1.1.0.apk.sha256",
                          "browser_download_url": "$shaUrl",
                          "size": 88,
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
            urlPolicy = LoopbackUpdateUrlPolicy
        )

        val result = client.checkLatestRelease()
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertEquals("v1.1.0", info.versionTag)
        assertEquals("Photo Sync v1.1.0", info.releaseName)
        assertEquals("photo-sync-v1.1.0.apk", info.apkName)
        assertEquals(apkUrl, info.apkDownloadUrl)
        assertEquals(shaUrl, info.sha256DownloadUrl)
        assertEquals(123456L, info.apkSizeBytes)
        assertTrue(info.changelog.contains("Configurable grid size"))
    }

    @Test
    fun checkLatestReleaseRejectsReleaseWithoutSha256Asset() = runTest {
        val apkUrl = server.url("/download/photo-sync-v1.1.0.apk").toString()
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
                          "name": "photo-sync-v1.1.0.apk",
                          "browser_download_url": "$apkUrl",
                          "size": 1024,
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
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("SHA-256"))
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
            urlPolicy = LoopbackUpdateUrlPolicy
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
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        assertEquals(UpdateCheckResult.NoReleasePublished("1.0.0"), client.checkLatestRelease())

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
    fun checkLatestReleaseRejectsMetadataRedirectToCdnHost() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://objects.githubusercontent.com/evil/release.json")
        )
        val strictPolicy = UpdateUrlPolicy { url, allowCdnHosts ->
            if (url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")) true
            else GitHubReleaseUrlPolicy.isAllowed(url, allowCdnHosts)
        }
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = strictPolicy
        )
        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun downloadApkValidatesSha256ZipMagicReportsProgressAndWritesAtomically() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(2044) { (it % 127).toByte() }
        val expectedSha = sha256Hex(fakeApk)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedSha  app.apk\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeApk)))

        val apkUrl = server.url("/download/app.apk").toString()
        val shaUrl = server.url("/download/app.apk.sha256").toString()
        val dest = File(tempFolder.root, "updates/update.apk")
        val progressSteps = mutableListOf<Int>()

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "notes",
            apkName = "app.apk",
            apkDownloadUrl = apkUrl,
            apkSizeBytes = fakeApk.size.toLong(),
            sha256DownloadUrl = shaUrl
        )

        val downloaded = client.downloadApk(
            info = info,
            destinationFile = dest,
            verifyDownloadedApk = {}
        ) { pct -> progressSteps.add(pct) }
        assertTrue(downloaded.exists())
        assertEquals(fakeApk.size.toLong(), downloaded.length())
        assertFalse(File(dest.parentFile, "${dest.name}.part").exists())
        assertTrue(progressSteps.last() == 100)
    }

    @Test
    fun downloadApkRejectsSha256MismatchAndCleansUpTempFile() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(256) { 3 }
        val wrongSha = "0".repeat(64)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$wrongSha  app.apk\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeApk)))

        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = fakeApk.size.toLong(),
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )
        var thrown: Throwable? = null
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("SHA-256"))
        assertFalse(dest.exists())
        assertFalse(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
    }

    @Test
    fun downloadApkRejectsWhenVerifyDownloadedApkThrowsSecurityException() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(256) { 4 }
        val expectedSha = sha256Hex(fakeApk)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedSha  app.apk\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeApk)))

        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = fakeApk.size.toLong(),
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )
        var thrown: Throwable? = null
        try {
            client.downloadApk(
                info = info,
                destinationFile = dest,
                verifyDownloadedApk = { throw SecurityException("Sertifikat tidak cocok") }
            )
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("Sertifikat tidak cocok"))
        assertFalse(dest.exists())
        assertFalse(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
    }

    @Test
    fun downloadApkRejectsInvalidMagicAndCleansUpTempFile() = runTest {
        val badBytes = "not-an-apk-html-error".toByteArray()
        val sha = sha256Hex(badBytes)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$sha  app.apk\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(badBytes)))
        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = badBytes.size.toLong(),
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )

        var threw = false
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(dest.exists())
        assertFalse(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
    }

    @Test
    fun downloadApkRejectsDisallowedHostBeforeRequest() = runTest {
        val dest = File(tempFolder.root, "updates/update.apk")
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = "https://api.github.com/repos/m3n54/photo-sync/releases/latest",
            currentVersionName = "1.0.0"
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = "https://evil.example.com/app.apk",
            apkSizeBytes = 100L,
            sha256DownloadUrl = "https://github.com/m3n54/photo-sync/releases/download/v1.1.0/app.apk.sha256"
        )

        var threw = false
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun downloadApkRejectsRedirectToDisallowedHostWithoutFollowing() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("${"a".repeat(64)}  app.apk\n"))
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
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = 100L,
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )

        var threw: Throwable? = null
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (err: Throwable) {
            threw = err
        }
        assertTrue(threw is UpdateException)
        assertEquals(2, server.requestCount)
        assertFalse(dest.exists())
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
                          "browser_download_url": "${server.url("/download/photo-sync.apk")}",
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
            urlPolicy = LoopbackUpdateUrlPolicy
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
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = -1L,
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )
        var downloadThrew: Throwable? = null
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (err: Throwable) {
            downloadThrew = err
        }
        assertTrue(downloadThrew is UpdateException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancellingDownloadApkThrowsCancellationAndDeletesPartFile() = runBlocking {
        val chunk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64 * 1024) { 1 }
        val sha = sha256Hex(chunk)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$sha  app.apk\n"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(chunk))
                .throttleBody(1024L, 500L, TimeUnit.MILLISECONDS)
        )
        val dest = File(tempFolder.root, "updates/update.apk")
        val firstProgress = CompletableDeferred<Unit>()
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            ioDispatcher = Dispatchers.IO,
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = chunk.size.toLong(),
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )

        var caught: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                client.downloadApk(info, dest, verifyDownloadedApk = {}) {
                    firstProgress.complete(Unit)
                }
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        firstProgress.await()
        assertTrue(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
        assertFalse(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
        assertFalse(dest.exists())
    }

    @Test
    fun checkLatestReleaseReturnsNoReleasePublishedOn404WhenReleasesListEmpty() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )

        val result = client.checkLatestRelease()
        assertEquals(UpdateCheckResult.NoReleasePublished("1.0.0"), result)
        assertEquals(2, server.requestCount)
        assertEquals("/repos/m3n54/photo-sync/releases/latest", server.takeRequest().path)
        assertEquals("/repos/m3n54/photo-sync/releases?per_page=30", server.takeRequest().path)
    }

    @Test
    fun checkLatestReleaseThrowsClearErrorWhenBothLatestAndListReturn404() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )

        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("tidak ditemukan atau bersifat privat"))
    }

    @Test
    fun checkLatestReleaseReportsRateLimitOn429() = runTest {
        server.enqueue(MockResponse().setResponseCode(429))

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )

        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("Batas permintaan GitHub"))
    }

    @Test
    fun zeroApkSizeIsRejectedInCheckAndDownload() = runTest {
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
                          "browser_download_url": "${server.url("/download/photo-sync.apk")}",
                          "size": 0,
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
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        var checkThrew = false
        try {
            client.checkLatestRelease()
        } catch (_: UpdateException) {
            checkThrew = true
        }
        assertTrue(checkThrew)

        val dest = File(tempFolder.root, "updates/update.apk")
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = 0L,
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )
        var downloadThrew = false
        try {
            client.downloadApk(info, dest, verifyDownloadedApk = {})
        } catch (_: UpdateException) {
            downloadThrew = true
        }
        assertTrue(downloadThrew)
    }

    @Test
    fun checkLatestReleaseFallbackSkipsDraftsAndFindsPublishedRelease() = runTest {
        val apkUrl = server.url("/download/photo-sync-v1.2.0.apk").toString()
        val shaUrl = server.url("/download/photo-sync-v1.2.0.apk.sha256").toString()
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    [
                      {"tag_name": "v2.0.0-draft", "draft": true, "prerelease": false, "assets": []},
                      {
                        "tag_name": "v1.2.0",
                        "draft": false,
                        "prerelease": false,
                        "assets": [
                          {"name": "photo-sync-v1.2.0.apk.sha256", "browser_download_url": "$shaUrl", "size": 90, "content_type": "application/vnd.android.package-archive"},
                          {"name": "photo-sync-v1.2.0.apk", "browser_download_url": "$apkUrl", "size": 1024, "content_type": "application/vnd.android.package-archive"}
                        ]
                      }
                    ]
                    """.trimIndent()
                )
        )

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )

        val result = client.checkLatestRelease()
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertEquals("v1.2.0", info.versionTag)
        assertEquals("photo-sync-v1.2.0.apk", info.apkName)
        assertEquals(shaUrl, info.sha256DownloadUrl)
        assertEquals(1024L, info.apkSizeBytes)
    }

    @Test
    fun checkLatestReleaseReportsRateLimitOn403WithZeroRemaining() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("X-RateLimit-Remaining", "0")
        )
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("Batas permintaan GitHub"))
    }

    @Test
    fun checkLatestReleaseRejectsOversizedMetadataBody() = runTest {
        val hugeBody = "x".repeat(1024 * 1024 + 64)
        server.enqueue(MockResponse().setResponseCode(200).setBody(hugeBody))
        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        var thrown: Throwable? = null
        try {
            client.checkLatestRelease()
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown is UpdateException)
        assertTrue(thrown!!.message!!.contains("terlalu besar"))
    }

    @Test
    fun downloadApkPreservesExistingDestinationWhenSuperseded() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(256) { 1 }
        val sha = sha256Hex(fakeApk)
        server.enqueue(MockResponse().setResponseCode(200).setBody("$sha  app.apk\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeApk)))
        val dest = File(tempFolder.root, "updates/update.apk")
        dest.parentFile?.mkdirs()
        dest.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x09))

        val client = AppUpdateClient(
            httpClient = OkHttpClient(),
            latestReleaseUrl = server.url("/latest").toString(),
            currentVersionName = "1.0.0",
            urlPolicy = LoopbackUpdateUrlPolicy
        )
        val info = AppUpdateInfo(
            versionTag = "v1.1.0",
            releaseName = "v1.1.0",
            changelog = "",
            apkName = "app.apk",
            apkDownloadUrl = server.url("/download/app.apk").toString(),
            apkSizeBytes = fakeApk.size.toLong(),
            sha256DownloadUrl = server.url("/download/app.apk.sha256").toString()
        )
        var cancelled = false
        try {
            client.downloadApk(info, dest, isStillCurrent = { false }, verifyDownloadedApk = {})
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(5L, dest.length())
        assertFalse(dest.parentFile?.listFiles()?.any { it.name.endsWith(".part") } == true)
    }

    @Test
    fun parseSha256DigestBindsToExpectedFilenameInMultiLineChecksumFile() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val multiLine = """
            $shaA  other-release.apk
            $shaB  *./photo-sync-v1.2.0.apk
        """.trimIndent()

        assertEquals(
            shaB,
            AppUpdateClient.parseSha256Digest(multiLine, expectedFileName = "photo-sync-v1.2.0.apk")
        )
        assertNull(
            AppUpdateClient.parseSha256Digest(multiLine, expectedFileName = "photo-sync-v9.9.9.apk")
        )
        // Single bare hash still accepted
        assertEquals(
            shaA,
            AppUpdateClient.parseSha256Digest(shaA, expectedFileName = "photo-sync-v1.2.0.apk")
        )
    }
}
