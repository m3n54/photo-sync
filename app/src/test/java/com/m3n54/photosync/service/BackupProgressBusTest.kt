package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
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
}
