package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class BackupProgressBus {
    private val lock = Any()
    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    private val active = AtomicBoolean(false)
    private val activeFlow = MutableStateFlow(false)
    private val stopRequested = AtomicBoolean(false)
    private val generation = AtomicLong(0L)
    private var activeJob: Job? = null

    fun currentGeneration(): Long = generation.get()

    fun isStopRequested(): Boolean = stopRequested.get()

    internal fun tryAcquire(): Boolean = tryAcquireGeneration() != null

    fun tryAcquireGeneration(): Long? = acquireLocked(markRunning = false, initialTotalCount = 0)

    fun tryAcquireForBackup(initialTotalCount: Int = 0): Long? =
        acquireLocked(markRunning = true, initialTotalCount = initialTotalCount)

    private fun acquireLocked(markRunning: Boolean, initialTotalCount: Int): Long? = synchronized(lock) {
        val acquired = active.compareAndSet(false, true)
        if (acquired) {
            stopRequested.set(false)
            activeFlow.value = true
            val gen = generation.incrementAndGet()
            if (markRunning) {
                _progress.value = SyncProgress(
                    isRunning = true,
                    totalCount = initialTotalCount.coerceAtLeast(0)
                )
            }
            gen
        } else {
            null
        }
    }

    fun registerStopTarget(job: Job) {
        val shouldCancel = synchronized(lock) {
            activeJob = job
            stopRequested.get()
        }
        if (shouldCancel) {
            job.cancel(CancellationException("Backup dihentikan oleh pengguna"))
        }
    }

    fun clearStopTarget(job: Job) {
        synchronized(lock) {
            if (activeJob === job) {
                activeJob = null
            }
        }
    }

    fun requestStop() {
        val jobToCancel = synchronized(lock) {
            stopRequested.set(true)
            activeJob
        }
        jobToCancel?.cancel(CancellationException("Backup dihentikan oleh pengguna"))
    }

    internal fun release() {
        synchronized(lock) {
            _progress.update { current ->
                if (current.isRunning) current.copy(isRunning = false, currentFileName = "")
                else current
            }
            activeJob = null
            active.set(false)
            activeFlow.value = false
        }
    }

    fun releaseIfGeneration(expectedGeneration: Long) {
        synchronized(lock) {
            if (generation.get() == expectedGeneration) {
                _progress.update { current ->
                    if (current.isRunning) current.copy(isRunning = false, currentFileName = "")
                    else current
                }
                activeJob = null
                active.set(false)
                activeFlow.value = false
            }
        }
    }

    fun isSyncActive(): Boolean = active.get()

    suspend fun awaitIdle(timeoutMs: Long = 2_000L): Boolean {
        if (!isSyncActive()) return true
        return withTimeoutOrNull(timeoutMs) {
            activeFlow.first { !it }
            true
        } ?: false
    }

    internal fun update(value: SyncProgress) {
        synchronized(lock) {
            _progress.value = value
        }
    }

    fun updateIfGeneration(expectedGeneration: Long, value: SyncProgress): Boolean = synchronized(lock) {
        if (generation.get() == expectedGeneration) {
            _progress.value = value
            true
        } else {
            false
        }
    }

    fun clearSummary() {
        synchronized(lock) {
            _progress.update { current ->
                if (!current.isRunning) SyncProgress() else current
            }
        }
    }

    fun resetAll() {
        synchronized(lock) {
            generation.incrementAndGet()
            stopRequested.set(false)
            activeJob = null
            active.set(false)
            activeFlow.value = false
            _progress.value = SyncProgress()
        }
    }
}
