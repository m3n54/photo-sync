package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BackupProgressBusTest {

    private lateinit var bus: BackupProgressBus

    @Before
    fun setup() {
        bus = BackupProgressBus()
    }

    @Test
    fun releaseAlwaysClearsIsRunningFlagEvenAfterAbnormalTermination() {
        assertTrue(bus.tryAcquire())
        assertFalse(bus.tryAcquire())

        bus.update(
            SyncProgress(isRunning = true, currentIndex = 2, totalCount = 5, currentFileName = "a.jpg")
        )
        assertTrue(bus.progress.value.isRunning)

        bus.release()
        assertFalse(bus.isSyncActive())
        assertFalse(bus.progress.value.isRunning)
    }

    @Test
    fun requestStopCancelsRegisteredJobAndResetsOnNextAcquire() = runTest {
        assertTrue(bus.tryAcquire())
        val job = Job()
        bus.registerStopTarget(job)
        assertFalse(bus.isStopRequested())
        assertFalse(job.isCancelled)

        bus.requestStop()
        assertTrue(bus.isStopRequested())
        assertTrue(job.isCancelled)

        val lateJob = Job()
        bus.registerStopTarget(lateJob)
        assertTrue(lateJob.isCancelled)

        bus.release()
        assertTrue(bus.tryAcquire())
        assertFalse(bus.isStopRequested())
    }

    @Test
    fun tryAcquireGenerationIncrementsUniquelyAndGuardsReleaseAndUpdate() {
        val gen1 = bus.tryAcquireGeneration()!!
        assertTrue(bus.updateIfGeneration(gen1, SyncProgress(isRunning = true, totalCount = 3)))
        assertFalse(bus.updateIfGeneration(gen1 - 1, SyncProgress(isRunning = false, totalCount = 99)))
        assertTrue(bus.progress.value.isRunning)

        bus.releaseIfGeneration(gen1 - 1)
        assertTrue(bus.isSyncActive())

        bus.releaseIfGeneration(gen1)
        assertFalse(bus.isSyncActive())

        val gen2 = bus.tryAcquireGeneration()!!
        assertTrue(gen2 > gen1)
        bus.clearSummary()
        assertFalse(bus.progress.value.isRunning)
        bus.releaseIfGeneration(gen2)
    }

    @Test
    fun clearSummaryDoesNotOverwriteRunningProgress() {
        val gen = bus.tryAcquireGeneration()!!
        val running = SyncProgress(isRunning = true, currentIndex = 1, totalCount = 4)
        assertTrue(bus.updateIfGeneration(gen, running))
        bus.clearSummary()
        assertTrue(bus.progress.value.isRunning)
        bus.releaseIfGeneration(gen)
        bus.clearSummary()
        assertFalse(bus.progress.value.isRunning)
        assertTrue(bus.progress.value.totalCount == 0)
    }

    @Test
    fun tryAcquireForBackupMarksIsRunningImmediately() {
        val gen = bus.tryAcquireForBackup(initialTotalCount = 12)!!
        assertTrue(bus.isSyncActive())
        assertTrue(bus.progress.value.isRunning)
        assertTrue(bus.progress.value.totalCount == 12)

        bus.releaseIfGeneration(gen)
        assertFalse(bus.isSyncActive())
        assertFalse(bus.progress.value.isRunning)
    }
}
