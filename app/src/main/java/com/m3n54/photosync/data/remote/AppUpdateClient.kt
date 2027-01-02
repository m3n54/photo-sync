package com.m3n54.photosync.data.remote

import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.core.network.awaitResponse
import com.m3n54.photosync.data.media.ContentHasher.toHexString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

fun interface UpdateUrlPolicy {
    fun isAllowed(url: String, allowCdnHosts: Boolean): Boolean
}

object GitHubReleaseUrlPolicy : UpdateUrlPolicy {
    internal const val REPO_SLUG = "m3n54/photo-sync"
    private const val REPO_PATH_PREFIX = "/$REPO_SLUG/"
    private const val API_REPO_PATH_PREFIX = "/repos/$REPO_SLUG/"
    private val ALLOWED_CDN_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    override fun isAllowed(url: String, allowCdnHosts: Boolean): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase(Locale.ROOT)
        if (parsed.scheme != "https" ||
            parsed.port != 443 ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty()
        ) {
            return false
        }
        val path = parsed.encodedPath
        val lowerEncoded = path.lowercase(Locale.ROOT)
        if ("%2e" in lowerEncoded || "%2f" in lowerEncoded || "%5c" in lowerEncoded || "//" in lowerEncoded) {
            return false
        }
        return when (host) {
            "github.com" -> path.startsWith("${REPO_PATH_PREFIX}releases/download/")
            "api.github.com" -> path == "${API_REPO_PATH_PREFIX}releases" ||
                path.startsWith("${API_REPO_PATH_PREFIX}releases/")
            in ALLOWED_CDN_HOSTS -> allowCdnHosts && path.length > 1
            else -> false
        }
    }
}

@Serializable
internal data class GitHubReleaseResponse(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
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
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val sha256DownloadUrl: String
)

sealed interface UpdateCheckResult {
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class NoReleasePublished(val currentVersion: String) : UpdateCheckResult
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
    private val urlPolicy: UpdateUrlPolicy = GitHubReleaseUrlPolicy
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val replaceLock = Any()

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
        if (!urlPolicy.isAllowed(latestReleaseUrl, allowCdnHosts = false)) {
            throw UpdateException("URL metadata rilis bukan dari host GitHub tepercaya")
        }

        val request = buildGitHubRequest(latestReleaseUrl, acceptJson = true)
        val release = executeWithValidatedRedirects(
            client = checkClient,
            initialRequest = request,
            allowCdnHosts = false
        ) { response ->
            if (response.code == 404) {
                return@executeWithValidatedRedirects null
            }
            ensureSuccessOrRateLimit(response, "Gagal memeriksa update")
            val body = readBoundedBody(response, MAX_METADATA_BYTES)
            if (body.isBlank()) {
                throw UpdateException("Respons rilis GitHub kosong")
            }
            try {
                json.decodeFromString(GitHubReleaseResponse.serializer(), body)
            } catch (err: Exception) {
                throw UpdateException("Format metadata rilis tidak valid", err)
            }
        } ?: return@withContext handleLatestReleaseNotFound()

