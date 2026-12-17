package com.m3n54.photosync.data.media

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class RecoverableDeleteItem(
    val mediaStoreId: Long,
    val contentUri: Uri,
    val intentSender: IntentSender
)

data class DeleteLegacyResult(
    val deletedIds: List<Long>,
    val recoverableItems: List<RecoverableDeleteItem>
)

object MediaDeleteHelper {

    const val DELETE_BATCH_LIMIT = 400

    fun requiresSystemDeleteConfirmation(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    fun createDeleteIntentSender(contentResolver: ContentResolver, uris: List<Uri>): IntentSender {
        require(uris.isNotEmpty()) { "Daftar URI untuk dihapus tidak boleh kosong." }
        return MediaStore.createDeleteRequest(contentResolver, uris).intentSender
    }

    @Deprecated("Replaced in Task 11")
    @JvmName("deleteLegacyUris")
    fun deleteLegacy(contentResolver: ContentResolver, uris: List<Uri>): Int {
        var deleted = 0
        for (uri in uris) {
            if (runCatching { contentResolver.delete(uri, null, null) }.getOrDefault(0) > 0) {
                deleted++
            }
        }
        return deleted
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
                            mediaStoreId = item.mediaStoreId,
                            contentUri = item.contentUri,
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
        contentResolver: ContentResolver
    ): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()
        val liveById = liveLookup(items.map { it.mediaStoreId }.toSet())
        val verified = mutableListOf<LocalMediaItem>()

        for (candidate in items) {
            val live = liveById[candidate.mediaStoreId] ?: continue
            val record = recordsById[candidate.mediaStoreId] ?: continue
            if (record.status != SyncStatus.SYNCED) continue
            if (record.googleMediaItemId.isNullOrBlank()) continue
            if (record.fingerprint != live.fingerprint) continue

            val expectedSha = record.contentSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = runCatching { ContentHasher.sha256(contentResolver, live.contentUri) }.getOrNull()
                if (actualSha != expectedSha) continue
            }
            verified.add(live)
        }
        verified
    }
}
