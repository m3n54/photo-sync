package com.m3n54.photosync.service

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
            text = BackupNotificationHelper.formatProgressText(progress),
            progress = progress.currentIndex,
            max = progress.totalCount,
            isRunning = progress.isRunning
        )

        assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull(notification.contentIntent)
        assertTrue(BackupNotificationHelper.formatProgressText(progress).contains("kedaluwarsa", ignoreCase = true))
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
        val text = BackupNotificationHelper.formatProgressText(progress)
        assertTrue(text.contains("50%"))

        val notification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = text,
            progress = 1,
            max = 3,
            isRunning = true
        )
        assertFalse((notification.flags and Notification.FLAG_ONGOING_EVENT) == 0)
    }
}
