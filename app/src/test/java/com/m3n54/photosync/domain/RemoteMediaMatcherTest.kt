package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteMediaMatcherTest {

    private val taken = 1_700_000_000_000L
    private val hour = 3_600_000L

    private fun local(
        id: Long,
        name: String = "IMG_1.jpg",
        mime: String = "image/jpeg",
        takenMillis: Long = taken,
        modifiedSec: Long = takenMillis / 1000L + 5L
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = name,
        bucketName = "Camera",
        mimeType = mime,
        sizeBytes = 100L,
        dateTakenMillis = takenMillis,
        dateModifiedSec = modifiedSec,
        isVideo = mime.startsWith("video")
    )

    private fun remote(
        id: String = "r1",
        name: String = "IMG_1.jpg",
        mime: String = "image/jpeg",
        created: Long = taken
    ) = RemoteMediaInfo(id = id, fileName = name, mimeType = mime, creationTimeMillis = created)

    private fun matches(local: LocalMediaItem, remote: RemoteMediaInfo): Boolean =
        RemoteMediaMatcher.findMatches(listOf(local), listOf(remote)).containsKey(local.mediaStoreId)

    @Test
    fun matchesSameNameMimeAndTimeIgnoringCaseAndJpgAlias() {
        assertTrue(matches(local(1), remote()))
        assertTrue(matches(local(1, name = "img_1.JPG", mime = "image/jpeg"), remote(name = "IMG_1.jpg")))
        assertTrue(matches(local(1), remote(mime = "image/jpg")))
        assertTrue(matches(local(1), remote(created = taken + 59_000L)))
    }

    @Test
    fun matchesWhenGoogleInterpretedExifTimeInAnotherTimezone() {
        assertTrue(matches(local(1), remote(created = taken + 7 * hour)))
        assertTrue(matches(local(1), remote(created = taken - 5 * hour - 30 * 60_000L)))
    }

    @Test
    fun matchesAgainstFileModifiedTimeWhenDateTakenDiffers() {
        val item = local(1, takenMillis = taken + 100 * 24 * hour, modifiedSec = taken / 1000L)
        assertTrue(matches(item, remote(created = taken)))
    }

    @Test
    fun rejectsDifferentNameMimeOrTime() {
        assertEquals(false, matches(local(1), remote(name = "IMG_2.jpg")))
        assertEquals(false, matches(local(1), remote(mime = "video/mp4")))
        assertEquals(false, matches(local(1), remote(created = taken + 3 * 24 * hour)))
        assertEquals(false, matches(local(1), remote(created = taken + 20 * hour)))
        assertEquals(false, matches(local(1), remote(created = taken + 7 * hour + 5 * 60_000L)))
    }

    @Test
    fun returnsFirstRemoteMatchPerLocalAndIgnoresEmptyInputs() {
        val result = RemoteMediaMatcher.findMatches(
            listOf(local(1), local(2, name = "IMG_9.jpg")),
            listOf(remote(id = "a"), remote(id = "b"))
        )
        assertEquals(setOf(1L), result.keys)
        assertEquals("a", result.getValue(1L).id)
        assertTrue(RemoteMediaMatcher.findMatches(emptyList(), listOf(remote())).isEmpty())
        assertTrue(RemoteMediaMatcher.findMatches(listOf(local(1)), emptyList()).isEmpty())
    }
}
