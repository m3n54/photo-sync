package com.m3n54.photosync.data.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MediaCacheRepository(
    private val mediaStoreRepository: MediaStoreRepository
) {
    private val refreshMutex = Mutex()
    private val _mediaFlow = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    val mediaFlow: StateFlow<List<LocalMediaItem>> = _mediaFlow.asStateFlow()

    @Volatile
    private var hasLoadedOnce = false

    suspend fun refresh(force: Boolean = true): List<LocalMediaItem> = refreshMutex.withLock {
        if (!force && hasLoadedOnce) return _mediaFlow.value
        val fresh = mediaStoreRepository.loadAllMedia()
        _mediaFlow.value = fresh
        hasLoadedOnce = true
        fresh
    }
}
