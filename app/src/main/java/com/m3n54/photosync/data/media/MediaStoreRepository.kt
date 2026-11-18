package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MediaStoreRepository(private val contentResolver: ContentResolver) {

    suspend fun loadAllMedia(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val images = queryCollection(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            isVideo = false,
            defaultMime = "image/jpeg"
        )
        val videos = queryCollection(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            isVideo = true,
            defaultMime = "video/mp4"
        )
        (images + videos).sortedByDescending { it.dateTakenMillis }
    }

    private fun queryCollection(
        collection: Uri,
        isVideo: Boolean,
        defaultMime: String
    ): List<LocalMediaItem> {
        val results = mutableListOf<LocalMediaItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            "datetaken",
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = cursor.getColumnIndex("datetaken")
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val size = cursor.getLong(sizeCol)
                if (size <= 0L) continue

                val dateMod = cursor.getLong(modCol)
                val dateTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                val effectiveDate = if (dateTaken > 0L) dateTaken else dateMod * 1000L

                results.add(
                    LocalMediaItem(
                        mediaStoreId = id,
                        contentUri = ContentUris.withAppendedId(collection, id),
                        displayName = cursor.getString(nameCol) ?: "media_$id",
                        bucketName = cursor.getString(bucketCol)?.takeIf { it.isNotBlank() } ?: "Other",
                        mimeType = cursor.getString(mimeCol) ?: defaultMime,
                        sizeBytes = size,
                        dateTakenMillis = effectiveDate,
                        dateModifiedSec = dateMod,
                        isVideo = isVideo
                    )
                )
            }
        }
        return results
    }

    companion object {
        fun extractBuckets(items: List<LocalMediaItem>): List<String> {
            return items.map { it.bucketName }.distinct().sorted()
        }
    }
}