        toUpdateCheckResult(release)
    }

    private suspend fun handleLatestReleaseNotFound(): UpdateCheckResult {
        val releasesListUrl = deriveReleasesListUrl(latestReleaseUrl)
            ?: throw UpdateException("Endpoint rilis tidak ditemukan (HTTP 404)")
        if (!urlPolicy.isAllowed(releasesListUrl, allowCdnHosts = false)) {
            throw UpdateException("Repositori rilis tidak ditemukan atau bersifat privat (HTTP 404)")
        }

        val listRequest = buildGitHubRequest(releasesListUrl, acceptJson = true)
        return executeWithValidatedRedirects(
            client = checkClient,
            initialRequest = listRequest,
            allowCdnHosts = false
        ) { response ->
            if (response.code == 404) {
                throw UpdateException(
                    "Repositori rilis tidak ditemukan atau bersifat privat (HTTP 404)"
                )
            }
            ensureSuccessOrRateLimit(response, "Gagal memeriksa update")
            val body = readBoundedBody(response, MAX_METADATA_BYTES)
            if (body.isBlank()) {
                return@executeWithValidatedRedirects UpdateCheckResult.NoReleasePublished(currentVersionName)
            }
            val releases = try {
                json.decodeFromString(ListSerializer(GitHubReleaseResponse.serializer()), body)
            } catch (err: Exception) {
                throw UpdateException("Format metadata rilis tidak valid", err)
            }
            val latestPublished = releases.firstOrNull { !it.draft && !it.prerelease }
                ?: return@executeWithValidatedRedirects UpdateCheckResult.NoReleasePublished(currentVersionName)

            toUpdateCheckResult(latestPublished)
        }
    }

    private fun buildGitHubRequest(url: String, acceptJson: Boolean): Request =
        Request.Builder().url(url).apply {
            if (acceptJson) header("Accept", "application/vnd.github+json")
            header("User-Agent", "PersonalPhotosSync/$currentVersionName")
        }.get().build()

    private fun ensureSuccessOrRateLimit(response: Response, errorPrefix: String) {
        if (isRateLimited(response)) {
            throw UpdateException(
                "Batas permintaan GitHub tercapai (HTTP ${response.code}). Coba lagi nanti."
            )
        }
        if (!response.isSuccessful) {
            throw UpdateException("$errorPrefix (HTTP ${response.code})")
        }
    }

    private fun toUpdateCheckResult(release: GitHubReleaseResponse): UpdateCheckResult {
        if (release.draft || release.prerelease) {
            return UpdateCheckResult.NoReleasePublished(currentVersionName)
        }
        if (!UpdateVersionComparator.isNewer(release.tagName, currentVersionName)) {
            return UpdateCheckResult.UpToDate(currentVersionName)
        }

        val apkAsset = release.assets.firstOrNull { asset ->
            asset.name.endsWith(".apk", ignoreCase = true)
        } ?: release.assets.firstOrNull { asset ->
            !asset.name.endsWith(".sha256", ignoreCase = true) &&
                asset.contentType.equals(APK_MIME_TYPE, ignoreCase = true)
        } ?: throw UpdateException("Rilis ${release.tagName} belum menyertakan file APK")

        if (!urlPolicy.isAllowed(apkAsset.browserDownloadUrl, allowCdnHosts = false)) {
            throw UpdateException("URL unduhan APK bukan dari host GitHub tepercaya")
        }
        if (apkAsset.size <= 0L || apkAsset.size > MAX_APK_BYTES) {
            throw UpdateException("Ukuran APK tidak valid atau melebihi batas aman (200 MB)")
        }

        val sha256Asset = release.assets.firstOrNull { asset ->
            asset.name.equals("${apkAsset.name}.sha256", ignoreCase = true)
        } ?: release.assets.firstOrNull { asset ->
            asset.name.endsWith(".apk.sha256", ignoreCase = true)
        } ?: throw UpdateException("Rilis ${release.tagName} belum menyertakan file checksum SHA-256")

        if (!urlPolicy.isAllowed(sha256Asset.browserDownloadUrl, allowCdnHosts = false)) {
            throw UpdateException("URL checksum SHA-256 bukan dari host GitHub tepercaya")
        }
        if (sha256Asset.size <= 0L || sha256Asset.size > MAX_SHA256_BYTES) {
            throw UpdateException("Ukuran file checksum SHA-256 tidak valid")
        }

        return UpdateCheckResult.UpdateAvailable(
            AppUpdateInfo(
                versionTag = release.tagName,
                releaseName = release.name.ifBlank { release.tagName },
                changelog = release.body.trim(),
                apkName = apkAsset.name,
                apkDownloadUrl = apkAsset.browserDownloadUrl,
                apkSizeBytes = apkAsset.size,
                sha256DownloadUrl = sha256Asset.browserDownloadUrl
            )
        )
    }

    suspend fun downloadApk(
        info: AppUpdateInfo,
        destinationFile: File,
        isStillCurrent: () -> Boolean = { true },
        verifyDownloadedApk: (File) -> Unit,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(ioDispatcher) {
        if (!urlPolicy.isAllowed(info.apkDownloadUrl, allowCdnHosts = false)) {
            throw UpdateException("URL unduhan APK bukan dari host GitHub tepercaya")
        }
        if (!urlPolicy.isAllowed(info.sha256DownloadUrl, allowCdnHosts = false)) {
            throw UpdateException("URL checksum SHA-256 bukan dari host GitHub tepercaya")
        }
        if (info.apkSizeBytes <= 0L || info.apkSizeBytes > MAX_APK_BYTES) {
            throw UpdateException("Ukuran APK tidak valid atau melebihi batas aman (200 MB)")
        }

        val expectedSha256 = fetchExpectedSha256(
            sha256Url = info.sha256DownloadUrl,
            expectedFileName = info.apkName
        )

        val parentDir = destinationFile.parentFile
            ?: throw UpdateException("Direktori cache update tidak valid")
        parentDir.mkdirs()

        val tempFile = File.createTempFile("update_", ".apk.part", parentDir)
        val request = buildGitHubRequest(info.apkDownloadUrl, acceptJson = false)

        try {
            executeWithValidatedRedirects(
                client = downloadClient,
                initialRequest = request,
                allowCdnHosts = true
            ) { response ->
                val finalUrl = response.request.url.toString()
                if (!urlPolicy.isAllowed(finalUrl, allowCdnHosts = true)) {
                    throw UpdateException("Redirect unduhan APK menuju host tidak tepercaya")
                }
                ensureSuccessOrRateLimit(response, "Gagal mengunduh APK")
                val body = response.body ?: throw UpdateException("File APK kosong")
                val expectedBytes = info.apkSizeBytes
                val contentLength = body.contentLength()
                if (contentLength > 0L && contentLength != expectedBytes) {
                    throw UpdateException("Ukuran APK tidak sesuai (${contentLength}/${expectedBytes} byte)")
                }

                var downloadedBytes = 0L
                var lastReportedPct = -1
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                val sha256Digest = MessageDigest.getInstance("SHA-256")

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            downloadedBytes += read
                            if (downloadedBytes > expectedBytes) {
                                throw UpdateException("Ukuran APK melebihi metadata (${expectedBytes} byte)")
                            }
                            sha256Digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            val pct = ((downloadedBytes * 100L) / expectedBytes)
                                .coerceIn(0L, 100L)
                                .toInt()
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                        output.flush()
                    }
                }

                if (downloadedBytes <= 0L) {
                    throw UpdateException("File APK yang diunduh kosong")
                }
                if (downloadedBytes != expectedBytes) {
                    throw UpdateException("Ukuran APK tidak sesuai (${downloadedBytes}/${expectedBytes} byte)")
                }
                if (!hasZipMagicHeader(tempFile)) {
                    throw UpdateException("File yang diunduh bukan APK valid")
                }
                val actualSha256 = sha256Digest.digest().toHexString()
                if (!MessageDigest.isEqual(
                        actualSha256.lowercase(Locale.ROOT).toByteArray(),
                        expectedSha256.lowercase(Locale.ROOT).toByteArray()
                    )
                ) {
                    throw UpdateException("Verifikasi checksum SHA-256 APK gagal")
                }
                try {
                    verifyDownloadedApk(tempFile)
                } catch (err: UpdateException) {
                    throw err
                } catch (err: SecurityException) {
                    throw UpdateException(err.message ?: "Verifikasi tanda tangan APK gagal", err)
                }

                synchronized(replaceLock) {
                    coroutineContext.ensureActive()
                    if (!isStillCurrent()) {
                        tempFile.delete()
                        throw CancellationException("Unduhan digantikan oleh permintaan baru")
                    }
                    if (!tempFile.renameTo(destinationFile)) {
                        try {
                            tempFile.copyTo(destinationFile, overwrite = true)
                        } catch (err: Exception) {
                            destinationFile.delete()
                            throw err
                        } finally {
                            tempFile.delete()
                        }
                    }
                }
                if (lastReportedPct < 100) onProgress(100)
                destinationFile
            }
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (err: Exception) {
            tempFile.delete()
            coroutineContext.ensureActive()
            throw err
        }
    }

    private suspend fun fetchExpectedSha256(
        sha256Url: String,
        expectedFileName: String? = null
    ): String {
        val request = buildGitHubRequest(sha256Url, acceptJson = false)
        return executeWithValidatedRedirects(
            client = checkClient,
            initialRequest = request,
            allowCdnHosts = true
        ) { response ->
            val finalUrl = response.request.url.toString()
            if (!urlPolicy.isAllowed(finalUrl, allowCdnHosts = true)) {
                throw UpdateException("Redirect checksum SHA-256 menuju host tidak tepercaya")
            }
            ensureSuccessOrRateLimit(response, "Gagal mengunduh checksum SHA-256")
            val body = readBoundedBody(response, MAX_SHA256_BYTES)
            parseSha256Digest(body, expectedFileName = expectedFileName)
                ?: throw UpdateException("Format checksum SHA-256 tidak valid")
        }
    }

    private suspend fun <T> executeWithValidatedRedirects(
        client: OkHttpClient,
        initialRequest: Request,
        allowCdnHosts: Boolean,
        maxHops: Int = MAX_REDIRECT_HOPS,
        block: (Response) -> T
    ): T {
        var currentRequest = initialRequest
        var hops = 0
        while (true) {
            coroutineContext.ensureActive()
            val call = client.newCall(currentRequest)
            val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    call.cancel()
                }
            }
            try {
                val response = call.awaitResponse()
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
                    if (!urlPolicy.isAllowed(nextUrl, allowCdnHosts = allowCdnHosts)) {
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
                cancelHandle?.dispose()
            }
        }
    }

    private fun isRateLimited(response: Response): Boolean {
        return response.code == 429 ||
            (response.code == 403 && response.header("X-RateLimit-Remaining") == "0")
    }

    private fun readBoundedBody(response: Response, maxBytes: Long): String {
        val body = response.body ?: return ""
        if (body.contentLength() > maxBytes) {
            throw UpdateException("Respons metadata rilis terlalu besar")
        }
        val source = body.source()
        source.request(maxBytes + 1L)
        val bufferSize = source.buffer.size
        if (bufferSize > maxBytes) {
            throw UpdateException("Respons metadata rilis terlalu besar")
        }
        return source.buffer.readUtf8()
    }

    private fun deriveReleasesListUrl(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        if (!path.endsWith("/releases/latest")) return null
        val listPath = path.removeSuffix("/latest")
        return parsed.newBuilder()
            .encodedPath(listPath)
            .query("per_page=30")
            .build()
            .toString()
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
            "https://api.github.com/repos/${GitHubReleaseUrlPolicy.REPO_SLUG}/releases/latest"
        const val MAX_APK_BYTES = 200L * 1024L * 1024L
        private const val MAX_METADATA_BYTES = 1L * 1024L * 1024L
        private const val MAX_SHA256_BYTES = 4L * 1024L
        private const val CHECK_CALL_TIMEOUT_SECONDS = 15L
        private const val DOWNLOAD_CALL_TIMEOUT_SECONDS = 300L
        private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 60L
        private const val MAX_REDIRECT_HOPS = 5
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private val SHA256_LINE_REGEX = Regex("""^\s*([0-9a-fA-F]{64})(?:\s+\*?(.+?))?\s*$""")

        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun parseSha256Digest(raw: String, expectedFileName: String? = null): String? {
            val nonBlankLines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (nonBlankLines.isEmpty()) return null
            if (!expectedFileName.isNullOrBlank()) {
                val matchedLine = nonBlankLines.firstOrNull { line ->
                    val m = SHA256_LINE_REGEX.matchEntire(line) ?: return@firstOrNull false
                    val namePart = m.groupValues[2].trim().substringAfterLast('/')
                    namePart.equals(expectedFileName, ignoreCase = false)
                }
                if (matchedLine != null) {
                    val m = SHA256_LINE_REGEX.matchEntire(matchedLine) ?: return null
                    return m.groupValues[1].lowercase(Locale.ROOT)
                }
            }
            val match = SHA256_LINE_REGEX.matchEntire(nonBlankLines.first()) ?: return null
            val listedName = match.groupValues[2].trim().substringAfterLast('/')
            if (!expectedFileName.isNullOrBlank() && listedName.isNotEmpty() && listedName != expectedFileName) {
                return null
            }
            return match.groupValues[1].lowercase(Locale.ROOT)
        }

        fun isAllowedDownloadUrl(
            url: String,
            allowCdnHosts: Boolean = true
        ): Boolean = GitHubReleaseUrlPolicy.isAllowed(url, allowCdnHosts)
    }
}
