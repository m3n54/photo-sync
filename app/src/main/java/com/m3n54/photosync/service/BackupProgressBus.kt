package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

object BackupProgressBus {
    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    private val active = AtomicBoolean(false)

    fun tryAcquire(): Boolean = active.compareAndSet(false, true)

    fun release() {
        _progress.update { current ->
            if (current.isRunning) current.copy(isRunning = false, currentFileName = "")
            else current
        }
        active.set(false)
    }

    fun isSyncActive(): Boolean = active.get()

    fun update(value: SyncProgress) {
        _progress.value = value
    }

    fun clearSummary() {
        if (!_progress.value.isRunning) {
            _progress.value = SyncProgress()
        }
    }

    fun resetAll() {
        active.set(false)
        _progress.value = SyncProgress()
    }
}
