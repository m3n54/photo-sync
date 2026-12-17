package com.m3n54.photosync.service

import android.app.Application
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BackupForegroundServiceTest {

    private lateinit var app: Application

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        BackupProgressBus.resetAll()
    }

    @After
    fun teardown() {
        BackupProgressBus.resetAll()
    }

    @Test
    fun secondOnStartCommandWhileActiveDoesNotStopServiceAndStopsWithLatestStartIdOnCompletion() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val allowFinish = CompletableDeferred<Unit>()
        var executionCount = 0

        service.dispatcher = StandardTestDispatcher(testScheduler)
        service.syncExecutor = { _, onBeforeCoordinator ->
            executionCount++
            onBeforeCoordinator()
            try {
                allowFinish.await()
            } finally {
                withContext(NonCancellable) {
                    BackupProgressBus.release()
                }
            }
            true
        }

        val firstIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(101L))
        service.onStartCommand(firstIntent, 0, 1)
        testScheduler.runCurrent()

        assertEquals(1, executionCount)
        assertTrue(BackupProgressBus.isSyncActive())
        assertFalse(shadowService.isStoppedBySelf)

        val secondIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(202L))
        service.onStartCommand(secondIntent, 0, 2)
        testScheduler.runCurrent()

        assertEquals(1, executionCount)
        assertTrue(BackupProgressBus.isSyncActive())
        assertFalse(shadowService.isStoppedBySelf)

        allowFinish.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertFalse(BackupProgressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun actionStopBeforeSyncRunCoordinatorExecutesReleasesBackupProgressBus() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        var handedOffReached = false

        service.dispatcher = StandardTestDispatcher(testScheduler)
        service.syncExecutor = { _, onBeforeCoordinator ->
            CompletableDeferred<Unit>().await()
            handedOffReached = true
            onBeforeCoordinator()
            true
        }

        val startIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(101L))
        service.onStartCommand(startIntent, 0, 1)
        testScheduler.runCurrent()

        assertTrue(BackupProgressBus.isSyncActive())
        assertFalse(handedOffReached)

        val stopIntent = Intent(app, BackupForegroundService::class.java)
            .setAction("com.m3n54.photosync.action.STOP_BACKUP")
        service.onStartCommand(stopIntent, 0, 2)
        testScheduler.advanceUntilIdle()

        assertFalse(handedOffReached)
        assertFalse(BackupProgressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun onTimeoutWaitsForCoordinatorCleanupInsteadOfPrematureBusRelease() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val cleanupGate = CompletableDeferred<Unit>()

        service.dispatcher = StandardTestDispatcher(testScheduler)
        service.syncExecutor = { _, onBeforeCoordinator ->
            onBeforeCoordinator()
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate.await()
                    BackupProgressBus.release()
                }
            }
            true
        }

        val startIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(101L))
        service.onStartCommand(startIntent, 0, 1)
        testScheduler.runCurrent()
        assertTrue(BackupProgressBus.isSyncActive())

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()
        // Bus remains held until NonCancellable cleanup finishes (no premature synchronous release).
        assertTrue(BackupProgressBus.isSyncActive())
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(1, shadowService.stopSelfId)

        cleanupGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(BackupProgressBus.isSyncActive())
    }

    @Test
    fun onTimeoutAfterSecondIntentUsesLatestStartIdAndIgnoresStaleStartId() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val cleanupGate = CompletableDeferred<Unit>()

        service.dispatcher = StandardTestDispatcher(testScheduler)
        service.syncExecutor = { _, onBeforeCoordinator ->
            onBeforeCoordinator()
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate.await()
                    BackupProgressBus.release()
                }
            }
            true
        }

        val firstIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(101L))
        service.onStartCommand(firstIntent, 0, 1)
        testScheduler.runCurrent()

        val secondIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(202L))
        service.onStartCommand(secondIntent, 0, 2)
        testScheduler.runCurrent()

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()

        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)

        cleanupGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(BackupProgressBus.isSyncActive())
    }

    @Test
    fun secondOnStartCommandAfterOnTimeoutIsNotStoppedByOldJobFinally() = runTest {
        val service = Robolectric.buildService(BackupForegroundService::class.java).create().get()
        val shadowService = Shadows.shadowOf(service)
        val firstCleanupGate = CompletableDeferred<Unit>()
        val secondFinishGate = CompletableDeferred<Unit>()
        var runCount = 0

        service.dispatcher = StandardTestDispatcher(testScheduler)
        service.syncExecutor = { _, onBeforeCoordinator ->
            val currentRun = ++runCount
            onBeforeCoordinator()
            if (currentRun == 1) {
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    withContext(NonCancellable) {
                        firstCleanupGate.await()
                        BackupProgressBus.release()
                    }
                }
            } else {
                try {
                    secondFinishGate.await()
                } finally {
                    withContext(NonCancellable) {
                        BackupProgressBus.release()
                    }
                }
            }
            true
        }

        val firstIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(101L))
        service.onStartCommand(firstIntent, 0, 1)
        testScheduler.runCurrent()

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        testScheduler.runCurrent()
        assertEquals(1, shadowService.stopSelfId)

        // Release bus so second intent can acquire it while first job's finally hasn't finished yet.
        firstCleanupGate.complete(Unit)
        testScheduler.runCurrent()

        val secondIntent = Intent(app, BackupForegroundService::class.java)
            .putExtra("extra_media_ids", longArrayOf(202L))
        service.onStartCommand(secondIntent, 0, 2)
        testScheduler.runCurrent()

        assertEquals(2, runCount)
        assertTrue(BackupProgressBus.isSyncActive())

        secondFinishGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(BackupProgressBus.isSyncActive())
        assertEquals(2, shadowService.stopSelfId)
    }
}
