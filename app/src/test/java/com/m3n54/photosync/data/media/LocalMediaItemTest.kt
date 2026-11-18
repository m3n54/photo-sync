package com.m3n54.photosync.data.media

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalMediaItemTest {

    @Test
    fun buildsDeterministicFingerprintAndExtractsSortedBuckets() {
        val a = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/external/images/media/1"),
            displayName = "IMG_01.jpg",
            bucketName = "WhatsApp Images",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
        val b = a.copy(mediaStoreId = 2L, bucketName = "Camera")

        assertEquals("IMG_01.jpg_2048_1700000000", a.fingerprint)
        assertEquals(listOf("Camera", "WhatsApp Images"), MediaStoreRepository.extractBuckets(listOf(a, b)))
    }
}
