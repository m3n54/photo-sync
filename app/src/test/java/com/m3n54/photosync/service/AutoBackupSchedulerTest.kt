package com.m3n54.photosync.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.m3n54.photosync.data.local.SyncSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutoBackupSchedulerTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val config = Configuration.Builder().build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @Test
    fun buildsConstraintsFromSyncSettings() {
        val wifiAndCharging = AutoBackupScheduler.buildConstraints(
            SyncSettings(autoBackupEnabled = true, wifiOnly = true, requireCharging = true)
        )
        assertEquals(NetworkType.UNMETERED, wifiAndCharging.requiredNetworkType)
        assertTrue(wifiAndCharging.requiresCharging())

        val anyNetNoCharging = AutoBackupScheduler.buildConstraints(
            SyncSettings(autoBackupEnabled = true, wifiOnly = false, requireCharging = false)
        )
        assertEquals(NetworkType.CONNECTED, anyNetNoCharging.requiredNetworkType)
        assertFalse(anyNetNoCharging.requiresCharging())
    }

    @Test
    fun enqueuesAndCancelsPeriodicAutoBackupWork() {
        val wm = WorkManager.getInstance(context)

        AutoBackupScheduler.syncSchedule(
            context,
            SyncSettings(autoBackupEnabled = true, wifiOnly = true, intervalHours = 6L)
        )
        val scheduled = wm.getWorkInfosForUniqueWork(AutoBackupScheduler.PERIODIC_WORK_NAME).get()
        assertEquals(1, scheduled.size)
        assertEquals(WorkInfo.State.ENQUEUED, scheduled[0].state)

        AutoBackupScheduler.syncSchedule(
            context,
            SyncSettings(autoBackupEnabled = false)
        )
        val cancelled = wm.getWorkInfosForUniqueWork(AutoBackupScheduler.PERIODIC_WORK_NAME).get()
        assertTrue(cancelled.isEmpty() || cancelled.all { it.state == WorkInfo.State.CANCELLED })
    }
}
