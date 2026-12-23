package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.work.WorkManager
import com.m3n54.photosync.PhotoSyncApp
import com.m3n54.photosync.R
import com.m3n54.photosync.data.media.MediaPermissionsHelper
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class BackupForegroundService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val activeJob = AtomicReference<Job?>(null)
    private val latestStartId = AtomicInteger(0)
    private val stateLock = Any()

    internal var dispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var syncExecutor: (suspend (targetIds: Set<Long>, onBeforeCoordinator: () -> Unit) -> Boolean)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(stateLock) {
            latestStartId.set(startId)

            if (intent?.action == ACTION_STOP) {
                BackupProgressBus.requestStop()
                val runningJob = activeJob.get()
                if (runningJob != null && runningJob.isActive) {
                    // Let the job's finally block finish NonCancellable cleanup, release locks,
                    // then stopForeground and stopSelf(latestStartId).
                    runningJob.cancel()
                } else {
                    activeJob.set(null)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(latestStartId.get())
                }
                return START_NOT_STICKY
            }

            val requestId = intent?.getLongExtra(EXTRA_REQUEST_ID, -1L) ?: -1L
            val queuedIds = if (requestId >= 0L) pendingRequests.remove(requestId) else null
            val targetIds = queuedIds
                ?: intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()

            if (activeJob.get()?.isActive == true) {
                // Do not disturb active sync notification or call stopSelf(latestStartId)
                return START_NOT_STICKY
            }

            BackupNotificationHelper.createChannel(this)
            val initialNotification = BackupNotificationHelper.buildProgressNotification(
                context = this,
                text = getString(R.string.notif_preparing),
                progress = 0,
                max = targetIds.size,
                isRunning = true
            )
            val acquiredGeneration = if (targetIds.isEmpty()) {
                null
            } else {
                BackupProgressBus.tryAcquireForBackup(initialTotalCount = targetIds.size)
            }
            val notifId = if (acquiredGeneration != null) {
                BackupNotificationHelper.NOTIFICATION_ID
            } else {
                TRANSIENT_NOTIFICATION_ID
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    notifId,
                    initialNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(notifId, initialNotification)
            }

            if (acquiredGeneration == null) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId.get())
                return START_NOT_STICKY
            }

            var ranNonEmptyQueue = false
            val handedOff = AtomicBoolean(false)
            lateinit var job: Job
            job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                val wakeLock = acquireWakeLock()
                val wifiLock = acquireWifiLock()
                try {
                    val customExecutor = syncExecutor
                    if (customExecutor != null) {
                        ranNonEmptyQueue = customExecutor(targetIds) {
                            handedOff.set(true)
                        }
                    } else {
                        val container = (applicationContext as PhotoSyncApp).container
                        container.accountDataCleaner.awaitStartupClean()
                        val expectedEpoch = container.authManager.currentEpoch()
                        val selectedMedia = container.mediaRepo.loadMediaByIds(targetIds)
                        if (container.authManager.currentEpoch() != expectedEpoch ||
                            BackupProgressBus.currentGeneration() != acquiredGeneration
                        ) {
                            return@launch
                        }
                        val dao = container.database.syncItemDao()
                        val index = DuplicateIndex.from(
                            records = dao.getByIds(targetIds.toList()),
                            extraSyncedBucketFingerprints = dao.getSyncedBucketFingerprints()
                        )
                        val queue = selectedMedia.filter {
                            !DuplicateChecker.isAlreadySynced(it, index)
                        }
                        val coordinator = container.syncRunCoordinator
                        ranNonEmptyQueue = queue.isNotEmpty()
                        handedOff.set(true)
                        coordinator.runWithExistingLock(
                            queue = queue,
                            expectedEpoch = expectedEpoch,
                            expectedBusGeneration = acquiredGeneration,
                            onProgressUpdate = { progress ->
                                if (progress.isRunning) {
                                    renewWakeLock(wakeLock)
                                }
                            }
                        )
                    }
                } finally {
                    BackupProgressBus.clearStopTarget(job)
                    runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                    runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                    synchronized(stateLock) {
                        if (activeJob.compareAndSet(job, null)) {
                            val shouldRemoveNotif = !ranNonEmptyQueue ||
                                !MediaPermissionsHelper.hasNotificationPermission(applicationContext)
                            stopForeground(if (shouldRemoveNotif) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
                            stopSelf(latestStartId.get())
                        }
                    }
                }
            }
            activeJob.set(job)
            BackupProgressBus.registerStopTarget(job)
            job.invokeOnCompletion {
                synchronized(stateLock) {
                    activeJob.compareAndSet(job, null)
                }
                if (!handedOff.get()) {
                    BackupProgressBus.releaseIfGeneration(acquiredGeneration)
                }
            }
            val started = job.start()
            if (!started) {
                BackupProgressBus.clearStopTarget(job)
                activeJob.compareAndSet(job, null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId.get())
            }
            return START_NOT_STICKY
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(stateLock) {
            activeJob.getAndSet(null)?.cancel()
            val progress = BackupProgressBus.progress.value
            val behavior = if (progress.isRunning) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH
            stopForeground(behavior)
            stopSelf(latestStartId.get())
        }
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            activeJob.getAndSet(null)?.cancel()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java)
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoSync:BackupWakeLock").apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        }.getOrNull()
    }

    private fun renewWakeLock(wakeLock: PowerManager.WakeLock?) {
        runCatching {
            if (wakeLock != null && wakeLock.isHeld) {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS)
            }
        }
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
        private const val EXTRA_REQUEST_ID = "extra_request_id"
        private const val ACTION_STOP = "com.m3n54.photosync.action.STOP_BACKUP"
        private const val TRANSIENT_NOTIFICATION_ID = 1003
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val MAX_QUEUED_REQUESTS = 8

        private val requestIdGenerator = AtomicLong(1L)
        private val pendingRequests = ConcurrentHashMap<Long, Set<Long>>()

        fun startBackup(context: Context, mediaIds: List<Long>) {
            if (mediaIds.isEmpty()) return
            enqueueAndStart(context, mediaIds.toSet())
        }

        fun startBackup(context: Context, mediaIds: LongArray) {
            if (mediaIds.isEmpty()) return
            enqueueAndStart(context, mediaIds.toSet())
        }

        private fun enqueueAndStart(context: Context, targetSet: Set<Long>) {
            if (pendingRequests.size >= MAX_QUEUED_REQUESTS) {
                pendingRequests.clear()
            }
            val reqId = requestIdGenerator.getAndIncrement()
            pendingRequests[reqId] = targetSet
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_REQUEST_ID, reqId)
            try {
                context.startForegroundService(intent)
            } catch (err: Exception) {
                pendingRequests.remove(reqId)
                throw err
            }
        }

        fun stopBackup(context: Context) {
            BackupProgressBus.requestStop()
            val intent = Intent(context, BackupForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        fun stopActiveUserBackup(context: Context) {
            val appContext = context.applicationContext
            val wasActive = BackupProgressBus.isSyncActive()
            BackupProgressBus.requestStop()
            runCatching {
                WorkManager.getInstance(appContext)
                    .cancelUniqueWork(AutoBackupScheduler.ONE_TIME_WORK_NAME)
            }
            if (!wasActive) {
                BackupNotificationHelper.cancelNotification(appContext)
            }
        }
    }
}
