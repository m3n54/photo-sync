package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BackupForegroundService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val activeJob = AtomicReference<Job?>(null)
    private val latestStartId = AtomicInteger(0)

    internal var dispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var syncExecutor: (suspend (targetIds: Set<Long>, onBeforeCoordinator: () -> Unit) -> Boolean)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId.set(startId)

        if (intent?.action == ACTION_STOP) {
            activeJob.getAndSet(null)?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(latestStartId.get())
            return START_NOT_STICKY
        }

        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        if (activeJob.get()?.isActive == true) {
            // Do not disturb active sync notification or call stopSelf(latestStartId)
            return START_NOT_STICKY
        }

        BackupNotificationHelper.createChannel(this)
        val initialNotification = BackupNotificationHelper.buildProgressNotification(
            context = this,
            text = "Menyiapkan backup...",
            progress = 0,
            max = targetIds.size,
            isRunning = true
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
            val behavior = if (targetIds.isEmpty()) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH
            stopForeground(behavior)
            stopSelf(latestStartId.get())
            return START_NOT_STICKY
        }

        var ranNonEmptyQueue = false
        val handedOff = AtomicBoolean(false)
        lateinit var job: Job
        job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            val wakeLock = acquireWakeLock()
            val wifiLock = acquireWifiLock()
            var localAuthManager: GoogleAuthManager? = null
            try {
                val customExecutor = syncExecutor
                if (customExecutor != null) {
                    ranNonEmptyQueue = customExecutor(targetIds) {
                        handedOff.set(true)
                    }
                } else {
                    val app = applicationContext
                    val db = SyncDatabase.getInstance(app)
                    val okHttp = OkHttpClient.Builder()
                        .connectTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(180, TimeUnit.SECONDS)
                        .readTimeout(300, TimeUnit.SECONDS)
                        .build()
                    val authManager = GoogleAuthManager(app, EncryptedAuthStore(app), okHttp)
                    localAuthManager = authManager
                    val apiClient = PhotosApiClient(okHttp, app.contentResolver)
                    val coordinator = SyncRunCoordinator(
                        appContext = app,
                        tokenProvider = authManager,
                        syncItemDao = db.syncItemDao(),
                        folderAlbumDao = db.folderAlbumDao(),
                        apiClient = apiClient
                    )

                    val mediaRepo = MediaStoreRepository(contentResolver)
                    val selectedMedia = mediaRepo.loadMediaByIds(targetIds)
                    val index = DuplicateIndex.from(db.syncItemDao().getByIds(targetIds.toList()))
                    val queue = selectedMedia.filter {
                        !DuplicateChecker.isAlreadySynced(it.mediaStoreId, it.fingerprint, index)
                    }
                    ranNonEmptyQueue = queue.isNotEmpty()
                    handedOff.set(true)
                    coordinator.runWithExistingLock(queue)
                }
            } finally {
                activeJob.compareAndSet(job, null)
                localAuthManager?.dispose()
                runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                val shouldRemoveNotif = !ranNonEmptyQueue ||
                    !MediaPermissionsHelper.hasNotificationPermission(applicationContext)
                stopForeground(if (shouldRemoveNotif) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
                stopSelf(latestStartId.get())
            }
        }
        activeJob.set(job)
        job.invokeOnCompletion {
            activeJob.compareAndSet(job, null)
            if (!handedOff.get()) {
                BackupProgressBus.release()
            }
        }
        job.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeJob.getAndSet(null)?.cancel()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf(startId)
    }

    override fun onDestroy() {
        activeJob.getAndSet(null)?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java)
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoSync:BackupWakeLock").apply {
                setReferenceCounted(false)
                acquire(30L * 60L * 1000L)
            }
        }.getOrNull()
    }

    private fun acquireWifiLock(): WifiManager.WifiLock? {
        return runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(mode, "PhotoSync:BackupWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    companion object {
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"
        private const val ACTION_STOP = "com.m3n54.photosync.action.STOP_BACKUP"

        fun startBackup(context: Context, mediaIds: LongArray) {
            if (mediaIds.isEmpty()) return
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }

        fun stopBackup(context: Context) {
            val intent = Intent(context, BackupForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
