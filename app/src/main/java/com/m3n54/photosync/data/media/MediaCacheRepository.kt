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

    suspend fun refresh(force: Boolean = true): List<LocalMediaItem> {
        val targetDeferred: CompletableDeferred<List<LocalMediaItem>>
        val shouldLaunch: Boolean
        synchronized(lock) {
            if (!force && hasLoadedOnce && inFlightRefresh == null) {
                return _mediaFlow.value
            }
            val current = inFlightRefresh
            if (current != null) {
                targetDeferred = current
                shouldLaunch = false
            } else {
                targetDeferred = CompletableDeferred<List<LocalMediaItem>>().also {
                    inFlightRefresh = it
                }
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            refreshScope.launch {
                try {
                    val fresh = mediaStoreRepository.loadAllMedia()
                    _mediaFlow.value = fresh
                    hasLoadedOnce = true
                    targetDeferred.complete(fresh)
                } catch (err: Throwable) {
                    targetDeferred.completeExceptionally(err)
                } finally {
                    synchronized(lock) {
                        if (inFlightRefresh === targetDeferred) {
                            inFlightRefresh = null
                        }
                    }
                }
            }
        }
        return targetDeferred.await()
    }
}
