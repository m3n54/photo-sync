package com.m3n54.photosync.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BackupStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_USER_BACKUP) return
        val pendingResult = goAsync()
        if (pendingResult != null) {
            BackupForegroundService.stopActiveUserBackup(context.applicationContext) {
                pendingResult.finish()
            }
        } else {
            BackupForegroundService.stopActiveUserBackup(context.applicationContext)
        }
    }

    companion object {
        const val ACTION_STOP_USER_BACKUP = "com.m3n54.photosync.action.STOP_USER_BACKUP"
    }
}
