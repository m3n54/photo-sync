package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.m3n54.photosync.R
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.BackupAlbumTarget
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
    private val lastWakeLockRenewElapsedMs = AtomicLong(0L)
    private val stateLock = Any()

    private fun serviceHost(): BackupServiceHost = applicationContext as BackupServiceHost

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(stateLock) {
            latestStartId.set(startId)
            val host = serviceHost()
            val progressBus = host.backupProgressBus()

            if (intent?.action == ACTION_STOP) {
                progressBus.requestStop()
                val runningJob = activeJob.get()
                if (runningJob != null && !runningJob.isCompleted) {
                    // Wait for the job's finally block to finish NonCancellable cleanup and release locks.
                    runningJob.cancel()
                } else {
                    activeJob.set(null)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(latestStartId.get())
                }
                return START_NOT_STICKY
            }

            val requestId = intent?.getLongExtra(EXTRA_REQUEST_ID, -1L) ?: -1L
            val pendingRequest = if (requestId >= 0L) pendingRequests.remove(requestId) else null
            val targetIds = pendingRequest?.mediaIds.orEmpty()
            val albumTarget = pendingRequest?.albumTarget ?: BackupAlbumTarget.MatchLocalFolder

            if (activeJob.get()?.let { !it.isCompleted } == true) {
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
                progressBus.tryAcquireForBackup(initialTotalCount = targetIds.size)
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

            val runner = host.backupServiceRunner()
            var ranNonEmptyQueue = false
            val handedOff = AtomicBoolean(false)
            lateinit var job: Job
            job = scope.launch(runner.dispatcher, start = CoroutineStart.LAZY) {
                val wakeLock = acquireWakeLock()
                val wifiLock = acquireWifiLock()
                try {
                    ranNonEmptyQueue = runner.execute(
                        targetIds = targetIds,
                        acquiredGeneration = acquiredGeneration,
                        albumTarget = albumTarget,
                        onBeforeCoordinator = { handedOff.set(true) },
                        onRunningProgress = { renewWakeLockIfDue(wakeLock) }
                    )
                } finally {
                    progressBus.clearStopTarget(job)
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
            progressBus.registerStopTarget(job)
            job.invokeOnCompletion {
                synchronized(stateLock) {
                    activeJob.compareAndSet(job, null)
                }
                if (!handedOff.get()) {
                    progressBus.releaseIfGeneration(acquiredGeneration)
                }
            }
            val started = job.start()
            if (!started) {
                progressBus.clearStopTarget(job)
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
            val progress = serviceHost().backupProgressBus().progress.value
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
                lastWakeLockRenewElapsedMs.set(SystemClock.elapsedRealtime())
            }
        }.getOrNull()
    }

    private fun renewWakeLockIfDue(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        val now = SystemClock.elapsedRealtime()
        val last = lastWakeLockRenewElapsedMs.get()
        if (now - last < WAKELOCK_RENEW_INTERVAL_MS) return
        if (!lastWakeLockRenewElapsedMs.compareAndSet(last, now)) return
        runCatching {
            if (wakeLock.isHeld) {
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
        internal const val EXTRA_REQUEST_ID = "extra_request_id"
        internal const val ACTION_STOP = "com.m3n54.photosync.action.STOP_BACKUP"
        private const val TRANSIENT_NOTIFICATION_ID = 1003
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 10L * 60L * 1000L
        internal const val MAX_QUEUED_REQUESTS = 8

        internal data class PendingBackupRequest(
            val mediaIds: Set<Long>,
            val albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder
        )

        private val requestIdGenerator = AtomicLong(1L)
        private val pendingRequests = ConcurrentHashMap<Long, PendingBackupRequest>()

        fun startBackup(
            context: Context,
            mediaIds: List<Long>,
            albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder
        ) {
            if (mediaIds.isEmpty()) return
            enqueueAndStart(context, mediaIds.toSet(), albumTarget)
        }

        internal fun enqueueRequestForIntent(
            context: Context,
            targetSet: Set<Long>,
            albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder
        ): Pair<Long, Intent> {
            while (pendingRequests.size >= MAX_QUEUED_REQUESTS) {
                val oldestKey = pendingRequests.keys.minOrNull() ?: break
                pendingRequests.remove(oldestKey)
            }
            val reqId = requestIdGenerator.getAndIncrement()
            pendingRequests[reqId] = PendingBackupRequest(targetSet, albumTarget)
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_REQUEST_ID, reqId)
            return reqId to intent
        }

        internal fun pendingRequestCount(): Int = pendingRequests.size

        internal fun clearPendingRequests() {
            pendingRequests.clear()
        }

        private fun enqueueAndStart(
            context: Context,
            targetSet: Set<Long>,
            albumTarget: BackupAlbumTarget
        ) {
            val (reqId, intent) = enqueueRequestForIntent(context, targetSet, albumTarget)
            try {
                val component = context.startForegroundService(intent)
                if (component == null) {
                    pendingRequests.remove(reqId)
                }
            } catch (err: Exception) {
                pendingRequests.remove(reqId)
                throw err
            }
        }

        fun stopBackup(context: Context) {
            (context.applicationContext as? BackupServiceHost)?.backupProgressBus()?.requestStop()
            val intent = Intent(context, BackupForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        private val backgroundStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun stopActiveUserBackup(context: Context) {
            val appContext = context.applicationContext
            val bus = (appContext as? BackupServiceHost)?.backupProgressBus()
            val wasActive = bus?.isSyncActive() == true
            bus?.requestStop()
            backgroundStopScope.launch {
                runCatching {
                    AutoBackupScheduler.cancelOneTime(appContext)
                }
            }
            if (!wasActive) {
                BackupNotificationHelper.cancelNotification(appContext)
            }
        }
    }
}
