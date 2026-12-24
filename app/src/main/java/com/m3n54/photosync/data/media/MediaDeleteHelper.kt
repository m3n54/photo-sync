package com.m3n54.photosync.data.media

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
}
