package com.m3n54.photosync.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.reflector.Direct
import org.robolectric.util.reflector.ForType
import org.robolectric.util.reflector.Reflector.reflector
import org.robolectric.util.reflector.Static
import org.xmlpull.v1.XmlPullParser
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], shadows = [ApkInstallerHelperTest.WindowsFileProviderShadow::class])
class ApkInstallerHelperTest {

    private fun installPackageAndArchive(
        context: Context,
        apk: File,
        archivePackageName: String = context.packageName,
        installedVersionCode: Long = 10000L,
        archiveVersionCode: Long = 10100L,
        installedSignatureHex: String = "01020304",
        archiveSignatureHex: String = "01020304"
    ) {
        val shadowPm = Shadows.shadowOf(context.packageManager)
        @Suppress("DEPRECATION")
        val installedInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA
        ).apply {
            longVersionCode = installedVersionCode
            versionCode = installedVersionCode.toInt()
            signatures = arrayOf(Signature(installedSignatureHex))
        }
        shadowPm.installPackage(installedInfo)

        @Suppress("DEPRECATION")
        val archiveInfo = PackageInfo().apply {
            packageName = archivePackageName
            longVersionCode = archiveVersionCode
            versionCode = archiveVersionCode.toInt()
            signatures = arrayOf(Signature(archiveSignatureHex))
        }
        shadowPm.setPackageArchiveInfo(apk.canonicalPath, archiveInfo)
    }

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
    fun createInstallIntentSetsApkMimeAndReadPermissionFlagsForVerifiedUpgrade() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = ApkInstallerHelper.targetApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        installPackageAndArchive(context, apk)

        val intent = ApkInstallerHelper.createInstallIntent(context, apk)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("content", intent.data?.scheme)
        assertEquals("${context.packageName}.fileprovider", intent.data?.authority)
    }

    @Test(expected = SecurityException::class)
    fun verifyDownloadedApkRejectsMissingFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val missing = ApkInstallerHelper.targetApkFile(context)
        missing.delete()
        ApkInstallerHelper.verifyDownloadedApk(context, missing)
    }

    @Test
    fun verifyDownloadedApkRejectsDifferentPackageName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = ApkInstallerHelper.targetApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        installPackageAndArchive(context, apk, archivePackageName = "com.evil.trojan")
        val err = runCatching { ApkInstallerHelper.verifyDownloadedApk(context, apk) }.exceptionOrNull()
        assertTrue(err is SecurityException)
        assertTrue(err?.message?.contains("Package name") == true)
    }

    @Test
    fun verifyDownloadedApkRejectsDowngradeVersionCode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = ApkInstallerHelper.targetApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        installPackageAndArchive(context, apk, installedVersionCode = 20000L, archiveVersionCode = 20000L)
        val err = runCatching { ApkInstallerHelper.verifyDownloadedApk(context, apk) }.exceptionOrNull()
        assertTrue(err is SecurityException)
        assertTrue(err?.message?.contains("lebih baru") == true)
    }

    @Test
    fun verifyDownloadedApkRejectsMismatchedSigningCertificate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = ApkInstallerHelper.targetApkFile(context)
        apk.parentFile?.mkdirs()
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        installPackageAndArchive(
            context,
            apk,
            installedSignatureHex = "01020304",
            archiveSignatureHex = "deadbeef"
        )
        val err = runCatching { ApkInstallerHelper.verifyDownloadedApk(context, apk) }.exceptionOrNull()
        assertTrue(err is SecurityException)
        assertTrue(err?.message?.contains("Sertifikat") == true)
    }

    @Test
    fun clearOrphanedPartFilesKeepsFinishedApkAndDeletesPartFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val target = ApkInstallerHelper.targetApkFile(context)
        target.parentFile?.mkdirs()
        target.writeText("ready")
        val part = File(target.parentFile, "update_123.apk.part").apply { writeText("partial") }

        ApkInstallerHelper.clearOrphanedPartFiles(context)

        assertTrue(target.exists())
        assertFalse(part.exists())
    }

    @Test
    fun clearOrphanedPartFilesRespectsMinAgeMs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, ApkInstallerHelper.UPDATES_DIR_NAME).apply { mkdirs() }
        val freshPart = File(dir, "update_fresh.apk.part").apply {
            writeText("fresh")
            setLastModified(System.currentTimeMillis())
        }
        val oldPart = File(dir, "update_old.apk.part").apply {
            writeText("old")
            setLastModified(System.currentTimeMillis() - 60L * 60L * 1000L)
        }

        ApkInstallerHelper.clearOrphanedPartFiles(context, minAgeMs = 10L * 60L * 1000L)

        assertTrue(freshPart.exists())
        assertFalse(oldPart.exists())
    }

    @Test
    fun signingInfoFlagsIncludesGetSignaturesOnApi28PlusForAospArchiveBug() {
        @Suppress("DEPRECATION")
        val legacyOnly = ApkInstallerHelper.signingInfoFlags(android.os.Build.VERSION_CODES.O)
        @Suppress("DEPRECATION")
        assertEquals(PackageManager.GET_SIGNATURES, legacyOnly)

        @Suppress("DEPRECATION")
        val expectedApi28Plus = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        assertEquals(expectedApi28Plus, ApkInstallerHelper.signingInfoFlags(android.os.Build.VERSION_CODES.P))
        assertEquals(expectedApi28Plus, ApkInstallerHelper.signingInfoFlags(android.os.Build.VERSION_CODES.TIRAMISU))
        assertEquals(expectedApi28Plus, ApkInstallerHelper.signingInfoFlags(34))
    }

    @Test(expected = SecurityException::class)
    fun createInstallIntentRejectsFileOutsideUpdatesDir() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val outside = File(context.cacheDir, "evil.apk").apply { writeText("x") }
        ApkInstallerHelper.createInstallIntent(context, outside)
    }

    /**
     * androidx.core:core:1.13.1 FileProvider$SimplePathStrategy.belongsToRoot hardcodes '/'
     * instead of File.separatorChar, which fails under Robolectric on Windows hosts.
     */
    @Implements(FileProvider::class)
    class WindowsFileProviderShadow {
        @ForType(FileProvider::class)
        interface FileProviderReflector {
            @Direct
            @Static
            fun getUriForFile(context: Context, authority: String, file: File): Uri
        }

        companion object {
            @Implementation
            @JvmStatic
            fun getUriForFile(context: Context, authority: String, file: File): Uri {
                if (File.separatorChar == '/') {
                    return reflector(FileProviderReflector::class.java)
                        .getUriForFile(context, authority, file)
                }

                @Suppress("DEPRECATION")
                val providerInfo = context.packageManager.resolveContentProvider(
                    authority,
                    PackageManager.GET_META_DATA
                ) ?: throw IllegalArgumentException("Couldn't find meta-data for provider with authority $authority")

                val xmlResId = providerInfo.metaData?.getInt("android.support.FILE_PROVIDER_PATHS") ?: 0
                require(xmlResId != 0) {
                    "Missing android.support.FILE_PROVIDER_PATHS meta-data for $authority"
                }

                val roots = linkedMapOf<String, File>()
                context.resources.getXml(xmlResId).use { parser ->
                    var eventType = parser.eventType
                    while (eventType != XmlPullParser.END_DOCUMENT) {
                        if (eventType == XmlPullParser.START_TAG && parser.name == "cache-path") {
                            val name = parser.getAttributeValue(null, "name")
                            val subPath = parser.getAttributeValue(null, "path").orEmpty()
                            if (!name.isNullOrEmpty()) {
                                val target = if (subPath.isEmpty()) context.cacheDir else File(context.cacheDir, subPath)
                                roots[name] = target.canonicalFile
                            }
                        }
                        eventType = parser.next()
                    }
                }

                val filePath = file.canonicalPath
                val matched = roots.entries.firstOrNull { (_, rootFile) ->
                    val rootPath = rootFile.path.trimEnd(File.separatorChar)
                    filePath == rootPath || filePath.startsWith(rootPath + File.separatorChar)
                } ?: throw IllegalArgumentException("Failed to find configured root that contains $filePath")

                val rootPath = matched.value.path.trimEnd(File.separatorChar)
                val relative = filePath.substring(rootPath.length).trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                val encodedPath = "${Uri.encode(matched.key)}/${Uri.encode(relative, "/")}"
                return Uri.Builder()
                    .scheme("content")
                    .authority(authority)
                    .encodedPath("/$encodedPath")
                    .build()
            }
        }
    }
}
