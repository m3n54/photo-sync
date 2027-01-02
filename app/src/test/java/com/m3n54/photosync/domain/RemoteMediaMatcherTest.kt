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
        modifiedSec: Long = takenMillis / 1000L + 5L,
        width: Int = 0,
        height: Int = 0
    ) = LocalMediaItem(
        mediaStoreId = id,
        contentUri = Uri.parse("content://media/$id"),
        displayName = name,
        bucketName = "Camera",
        mimeType = mime,
        sizeBytes = 100L,
        dateTakenMillis = takenMillis,
        dateModifiedSec = modifiedSec,
        isVideo = mime.startsWith("video"),
        width = width,
        height = height
    )

    private fun remote(
        id: String = "r1",
        name: String = "IMG_1.jpg",
        mime: String = "image/jpeg",
        created: Long = taken,
        width: Int? = null,
        height: Int? = null
    ) = RemoteMediaInfo(
        id = id,
        fileName = name,
        mimeType = mime,
        creationTimeMillis = created,
        width = width,
        height = height
    )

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
    fun verifiesDimensionsOrientationAgnosticallyWhenBothSidesReportThem() {
        assertTrue(matches(local(1, width = 4032, height = 3024), remote(width = 4032, height = 3024)))
        assertTrue(matches(local(1, width = 4032, height = 3024), remote(width = 3024, height = 4032)))
        assertTrue(matches(local(1, width = 0, height = 0), remote(width = 4032, height = 3024)))
        assertTrue(matches(local(1, width = 4032, height = 3024), remote(width = null, height = null)))
        assertEquals(false, matches(local(1, width = 4032, height = 3024), remote(width = 1920, height = 1080)))
    }

    @Test
    fun returnsFirstRemoteMatchPerLocalPrefersExistingIdAndIgnoresEmptyInputs() {
        val result = RemoteMediaMatcher.findMatches(
            listOf(local(1), local(2, name = "IMG_9.jpg")),
            listOf(remote(id = "a"), remote(id = "b"))
        )
        assertEquals(setOf(1L), result.keys)
        assertEquals("a", result.getValue(1L).id)

        val preferred = RemoteMediaMatcher.findMatches(
            listOf(local(1)),
            listOf(remote(id = "a"), remote(id = "b")),
            preferredRemoteIdByLocalId = mapOf(1L to "b")
        )
        assertEquals("b", preferred.getValue(1L).id)

        assertTrue(RemoteMediaMatcher.findMatches(emptyList(), listOf(remote())).isEmpty())
        assertTrue(RemoteMediaMatcher.findMatches(listOf(local(1)), emptyList()).isEmpty())
    }

    @Test
    fun assignsDistinctRemoteIdsOneToOneAndPrefersClosestZeroOffsetMatch() {
        val localA = local(1, takenMillis = taken, width = 4000, height = 3000)
        val localB = local(2, takenMillis = taken + 30_000L, width = 4000, height = 3000)
        val remoteTzShifted = remote(id = "r-tz", created = taken + 7 * hour, width = 4000, height = 3000)
        val remoteExactA = remote(id = "r-exact-a", created = taken, width = 4000, height = 3000)
        val remoteExactB = remote(id = "r-exact-b", created = taken + 30_000L, width = 4000, height = 3000)

        val result = RemoteMediaMatcher.findDetailedMatches(
            localItems = listOf(localA, localB),
            remoteItems = listOf(remoteTzShifted, remoteExactB, remoteExactA)
        )
        assertEquals("r-exact-a", result.getValue(1L).remote.id)
        assertEquals("r-exact-b", result.getValue(2L).remote.id)
        assertTrue(result.getValue(1L).hasStrongFreeUpMetadata)
        assertTrue(result.getValue(2L).hasStrongFreeUpMetadata)
    }

    @Test
    fun setsStrongFreeUpMetadataOnlyWhenPrimaryDateTakenAndPositiveDimensionsMatch() {
        val withDims = local(1, takenMillis = taken, width = 4000, height = 3000)
        val noLocalDims = local(2, takenMillis = taken, width = 0, height = 0)
        val modifiedFallback = local(
            id = 3,
            takenMillis = taken + 100 * 24 * hour,
            modifiedSec = taken / 1000L,
            width = 4000,
            height = 3000
        )

        val strong = RemoteMediaMatcher.findDetailedMatches(
            listOf(withDims),
            listOf(remote(id = "r1", created = taken, width = 3000, height = 4000))
        ).getValue(1L)
        assertTrue(strong.hasStrongFreeUpMetadata)

        val missingLocalDims = RemoteMediaMatcher.findDetailedMatches(
            listOf(noLocalDims),
            listOf(remote(id = "r2", created = taken, width = 4000, height = 3000))
        ).getValue(2L)
        assertEquals(false, missingLocalDims.hasStrongFreeUpMetadata)

        val missingRemoteDims = RemoteMediaMatcher.findDetailedMatches(
            listOf(withDims),
            listOf(remote(id = "r3", created = taken, width = null, height = null))
        ).getValue(1L)
        assertEquals(false, missingRemoteDims.hasStrongFreeUpMetadata)

        val fallbackOnly = RemoteMediaMatcher.findDetailedMatches(
            listOf(modifiedFallback),
            listOf(remote(id = "r4", created = taken, width = 4000, height = 3000))
        ).getValue(3L)
        assertEquals(false, fallbackOnly.hasStrongFreeUpMetadata)
    }
}
