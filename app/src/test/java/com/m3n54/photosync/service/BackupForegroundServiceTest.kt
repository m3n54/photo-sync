package com.m3n54.photosync.service

import android.app.Application
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.BackupAlbumTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

class FakeBackupHostApplication : Application(), BackupServiceHost {
    var progressBus: BackupProgressBus = BackupProgressBus()
    var runner: BackupServiceRunner = object : BackupServiceRunner {
        override val dispatcher: CoroutineDispatcher = Dispatchers.IO
        override suspend fun execute(
            targetIds: Set<Long>,
            acquiredGeneration: Long,
            albumTarget: BackupAlbumTarget,
            requestedEpoch: Long?,
            onBeforeCoordinator: () -> Unit,
            onRunningProgress: () -> Unit
        ): Boolean = false
    }

    override fun backupProgressBus(): BackupProgressBus = progressBus
    override fun backupServiceRunner(): BackupServiceRunner = runner
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = FakeBackupHostApplication::class)
class BackupForegroundServiceTest {

    private lateinit var app: FakeBackupHostApplication
    private lateinit var progressBus: BackupProgressBus

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        progressBus = BackupProgressBus()
        app.progressBus = progressBus
        BackupForegroundService.clearPendingRequests()
    }

    @After
    fun teardown() {
        BackupForegroundService.clearPendingRequests()
        progressBus.resetAll()
    }

    private fun startIntentFor(
        ids: Set<Long>,
        albumTarget: BackupAlbumTarget = BackupAlbumTarget.MatchLocalFolder
    ): Intent = BackupForegroundService.enqueueRequestForIntent(app, ids, albumTarget).second

    private fun installRunner(
        dispatcher: CoroutineDispatcher,
        block: suspend (targetIds: Set<Long>, onBeforeCoordinator: () -> Unit) -> Boolean
    ) {
        app.runner = object : BackupServiceRunner {
            override val dispatcher: CoroutineDispatcher = dispatcher
            override suspend fun execute(
                targetIds: Set<Long>,
                acquiredGeneration: Long,
                albumTarget: BackupAlbumTarget,
                requestedEpoch: Long?,
                onBeforeCoordinator: () -> Unit,
                onRunningProgress: () -> Unit
            ): Boolean = block(targetIds, onBeforeCoordinator)
        }
    }

    @Test
    fun secondOnStartCommandWhileActiveDoesNotStopServiceAndStopsWithLatestStartIdOnCompletion() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val allowFinish = CompletableDeferred<Unit>()
        var executionCount = 0

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            executionCount++
            onBeforeCoordinator()
            try {
                allowFinish.await()
            } finally {
                withContext(NonCancellable) {
                    progressBus.release()
                }
            }
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()

        assertEquals(1, executionCount)
        assertTrue(progressBus.isSyncActive())
        assertFalse(shadowService.isStoppedBySelf)

        service.onStartCommand(startIntentFor(setOf(202L)), 0, 2)
        testScheduler.runCurrent()

        assertEquals(1, executionCount)
        assertTrue(progressBus.isSyncActive())
        assertFalse(shadowService.isStoppedBySelf)

        allowFinish.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertFalse(progressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun actionStopBeforeSyncRunCoordinatorExecutesReleasesBackupProgressBus() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        var handedOffReached = false

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            CompletableDeferred<Unit>().await()
            handedOffReached = true
            onBeforeCoordinator()
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()

        assertTrue(progressBus.isSyncActive())
        assertFalse(handedOffReached)

        val stopIntent = Intent(app, BackupForegroundService::class.java)
            .setAction(BackupForegroundService.ACTION_STOP)
        service.onStartCommand(stopIntent, 0, 2)
        testScheduler.advanceUntilIdle()

        assertFalse(handedOffReached)
        assertFalse(progressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun duplicateActionStopWhileCancellingDoesNotStopForegroundBeforeCleanupFinishes() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val cleanupGate = CompletableDeferred<Unit>()

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            onBeforeCoordinator()
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate.await()
                    progressBus.release()
                }
            }
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()

        val stopIntent = Intent(app, BackupForegroundService::class.java)
            .setAction(BackupForegroundService.ACTION_STOP)
        // First ACTION_STOP moves job into Cancelling state (isActive=false, isCompleted=false).
        service.onStartCommand(stopIntent, 0, 2)
        testScheduler.runCurrent()
        assertFalse(shadowService.isStoppedBySelf)

        // Second ACTION_STOP while still in NonCancellable cleanup must NOT stop service early.
        service.onStartCommand(stopIntent, 0, 3)
        testScheduler.runCurrent()
        assertFalse(shadowService.isStoppedBySelf)
        assertTrue(progressBus.isSyncActive())

        cleanupGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(progressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(3, shadowService.stopSelfId)
    }

    @Test
    fun enqueueRequestEvictsOnlyOldestEntryWhenAtCapacity() {
        val max = BackupForegroundService.MAX_QUEUED_REQUESTS
        val intents = (1L..(max + 2L)).map { id ->
            BackupForegroundService.enqueueRequestForIntent(app, setOf(id))
        }
        assertEquals(max, BackupForegroundService.pendingRequestCount())
        // Newest requests must still be queued while oldest two were evicted.
        val newestReqId = intents.last().first
        assertTrue(newestReqId > intents.first().first)
    }

    @Test
    fun onTimeoutWaitsForCoordinatorCleanupInsteadOfPrematureBusRelease() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val cleanupGate = CompletableDeferred<Unit>()

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            onBeforeCoordinator()
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate.await()
                    progressBus.release()
                }
            }
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()
        assertTrue(progressBus.isSyncActive())

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()
        assertTrue(progressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(1, shadowService.stopSelfId)

        cleanupGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(progressBus.isSyncActive())
    }

    @Test
    fun onTimeoutAfterSecondIntentUsesLatestStartIdAndIgnoresStaleStartId() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val cleanupGate = CompletableDeferred<Unit>()

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            onBeforeCoordinator()
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate.await()
                    progressBus.release()
                }
            }
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()

        service.onStartCommand(startIntentFor(setOf(202L)), 0, 2)
        testScheduler.runCurrent()

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()

        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)

        cleanupGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(progressBus.isSyncActive())
    }

    @Test
    fun secondOnStartCommandAfterOnTimeoutIsNotStoppedByOldJobFinally() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val firstCleanupGate = CompletableDeferred<Unit>()
        val secondFinishGate = CompletableDeferred<Unit>()
        var runCount = 0

        installRunner(StandardTestDispatcher(testScheduler)) { _, onBeforeCoordinator ->
            val currentRun = ++runCount
            onBeforeCoordinator()
            if (currentRun == 1) {
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    withContext(NonCancellable) {
                        firstCleanupGate.await()
                        progressBus.release()
                    }
                }
            } else {
                try {
                    secondFinishGate.await()
                } finally {
                    withContext(NonCancellable) {
                        progressBus.release()
                    }
                }
            }
            true
        }

        service.onStartCommand(startIntentFor(setOf(101L)), 0, 1)
        testScheduler.runCurrent()

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()
        assertEquals(1, shadowService.stopSelfId)

        firstCleanupGate.complete(Unit)
        testScheduler.runCurrent()

        service.onStartCommand(startIntentFor(setOf(202L)), 0, 2)
        testScheduler.runCurrent()

        assertEquals(2, runCount)
        assertTrue(progressBus.isSyncActive())

        secondFinishGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(progressBus.isSyncActive())
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun onStartCommandForwardsCustomAlbumTargetToRunner() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        var receivedTarget: BackupAlbumTarget? = null
        var receivedIds: Set<Long> = emptySet()

        app.runner = object : BackupServiceRunner {
            override val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
            override suspend fun execute(
                targetIds: Set<Long>,
                acquiredGeneration: Long,
                albumTarget: BackupAlbumTarget,
                requestedEpoch: Long?,
                onBeforeCoordinator: () -> Unit,
                onRunningProgress: () -> Unit
            ): Boolean {
                receivedIds = targetIds
                receivedTarget = albumTarget
                onBeforeCoordinator()
                progressBus.releaseIfGeneration(acquiredGeneration)
                return true
            }
        }

        val customTarget = BackupAlbumTarget.CustomAlbum("Liburan Bali")
        service.onStartCommand(startIntentFor(setOf(7L, 8L), customTarget), 0, 1)
        testScheduler.advanceUntilIdle()

        assertEquals(setOf(7L, 8L), receivedIds)
        assertEquals(customTarget, receivedTarget)
    }
}
