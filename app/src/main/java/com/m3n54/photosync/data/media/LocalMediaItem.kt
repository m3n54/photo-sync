package com.m3n54.photosync.data.media

import android.net.Uri

data class LocalMediaItem(
    val mediaStoreId: Long,
    val contentUri: Uri,
    val displayName: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMillis: Long,
    val dateModifiedSec: Long,
    val isVideo: Boolean
) {
    val fingerprint: String
        get() = "${displayName}_${sizeBytes}_${dateModifiedSec}"
}
