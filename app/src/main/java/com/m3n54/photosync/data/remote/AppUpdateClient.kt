package com.m3n54.photosync.data.remote

import com.m3n54.photosync.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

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
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .callTimeout(DOWNLOAD_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun checkLatestRelease(): UpdateCheckResult = withContext(ioDispatcher) {
        val request = Request.Builder()
            .url(latestReleaseUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PersonalPhotosSync/$currentVersionName")
            .get()
            .build()

        val release = executeWithValidatedRedirects(checkClient, request) { response ->
            if (!response.isSuccessful) {
                throw UpdateException("Gagal memeriksa update (HTTP ${response.code})")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) {
                throw UpdateException("Respons rilis GitHub kosong")
            }
            try {
                json.decodeFromString(GitHubReleaseResponse.serializer(), body)
            } catch (err: Exception) {
                throw UpdateException("Format metadata rilis tidak valid", err)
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
        } ?: throw UpdateException("Rilis ${release.tagName} belum menyertakan file APK")

        if (!isAllowedDownloadUrl(apkAsset.browserDownloadUrl, allowHttpForTest)) {
            throw UpdateException("URL unduhan APK bukan dari host GitHub tepercaya")
        }

        if (apkAsset.size < 0L || apkAsset.size > MAX_APK_BYTES) {
            throw UpdateException("Ukuran APK tidak valid atau melebihi batas aman (200 MB)")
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
            throw UpdateException("URL unduhan APK bukan dari host GitHub tepercaya")
        }
        if (info.apkSizeBytes < 0L || info.apkSizeBytes > MAX_APK_BYTES) {
            throw UpdateException("Ukuran APK tidak valid atau melebihi batas aman (200 MB)")
        }

        val parentDir = destinationFile.parentFile
            ?: throw UpdateException("Direktori cache update tidak valid")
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
            executeWithValidatedRedirects(downloadClient, request) { response ->
                val finalUrl = response.request.url.toString()
                if (!isAllowedDownloadUrl(finalUrl, allowHttpForTest)) {
                    throw UpdateException("Redirect unduhan APK menuju host tidak tepercaya")
                }
                if (!response.isSuccessful) {
                    throw UpdateException("Gagal mengunduh APK (HTTP ${response.code})")
                }
                val body = response.body ?: throw UpdateException("File APK kosong")
                val expectedBytes = when {
                    info.apkSizeBytes > 0L -> info.apkSizeBytes
                    body.contentLength() > 0L -> body.contentLength()
                    else -> -1L
                }
                if (expectedBytes > MAX_APK_BYTES) {
                    throw UpdateException("Ukuran APK melebihi batas aman (200 MB)")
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
                                throw UpdateException("Ukuran APK melebihi batas aman (200 MB)")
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
                    throw UpdateException("File APK yang diunduh kosong")
                }
                if (info.apkSizeBytes > 0L && downloadedBytes != info.apkSizeBytes) {
                    throw UpdateException("Ukuran APK tidak sesuai (${downloadedBytes}/${info.apkSizeBytes} byte)")
                }
                if (!hasZipMagicHeader(tempFile)) {
                    throw UpdateException("File yang diunduh bukan APK valid")
                }
                if (!tempFile.renameTo(destinationFile)) {
                    tempFile.copyTo(destinationFile, overwrite = true)
                    tempFile.delete()
                }
                if (lastReportedPct < 100) onProgress(100)
                destinationFile
            }
        } catch (e: CancellationException) {
            tempFile.delete()
            destinationFile.delete()
            throw e
        } catch (err: Exception) {
            tempFile.delete()
            destinationFile.delete()
            coroutineContext.ensureActive()
            throw err
        }
    }

    private suspend fun <T> executeWithValidatedRedirects(
        client: OkHttpClient,
        initialRequest: Request,
        maxHops: Int = MAX_REDIRECT_HOPS,
        block: (Response) -> T
    ): T {
        var currentRequest = initialRequest
        var hops = 0
        while (true) {
            coroutineContext.ensureActive()
            val call = client.newCall(currentRequest)
            val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    call.cancel()
                }
            }
            try {
                val response = call.execute()
                if (response.code in REDIRECT_STATUS_CODES) {
                    val location = response.header("Location")?.trim()
                    val resolved = if (!location.isNullOrEmpty()) {
                        response.request.url.resolve(location)
                    } else {
                        null
                    }
                    response.close()
                    if (resolved == null) {
                        throw UpdateException("URL redirect unduhan APK tidak valid")
                    }
                    if (hops >= maxHops) {
                        throw UpdateException("Terlalu banyak redirect saat mengunduh APK")
                    }
                    val nextUrl = resolved.toString()
                    if (!isAllowedDownloadUrl(nextUrl, allowHttpForTest)) {
                        throw UpdateException("Redirect unduhan APK menuju host tidak tepercaya")
                    }
                    hops++
                    currentRequest = Request.Builder()
                        .url(resolved)
                        .headers(currentRequest.headers)
                        .get()
                        .build()
                } else {
                    return response.use(block)
                }
            } catch (err: IOException) {
                coroutineContext.ensureActive()
                throw err
            } finally {
                handle?.dispose()
            }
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
        private const val DOWNLOAD_CALL_TIMEOUT_SECONDS = 300L
        private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 60L
        private const val MAX_REDIRECT_HOPS = 5
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        private val ALLOWED_GITHUB_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")

        fun isAllowedDownloadUrl(url: String, allowHttpForTest: Boolean = false): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            val host = parsed.host.lowercase(Locale.ROOT)
            if (allowHttpForTest) {
                return (parsed.scheme == "https" || parsed.scheme == "http") && host in LOOPBACK_HOSTS
            }
            return parsed.scheme == "https" &&
                parsed.port == 443 &&
                parsed.username.isEmpty() &&
                parsed.password.isEmpty() &&
                host in ALLOWED_GITHUB_HOSTS
        }
    }
}
