package com.m3n54.photosync.data.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MediaCacheRepository(
    private val mediaStoreRepository: MediaStoreRepository,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val lock = Any()
    private val refreshScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _mediaFlow = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    val mediaFlow: StateFlow<List<LocalMediaItem>> = _mediaFlow.asStateFlow()

    @Volatile
    private var hasLoadedOnce = false
    private var inFlightRefresh: CompletableDeferred<List<LocalMediaItem>>? = null
    private var pendingForcedRefresh: CompletableDeferred<List<LocalMediaItem>>? = null

    fun clearIfUnused(forceClear: Boolean = false) {
        synchronized(lock) {
            if (inFlightRefresh == null &&
                pendingForcedRefresh == null &&
                (forceClear || _mediaFlow.subscriptionCount.value == 0)
            ) {
                _mediaFlow.value = emptyList()
                hasLoadedOnce = false
            }
        }
    }

    suspend fun refresh(force: Boolean = true): List<LocalMediaItem> {
        val targetDeferred: CompletableDeferred<List<LocalMediaItem>>
        val shouldLaunch: Boolean
        synchronized(lock) {
            if (!force && hasLoadedOnce && inFlightRefresh == null) {
                return _mediaFlow.value
            }
            val current = inFlightRefresh
            if (current != null) {
                if (force) {
                    // Guarantee a forced refresh observes a scan started at or after this call.
                    targetDeferred = pendingForcedRefresh
                        ?: CompletableDeferred<List<LocalMediaItem>>().also {
                            pendingForcedRefresh = it
                        }
                } else {
                    targetDeferred = current
                }
                shouldLaunch = false
            } else {
                targetDeferred = CompletableDeferred<List<LocalMediaItem>>().also {
                    inFlightRefresh = it
                }
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            launchScanLoop(targetDeferred)
        }
        return targetDeferred.await()
    }

    private fun launchScanLoop(initialDeferred: CompletableDeferred<List<LocalMediaItem>>) {
        refreshScope.launch {
            var currentDeferred: CompletableDeferred<List<LocalMediaItem>>? = initialDeferred
            while (currentDeferred != null) {
                val active = currentDeferred
                try {
                    val fresh = mediaStoreRepository.loadAllMedia()
                    _mediaFlow.value = fresh
                    hasLoadedOnce = true
                    active.complete(fresh)
                } catch (err: Throwable) {
                    active.completeExceptionally(err)
                }
                currentDeferred = synchronized(lock) {
                    val next = pendingForcedRefresh
                    if (next != null) {
                        pendingForcedRefresh = null
                        inFlightRefresh = next
                        next
                    } else {
                        if (inFlightRefresh === active) {
                            inFlightRefresh = null
                        }
                        null
                    }
                }
            }
        }
    }
}
