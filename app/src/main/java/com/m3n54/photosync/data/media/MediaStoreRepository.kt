package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class MediaStoreRepository(
    private val contentResolver: ContentResolver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    suspend fun loadAllMedia(): List<LocalMediaItem> = withContext(ioDispatcher) {
        val combined = ArrayList<LocalMediaItem>(256)
        combined.addAll(
            queryCollection(
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                isVideo = false,
                defaultMime = "image/jpeg",
                selection = null,
                selectionArgs = null
            )
        )
        combined.addAll(
            queryCollection(
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                isVideo = true,
                defaultMime = "video/mp4",
                selection = null,
                selectionArgs = null
            )
        )
        combined.sortByDescending { it.dateTakenMillis }
        combined
    }

    suspend fun loadMediaByIds(ids: Set<Long>): List<LocalMediaItem> = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext emptyList()
        if (ids.size > FULL_SCAN_THRESHOLD) {
            return@withContext loadAllMedia().filter { it.mediaStoreId in ids }
        }
        val combined = ArrayList<LocalMediaItem>(ids.size)
        for (chunk in ids.chunked(250)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val selection = "${MediaStore.MediaColumns._ID} IN ($placeholders)"
            val args = chunk.map { it.toString() }.toTypedArray()
            combined.addAll(
                queryCollection(
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    isVideo = false,
                    defaultMime = "image/jpeg",
                    selection = selection,
                    selectionArgs = args
                )
            )
            combined.addAll(
                queryCollection(
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    isVideo = true,
                    defaultMime = "video/mp4",
                    selection = selection,
                    selectionArgs = args
                )
            )
        }
        combined.sortByDescending { it.dateTakenMillis }
        combined
    }

    private suspend fun queryCollection(
        collection: Uri,
        isVideo: Boolean,
        defaultMime: String,
        selection: String?,
        selectionArgs: Array<String>?
    ): List<LocalMediaItem> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            "datetaken",
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT
        )

        var results: ArrayList<LocalMediaItem>? = null
        contentResolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
            val count = cursor.count
            if (count <= 0) return emptyList()
            val list = ArrayList<LocalMediaItem>(count)
            results = list

            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = cursor.getColumnIndex("datetaken")
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val widthCol = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightCol = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)

            val bucketPool = HashMap<String, String>()
            val mimePool = HashMap<String, String>()

            while (cursor.moveToNext()) {
                coroutineContext.ensureActive()
                val id = cursor.getLong(idCol)
                val size = cursor.getLong(sizeCol)
                if (size <= 0L) continue

                val dateMod = cursor.getLong(modCol)
                val dateTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                val effectiveDate = if (dateTaken > 0L) dateTaken else dateMod * 1000L
                val rawBucket = cursor.getString(bucketCol)?.takeIf { it.isNotBlank() } ?: "Other"
                val bucket = bucketPool.getOrPut(rawBucket) { rawBucket }
                val rawMime = cursor.getString(mimeCol)?.takeIf { it.isNotBlank() } ?: defaultMime
                val mime = mimePool.getOrPut(rawMime) { rawMime }
                val width = if (widthCol >= 0) cursor.getInt(widthCol).coerceAtLeast(0) else 0
                val height = if (heightCol >= 0) cursor.getInt(heightCol).coerceAtLeast(0) else 0

                list.add(
                    LocalMediaItem(
                        mediaStoreId = id,
                        contentUri = ContentUris.withAppendedId(collection, id),
                        displayName = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "media_$id",
                        bucketName = bucket,
                        mimeType = mime,
                        sizeBytes = size,
                        dateTakenMillis = effectiveDate,
                        dateModifiedSec = dateMod,
                        isVideo = isVideo,
                        width = width,
                        height = height
                    )
                )
            }
        }
        return results ?: emptyList()
    }

    companion object {
        private const val FULL_SCAN_THRESHOLD = 500

        fun extractBuckets(items: List<LocalMediaItem>): List<String> {
            return items.mapTo(HashSet()) { it.bucketName }.sorted()
        }
    }
}
