package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

object FreeUpVerifier {

    const val VERIFY_CHUNK_SIZE = 250

    suspend fun verifyItemsBeforeDelete(
        items: List<LocalMediaItem>,
        recordsLookup: suspend (Set<Long>) -> Map<Long, SyncedItemEntity>,
        liveLookup: suspend (Set<Long>) -> Map<Long, LocalMediaItem>,
        hashContent: suspend (Uri, onChunkRead: () -> Unit) -> String,
        maxVerified: Int = Int.MAX_VALUE,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): List<LocalMediaItem> = withContext(ioDispatcher) {
        if (items.isEmpty() || maxVerified <= 0) return@withContext emptyList()
        val verified = mutableListOf<LocalMediaItem>()

        for (chunk in items.chunked(VERIFY_CHUNK_SIZE)) {
            coroutineContext.ensureActive()
            if (verified.size >= maxVerified) break
            val chunkIds = chunk.map { it.mediaStoreId }.toSet()
            val recordsById = recordsLookup(chunkIds)
            if (recordsById.isEmpty()) continue
            val liveById = liveLookup(chunkIds)

            for (candidate in chunk) {
                coroutineContext.ensureActive()
                if (verified.size >= maxVerified) break
                val live = liveById[candidate.mediaStoreId] ?: continue
                val record = recordsById[candidate.mediaStoreId] ?: continue
                if (!DuplicateChecker.isEligibleForFreeUp(live, record)) continue

                val expectedSha = record.contentSha256
                if (expectedSha.isNullOrBlank()) continue
                val actualSha = try {
                    hashContent(live.contentUri) {
                        coroutineContext.ensureActive()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
                if (actualSha != expectedSha) continue
                verified.add(live)
            }
        }
        verified
    }
}
