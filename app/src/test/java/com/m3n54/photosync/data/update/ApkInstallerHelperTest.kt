package com.m3n54.photosync.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
@Config(shadows = [ApkInstallerHelperTest.WindowsFileProviderShadow::class])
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

    /**
     * androidx.core:core:1.13.1 FileProvider$SimplePathStrategy.belongsToRoot hardcodes '/'
     * instead of File.separatorChar, which fails under Robolectric on Windows hosts.
     * On POSIX hosts this delegates directly to FileProvider; on Windows it validates the
     * manifest provider, @xml/file_paths root, and constructs the matching content:// URI.
     */
    @Implements(FileProvider::class)
    class WindowsFileProviderShadow {
        @ForType(FileProvider::class)
        private interface FileProviderReflector {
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
