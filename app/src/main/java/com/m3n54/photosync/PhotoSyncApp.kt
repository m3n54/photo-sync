package com.m3n54.photosync

import android.app.Application
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.service.AutoBackupScheduler

class PhotoSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val settings = SyncPreferencesStore.getInstance(this).currentSettings()
        if (settings.autoBackupEnabled) {
            AutoBackupScheduler.syncSchedule(this, settings)
        }
    }
}
