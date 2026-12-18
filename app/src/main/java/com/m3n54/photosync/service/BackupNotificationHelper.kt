package com.m3n54.photosync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.m3n54.photosync.MainActivity
import com.m3n54.photosync.R
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.SyncProgress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BackupNotificationHelper {
    const val CHANNEL_ID = "backup_progress"
    const val NOTIFICATION_ID = 1001
    private const val REQUEST_CODE_STOP = 1002
    private const val THROTTLE_MS = 500L

    private val channelCreated = AtomicBoolean(false)
    private val lastNotifyTimeMs = AtomicLong(0L)

    fun createChannel(context: Context) {
        if (!channelCreated.compareAndSet(false, true)) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        context.applicationContext
            .getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    fun formatProgressText(context: Context, progress: SyncProgress): String {
        return when {
            progress.isRunning && progress.currentBytesTotal > 0L -> {
                val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                    .coerceIn(0L, 100L)
                    .toInt()
                context.getString(
                    R.string.sync_progress_uploading_percent,
                    progress.currentIndex,
                    progress.totalCount,
                    pct,
                    progress.currentFileName
                )
            }
            progress.isRunning -> {
                context.getString(
                    R.string.sync_progress_uploading,
                    progress.currentIndex,
                    progress.totalCount,
                    progress.currentFileName
                )
            }
            progress.authRequired -> context.getString(R.string.notif_auth_expired)
            progress.stoppedByUser -> context.getString(R.string.notif_stopped, progress.completedCount, progress.failedCount)
            else -> context.getString(R.string.notif_finished, progress.completedCount, progress.failedCount)
        }
    }

    fun formatProgressText(progress: SyncProgress): String {
        return when {
            progress.isRunning && progress.currentBytesTotal > 0L -> {
                val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                    .coerceIn(0L, 100L)
                "Mengunggah ${progress.currentIndex}/${progress.totalCount} ($pct%): ${progress.currentFileName}"
            }
            progress.isRunning -> {
                "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
            }
            progress.authRequired -> "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
            progress.stoppedByUser -> "Dihentikan: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
            else -> "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
        }
    }

    fun buildProgressNotification(
        context: Context,
        text: String,
        progress: Int,
        max: Int,
        isRunning: Boolean = true
    ): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentPendingIntent)
            .setOngoing(isRunning)
            .setAutoCancel(!isRunning)

        if (isRunning) {
            builder.setProgress(max, progress, max == 0)
            val stopIntent = Intent(context, BackupStopReceiver::class.java)
                .setAction(BackupStopReceiver.ACTION_STOP_USER_BACKUP)
            val stopPendingIntent = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_stop,
                context.getString(R.string.action_stop_backup),
                stopPendingIntent
            )
        } else {
            builder.setProgress(0, 0, false)
        }
        return builder.build()
    }

    fun cancelNotification(context: Context) {
        runCatching {
            context.applicationContext
                .getSystemService(NotificationManager::class.java)
                .cancel(NOTIFICATION_ID)
        }
    }

    fun notifyProgressIfPermitted(context: Context, progress: SyncProgress) {
        if (!MediaPermissionsHelper.hasNotificationPermission(context)) return
        val now = System.currentTimeMillis()
        if (progress.isRunning) {
            val prev = lastNotifyTimeMs.get()
            if (now - prev < THROTTLE_MS) return
            lastNotifyTimeMs.set(now)
        } else {
            lastNotifyTimeMs.set(now)
        }
        createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildProgressNotification(
                context = context,
                text = formatProgressText(context, progress),
                progress = progress.currentIndex,
                max = progress.totalCount,
                isRunning = progress.isRunning
            )
        )
    }
}
