package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi

object MediaDeleteHelper {

    fun requiresSystemDeleteConfirmation(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    fun createDeleteIntentSender(contentResolver: ContentResolver, uris: List<Uri>): IntentSender {
        return MediaStore.createDeleteRequest(contentResolver, uris).intentSender
    }

    fun deleteLegacy(contentResolver: ContentResolver, uris: List<Uri>): Int {
        var deleted = 0
        for (uri in uris) {
            if (runCatching { contentResolver.delete(uri, null, null) }.getOrDefault(0) > 0) {
                deleted++
            }
        }
        return deleted
    }
}
