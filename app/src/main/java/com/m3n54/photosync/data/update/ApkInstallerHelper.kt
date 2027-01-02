package com.m3n54.photosync.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.m3n54.photosync.data.media.ContentHasher.toHexString
import java.io.File
import java.security.MessageDigest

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

    fun clearOrphanedPartFiles(context: Context, minAgeMs: Long = 0L) {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - minAgeMs
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".part") && (minAgeMs <= 0L || file.lastModified() < cutoff)) {
                file.delete()
            }
        }
    }

    fun isInsideUpdatesDir(context: Context, file: File): Boolean {
        val updatesRoot = File(context.cacheDir, UPDATES_DIR_NAME).canonicalFile
        val candidate = file.canonicalFile
        val rootPath = updatesRoot.path.trimEnd(File.separatorChar)
        return candidate.path.startsWith(rootPath + File.separatorChar)
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun verifyDownloadedApk(context: Context, apkFile: File) {
        if (!isInsideUpdatesDir(context, apkFile)) {
            throw SecurityException("File APK berada di luar direktori cache update.")
        }
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            throw SecurityException("File APK update tidak ditemukan atau kosong.")
        }
        val pm = context.packageManager
        val signingFlags = signingInfoFlags(Build.VERSION.SDK_INT)
        val archiveInfo = getArchivePackageInfo(pm, apkFile.canonicalPath, signingFlags)
        val installedInfo = getInstalledPackageInfo(pm, context.packageName, signingFlags)
        verifyPackageArchiveMetadata(
            expectedPackageName = context.packageName,
            archiveInfo = archiveInfo,
            installedInfo = installedInfo
        )
    }

    @android.annotation.SuppressLint("InlinedApi")
    @Suppress("DEPRECATION")
    internal fun signingInfoFlags(sdkInt: Int): Int {
        return if (sdkInt >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
    }

    internal fun verifyPackageArchiveMetadata(
        expectedPackageName: String,
        archiveInfo: PackageInfo?,
        installedInfo: PackageInfo?
    ) {
        val archive = archiveInfo
            ?: throw SecurityException("Metadata paket APK tidak valid.")
        val installed = installedInfo
            ?: throw SecurityException("Gagal membaca info paket aplikasi terpasang.")

        if (archive.packageName != expectedPackageName) {
            throw SecurityException("Package name APK tidak cocok (${archive.packageName}).")
        }
        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archive)
        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installed)
        if (archiveVersionCode <= installedVersionCode) {
            throw SecurityException("Versi APK bukan pembaruan yang lebih baru.")
        }

        val archiveSigners = extractSignerSha256Set(archive)
        val installedSigners = extractSignerSha256Set(installed)
        if (archiveSigners.isEmpty() || installedSigners.isEmpty() || archiveSigners != installedSigners) {
            throw SecurityException("Sertifikat penandatanganan APK tidak cocok dengan aplikasi terpasang.")
        }
    }

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        verifyDownloadedApk(context, apkFile)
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

    private fun getArchivePackageInfo(
        pm: PackageManager,
        archivePath: String,
        flags: Int
    ): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, flags)
        }
    }

    private fun getInstalledPackageInfo(
        pm: PackageManager,
        packageName: String,
        flags: Int
    ): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull()
    }

    internal fun extractSignerSha256Set(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            if (signingInfo == null) {
                @Suppress("DEPRECATION")
                info.signatures
            } else if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        if (signatures.isNullOrEmpty()) return emptySet()
        return signatures.map { sig ->
            MessageDigest.getInstance("SHA-256")
                .digest(sig.toByteArray())
                .toHexString()
        }.toSet()
    }
}
