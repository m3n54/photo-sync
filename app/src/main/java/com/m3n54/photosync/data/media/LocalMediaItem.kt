package com.m3n54.photosync.data.media

import android.net.Uri
import androidx.compose.runtime.Immutable

@Immutable
data class LocalMediaItem(
    val mediaStoreId: Long,
    val contentUri: Uri,
    val displayName: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMillis: Long,
    val dateModifiedSec: Long,
    val isVideo: Boolean,
    val width: Int = 0,
    val height: Int = 0
) {
    val fingerprint: String = "${displayName}_${sizeBytes}_${dateModifiedSec}"
}
