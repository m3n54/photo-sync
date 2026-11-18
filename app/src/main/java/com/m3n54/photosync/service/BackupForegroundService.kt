package com.m3n54.photosync.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.AlbumResolver
import com.m3n54.photosync.domain.SyncEngine
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object BackupProgressBus {
    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    fun update(value: SyncProgress) {
        _progress.value = value
    }
}

class BackupForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        if (targetIds.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val initialNotification = buildNotification("Menyiapkan backup...", 0, targetIds.size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        scope.launch {
            val db = SyncDatabase.getInstance(applicationContext)
            val authManager = GoogleAuthManager(applicationContext, EncryptedAuthStore(applicationContext))
            val okHttp = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
            val apiClient = PhotosApiClient(okHttp, contentResolver)
            val resolver = AlbumResolver(db.folderAlbumDao(), apiClient)
            val engine = SyncEngine(
                tokenProvider = { block -> authManager.withFreshAccessToken(block) },
                syncItemDao = db.syncItemDao(),
                albumResolver = resolver,
                apiClient = apiClient
            )
            val allMedia = MediaStoreRepository(contentResolver).loadAllMedia()
            val queue = allMedia.filter { it.mediaStoreId in targetIds }

            engine.syncItems(queue) { progress ->
                BackupProgressBus.update(progress)
                val manager = getSystemService(NotificationManager::class.java)
                val text = if (progress.isRunning) {
                    "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
                } else if (progress.authRequired) {
                    "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
                } else {
                    "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
                }
                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification(text, progress.currentIndex, progress.totalCount)
                )
            }
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Photo Backup Progress",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, progress: Int, max: Int) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Personal Photos Sync")
            .setContentText(text)
            .setProgress(max, progress, max == 0)
            .setOngoing(progress < max)
            .build()

    companion object {
        private const val CHANNEL_ID = "backup_progress"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"

        fun startBackup(context: Context, mediaIds: LongArray) {
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }
    }
}
