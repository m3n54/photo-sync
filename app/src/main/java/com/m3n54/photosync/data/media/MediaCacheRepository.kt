package com.m3n54.photosync.data.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MediaCacheRepository(
    private val mediaStoreRepository: MediaStoreRepository
) {
    private val lock = Any()
    private val _mediaFlow = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    val mediaFlow: StateFlow<List<LocalMediaItem>> = _mediaFlow.asStateFlow()

    @Volatile
    private var hasLoadedOnce = false
    private var inFlightRefresh: CompletableDeferred<List<LocalMediaItem>>? = null

    suspend fun refresh(force: Boolean = true): List<LocalMediaItem> {
        val existing: CompletableDeferred<List<LocalMediaItem>>?
        val created: CompletableDeferred<List<LocalMediaItem>>?
        synchronized(lock) {
            if (!force && hasLoadedOnce && inFlightRefresh == null) {
                return _mediaFlow.value
            }
            val current = inFlightRefresh
            if (current != null) {
                existing = current
                created = null
            } else {
                existing = null
                created = CompletableDeferred<List<LocalMediaItem>>().also { inFlightRefresh = it }
            }
        }
        if (existing != null) {
            return existing.await()
        }
        val deferred = created!!
        return try {
            val fresh = mediaStoreRepository.loadAllMedia()
            _mediaFlow.value = fresh
            hasLoadedOnce = true
            deferred.complete(fresh)
            fresh
        } catch (err: Throwable) {
            deferred.completeExceptionally(err)
            throw err
        } finally {
            synchronized(lock) {
                if (inFlightRefresh === deferred) {
                    inFlightRefresh = null
                }
            }
        }
    }
}
