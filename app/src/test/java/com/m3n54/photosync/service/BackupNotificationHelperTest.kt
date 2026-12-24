package com.m3n54.photosync.service

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.R
import com.m3n54.photosync.domain.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupNotificationHelperTest {

    @Test
    fun authExpiredNotificationIsNotOngoingAndHasContentIntent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        BackupNotificationHelper.createChannel(context)

        val progress = SyncProgress(
            isRunning = false,
            currentIndex = 2,
            totalCount = 10,
            completedCount = 2,
            authRequired = true
        )
        val notification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = BackupNotificationHelper.formatProgressText(context, progress),
            progress = progress.currentIndex,
            max = progress.totalCount,
            isRunning = progress.isRunning
        )

        assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull(notification.contentIntent)
        assertTrue(BackupNotificationHelper.formatProgressText(context, progress).contains("kedaluwarsa", ignoreCase = true))
    }

    @Test
    fun runningNotificationIncludesBytePercentAndOngoingFlag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val progress = SyncProgress(
            isRunning = true,
            currentIndex = 1,
            totalCount = 3,
            currentFileName = "VID_1.mp4",
            currentBytesUploaded = 50L,
            currentBytesTotal = 100L
        )
        val text = BackupNotificationHelper.formatProgressText(context, progress)
        assertTrue(text.contains("50%"))

        val notification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = text,
            progress = 1,
            max = 3,
            isRunning = true
        )
        assertFalse((notification.flags and Notification.FLAG_ONGOING_EVENT) == 0)
        assertEquals(R.drawable.ic_stat_backup, notification.smallIcon.resId)
    }

    @Test
    fun formatProgressTextWithContextUsesLocalizedStringResources() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val uploadingWithPct = SyncProgress(
            isRunning = true,
            currentIndex = 2,
            totalCount = 5,
            currentFileName = "IMG_2.jpg",
            currentBytesUploaded = 25L,
            currentBytesTotal = 100L
        )
        assertEquals(
            "Mengunggah 2/5 (25%): IMG_2.jpg",
            BackupNotificationHelper.formatProgressText(context, uploadingWithPct)
        )

        val uploadingNoBytes = SyncProgress(
            isRunning = true,
            currentIndex = 1,
            totalCount = 4,
            currentFileName = "IMG_1.jpg"
        )
        assertEquals(
            "Mengunggah 1/4: IMG_1.jpg",
            BackupNotificationHelper.formatProgressText(context, uploadingNoBytes)
        )

        val authExpired = SyncProgress(isRunning = false, authRequired = true)
        assertEquals(
            context.getString(R.string.notif_auth_expired),
            BackupNotificationHelper.formatProgressText(context, authExpired)
        )

        val finished = SyncProgress(isRunning = false, completedCount = 3, failedCount = 1)
        assertEquals(
            "Selesai: 3 berhasil, 1 gagal",
            BackupNotificationHelper.formatProgressText(context, finished)
        )

        val stopped = SyncProgress(isRunning = false, completedCount = 2, failedCount = 0, stoppedByUser = true)
        assertEquals(
            "Dihentikan: 2 berhasil, 0 gagal",
            BackupNotificationHelper.formatProgressText(context, stopped)
        )
    }

    @Test
    fun runningNotificationHasStopActionAndFinishedDoesNotAndStopReceiverCancelsActiveBus() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runningNotification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = "Mengunggah 1/3",
            progress = 1,
            max = 3,
            isRunning = true
        )
        assertEquals(1, runningNotification.actions?.size ?: 0)
        assertEquals(context.getString(R.string.action_stop_backup), runningNotification.actions[0].title.toString())

        val stoppedNotification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = "Dihentikan: 1 berhasil, 0 gagal",
            progress = 1,
            max = 3,
            isRunning = false
        )
        assertEquals(0, stoppedNotification.actions?.size ?: 0)

        val progressBus = (context.applicationContext as BackupServiceHost).backupProgressBus()
        progressBus.resetAll()
        assertTrue(progressBus.tryAcquire())
        val job = kotlinx.coroutines.Job()
        progressBus.registerStopTarget(job)
        val stopIntent = android.content.Intent(context, BackupStopReceiver::class.java)
            .setAction(BackupStopReceiver.ACTION_STOP_USER_BACKUP)
        BackupStopReceiver().onReceive(context, stopIntent)
        assertTrue(progressBus.isStopRequested())
        assertTrue(job.isCancelled)
        progressBus.resetAll()
    }

    @Test
    fun launcherIconsAndVectorDrawablesAndIndonesianStringsResolve() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNotNull(context.getDrawable(R.mipmap.ic_launcher))
        assertNotNull(context.getDrawable(R.mipmap.ic_launcher_round))
        assertNotNull(context.getDrawable(R.drawable.ic_stat_backup))
        assertNotNull(context.getDrawable(R.drawable.ic_cloud_upload))
        assertNotNull(context.getDrawable(R.drawable.ic_delete_sweep))
        assertNotNull(context.getDrawable(R.drawable.ic_error))
        assertNotNull(context.getDrawable(R.drawable.ic_play_circle))
        assertNotNull(context.getDrawable(R.drawable.ic_stop))
        assertEquals("Pengaturan & Akun", context.getString(R.string.settings_title))
        assertEquals("Progres Backup Foto", context.getString(R.string.notif_channel_name))
    }
}
