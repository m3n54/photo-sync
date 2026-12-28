package com.m3n54.photosync.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.m3n54.photosync.data.local.SyncSettings
import java.util.concurrent.TimeUnit

object AutoBackupScheduler {
    const val PERIODIC_WORK_NAME = "auto_backup_periodic"
    const val ONE_TIME_WORK_NAME = "auto_backup_one_time"

    fun buildConstraints(settings: SyncSettings): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(
                if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            )
            .setRequiresCharging(settings.requireCharging)
            .build()
    }

    fun syncSchedule(context: Context, settings: SyncSettings) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!settings.autoBackupEnabled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }

        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(
            settings.intervalHours.coerceIn(1L, 24L),
            TimeUnit.HOURS
        )
            .setConstraints(buildConstraints(settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun enqueueImmediate(
        context: Context,
        settings: SyncSettings,
        isSyncActive: Boolean = false
    ) {
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setConstraints(buildConstraints(settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()

        val policy = if (isSyncActive) {
            ExistingWorkPolicy.KEEP
        } else {
            ExistingWorkPolicy.REPLACE
        }

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            ONE_TIME_WORK_NAME,
            policy,
            request
        )
    }

    fun cancelOneTime(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(ONE_TIME_WORK_NAME)
    }

    fun cancelAll(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(ONE_TIME_WORK_NAME)
    }
}
