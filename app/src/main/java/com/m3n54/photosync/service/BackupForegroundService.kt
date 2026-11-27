package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.SyncEngineFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BackupForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        BackupNotificationHelper.createChannel(this)
        val initialNotification = BackupNotificationHelper.buildProgressNotification(
            context = this,
            text = "Menyiapkan backup...",
            progress = 0,
            max = targetIds.size
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                BackupNotificationHelper.NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(BackupNotificationHelper.NOTIFICATION_ID, initialNotification)
        }

        if (targetIds.isEmpty() || !BackupProgressBus.tryAcquire()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        scope.launch {
            try {
                val engine = SyncEngineFactory.create(applicationContext)
                val allMedia = MediaStoreRepository(contentResolver).loadAllMedia()
                val queue = allMedia.filter { it.mediaStoreId in targetIds }

                engine.syncItems(queue) { progress ->
                    BackupProgressBus.update(progress)
                    BackupNotificationHelper.notifyProgressIfPermitted(applicationContext, progress)
                }
            } finally {
                BackupProgressBus.release()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"

        fun startBackup(context: Context, mediaIds: LongArray) {
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }
    }
}
