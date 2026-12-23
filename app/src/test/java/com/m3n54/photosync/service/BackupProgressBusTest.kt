package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupProgressBusTest {

    @After
    fun cleanup() {
        BackupProgressBus.resetAll()
    }

    @Test
    fun releaseAlwaysClearsIsRunningFlagEvenAfterAbnormalTermination() {
        assertTrue(BackupProgressBus.tryAcquire())
        assertFalse(BackupProgressBus.tryAcquire())

        BackupProgressBus.update(
            SyncProgress(isRunning = true, currentIndex = 2, totalCount = 5, currentFileName = "a.jpg")
        )
        assertTrue(BackupProgressBus.progress.value.isRunning)

        BackupProgressBus.release()
        assertFalse(BackupProgressBus.isSyncActive())
        assertFalse(BackupProgressBus.progress.value.isRunning)
    }

    @Test
    fun requestStopCancelsRegisteredJobAndResetsOnNextAcquire() = runTest {
        assertTrue(BackupProgressBus.tryAcquire())
        val job = Job()
        BackupProgressBus.registerStopTarget(job)
        assertFalse(BackupProgressBus.isStopRequested())
        assertFalse(job.isCancelled)

        BackupProgressBus.requestStop()
        assertTrue(BackupProgressBus.isStopRequested())
        assertTrue(job.isCancelled)

        val lateJob = Job()
        BackupProgressBus.registerStopTarget(lateJob)
        assertTrue(lateJob.isCancelled)

        BackupProgressBus.release()
        assertTrue(BackupProgressBus.tryAcquire())
        assertFalse(BackupProgressBus.isStopRequested())
    }

    @Test
    fun tryAcquireGenerationIncrementsUniquelyAndGuardsReleaseAndUpdate() {
        val gen1 = BackupProgressBus.tryAcquireGeneration()!!
        assertTrue(BackupProgressBus.updateIfGeneration(gen1, SyncProgress(isRunning = true, totalCount = 3)))
        assertFalse(BackupProgressBus.updateIfGeneration(gen1 - 1, SyncProgress(isRunning = false, totalCount = 99)))
        assertTrue(BackupProgressBus.progress.value.isRunning)

        BackupProgressBus.releaseIfGeneration(gen1 - 1)
        assertTrue(BackupProgressBus.isSyncActive())

        BackupProgressBus.releaseIfGeneration(gen1)
        assertFalse(BackupProgressBus.isSyncActive())

        val gen2 = BackupProgressBus.tryAcquireGeneration()!!
        assertTrue(gen2 > gen1)
        BackupProgressBus.clearSummary()
        assertFalse(BackupProgressBus.progress.value.isRunning)
        BackupProgressBus.releaseIfGeneration(gen2)
    }

    @Test
    fun clearSummaryDoesNotOverwriteRunningProgress() {
        val gen = BackupProgressBus.tryAcquireGeneration()!!
        val running = SyncProgress(isRunning = true, currentIndex = 1, totalCount = 4)
        assertTrue(BackupProgressBus.updateIfGeneration(gen, running))
        BackupProgressBus.clearSummary()
        assertTrue(BackupProgressBus.progress.value.isRunning)
        BackupProgressBus.releaseIfGeneration(gen)
        BackupProgressBus.clearSummary()
        assertFalse(BackupProgressBus.progress.value.isRunning)
        assertTrue(BackupProgressBus.progress.value.totalCount == 0)
    }

    @Test
    fun tryAcquireForBackupMarksIsRunningImmediately() {
        val gen = BackupProgressBus.tryAcquireForBackup(initialTotalCount = 12)!!
        assertTrue(BackupProgressBus.isSyncActive())
        assertTrue(BackupProgressBus.progress.value.isRunning)
        assertTrue(BackupProgressBus.progress.value.totalCount == 12)

        BackupProgressBus.releaseIfGeneration(gen)
        assertFalse(BackupProgressBus.isSyncActive())
        assertFalse(BackupProgressBus.progress.value.isRunning)
    }
}
