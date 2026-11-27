package com.m3n54.photosync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.SyncProgress
import androidx.core.app.NotificationCompat

object BackupNotificationHelper {
    const val CHANNEL_ID = "backup_progress"
    const val NOTIFICATION_ID = 1001

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Photo Backup Progress",
            NotificationManager.IMPORTANCE_LOW
        )
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun formatProgressText(progress: SyncProgress): String {
        return when {
            progress.isRunning -> "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
            progress.authRequired -> "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
            else -> "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
        }
    }

    fun buildProgressNotification(context: Context, text: String, progress: Int, max: Int): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Personal Photos Sync")
            .setContentText(text)
            .setProgress(max, progress, max == 0)
            .setOngoing(progress < max)
            .build()
    }

    fun notifyProgressIfPermitted(context: Context, progress: SyncProgress) {
        if (!MediaPermissionsHelper.hasNotificationPermission(context)) return
        createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildProgressNotification(
                context = context,
                text = formatProgressText(progress),
                progress = progress.currentIndex,
                max = progress.totalCount
            )
        )
    }
}
