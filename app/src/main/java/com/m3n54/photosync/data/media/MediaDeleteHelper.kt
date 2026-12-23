package com.m3n54.photosync.data.media

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.domain.DuplicateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class RecoverableDeleteItem(
    val media: LocalMediaItem,
    val intentSender: IntentSender
) {
    val mediaStoreId: Long get() = media.mediaStoreId
    val contentUri: Uri get() = media.contentUri
}

data class DeleteLegacyResult(
    val deletedIds: List<Long>,
    val recoverableItems: List<RecoverableDeleteItem>
)

object MediaDeleteHelper {

    const val DELETE_BATCH_LIMIT = 400
    private const val VERIFY_CHUNK_SIZE = 250

    fun requiresSystemDeleteConfirmation(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun createDeleteIntentSender(
        contentResolver: ContentResolver,
        uris: List<Uri>
    ): IntentSender = withContext(Dispatchers.IO) {
        require(uris.isNotEmpty()) { "Daftar URI untuk dihapus tidak boleh kosong." }
        MediaStore.createDeleteRequest(contentResolver, uris).intentSender
    }

    suspend fun deleteLegacy(
        contentResolver: ContentResolver,
        items: List<LocalMediaItem>
    ): DeleteLegacyResult = withContext(Dispatchers.IO) {
        val deletedIds = mutableListOf<Long>()
        val recoverable = mutableListOf<RecoverableDeleteItem>()

        for (item in items) {
            try {
                if (contentResolver.delete(item.contentUri, null, null) > 0) {
                    deletedIds.add(item.mediaStoreId)
                }
            } catch (sec: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                    recoverable.add(
                        RecoverableDeleteItem(
                            media = item,
                            intentSender = sec.userAction.actionIntent.intentSender
                        )
                    )
                }
            } catch (_: Exception) {
                // Keep item eligible if delete failed
            }
        }
        DeleteLegacyResult(deletedIds = deletedIds, recoverableItems = recoverable)
    }

    suspend fun deleteSingleLegacyUri(contentResolver: ContentResolver, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        }

    suspend fun verifyItemsBeforeDelete(
        items: List<LocalMediaItem>,
        recordsById: Map<Long, SyncedItemEntity>,
        liveLookup: suspend (Set<Long>) -> Map<Long, LocalMediaItem>,
        contentResolver: ContentResolver,
        maxVerified: Int = Int.MAX_VALUE
    ): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        if (items.isEmpty() || maxVerified <= 0) return@withContext emptyList()
        val verified = mutableListOf<LocalMediaItem>()

        for (chunk in items.chunked(VERIFY_CHUNK_SIZE)) {
            coroutineContext.ensureActive()
            if (verified.size >= maxVerified) break
            val liveById = liveLookup(chunk.map { it.mediaStoreId }.toSet())

            for (candidate in chunk) {
                coroutineContext.ensureActive()
                if (verified.size >= maxVerified) break
                val live = liveById[candidate.mediaStoreId] ?: continue
                val record = recordsById[candidate.mediaStoreId] ?: continue
                if (!DuplicateChecker.isEligibleForFreeUp(live, record)) continue

                val expectedSha = record.contentSha256
                if (expectedSha.isNullOrBlank()) continue
                val actualSha = try {
                    ContentHasher.sha256(contentResolver, live.contentUri) {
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
