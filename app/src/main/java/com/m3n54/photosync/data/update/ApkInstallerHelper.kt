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
