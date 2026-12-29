package com.m3n54.photosync.domain

import com.m3n54.photosync.data.media.LocalMediaItem
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Matches local media to items already uploaded by this app using only
 * `filename + mimeType + creationTime` (no content hash is available remotely).
 *
 * Creation time tolerates timezone interpretation differences (EXIF has no zone) by
 * accepting offsets in 15-minute steps up to 14 hours, with a tight 60 second tolerance.
 */
object RemoteMediaMatcher {
    private const val TOLERANCE_MS = 60_000L
    private const val OFFSET_STEP_MS = 15L * 60L * 1000L
    private const val MAX_OFFSET_STEPS = 56L

    fun findMatches(
        localItems: List<LocalMediaItem>,
        remoteItems: List<RemoteMediaInfo>
    ): Map<Long, RemoteMediaInfo> {
        if (localItems.isEmpty() || remoteItems.isEmpty()) return emptyMap()
        val remoteByKey = remoteItems.groupBy { key(it.fileName, it.mimeType) }
        val result = LinkedHashMap<Long, RemoteMediaInfo>()
        for (local in localItems) {
            val candidates = remoteByKey[key(local.displayName, local.mimeType)] ?: continue
            val match = candidates.firstOrNull { isSameMoment(local, it.creationTimeMillis) } ?: continue
            result[local.mediaStoreId] = match
        }
        return result
    }

    internal fun isSameMoment(local: LocalMediaItem, remoteMillis: Long): Boolean {
        return matchesWithZoneShift(remoteMillis - local.dateTakenMillis) ||
            matchesWithZoneShift(remoteMillis - local.dateModifiedSec * 1000L)
    }

    private fun matchesWithZoneShift(diffMillis: Long): Boolean {
        val steps = (diffMillis.toDouble() / OFFSET_STEP_MS).roundToLong()
        if (abs(steps) > MAX_OFFSET_STEPS) return false
        return abs(diffMillis - steps * OFFSET_STEP_MS) <= TOLERANCE_MS
    }

    private fun key(fileName: String, mimeType: String): String =
        fileName.trim().lowercase(Locale.ROOT) + "|" + normalizeMime(mimeType)

    private fun normalizeMime(raw: String): String {
        val mime = raw.trim().lowercase(Locale.ROOT)
        return if (mime == "image/jpg") "image/jpeg" else mime
    }
}
