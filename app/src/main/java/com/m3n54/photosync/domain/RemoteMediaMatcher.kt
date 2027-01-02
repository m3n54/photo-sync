package com.m3n54.photosync.domain

import com.m3n54.photosync.data.media.LocalMediaItem
import java.util.Locale
import kotlin.math.abs

data class RemoteMediaMatch(
    val remote: RemoteMediaInfo,
    val hasStrongFreeUpMetadata: Boolean
)

/**
 * Matches local media to items already uploaded by this app using
 * `filename + mimeType + creationTime` plus resolution (`width`/`height`, orientation-agnostic).
 *
 * Creation time tolerates valid IANA timezone offset differences (EXIF has no zone) with a
 * tight 60-second tolerance, ranks matches by timestamp proximity, and performs 1-to-1
 * assignment when multiple remote candidates match.
 *
 * `hasStrongFreeUpMetadata` is true only when BOTH sides report positive matching dimensions
 * and the match is on `dateTakenMillis` (not a `dateModifiedSec` fallback when `dateTakenMillis` disagrees).
 */
object RemoteMediaMatcher {
    private const val TOLERANCE_MS = 60_000L
    private const val MINUTE_MS = 60_000L

    // Real-world IANA UTC offsets (minutes): whole hours -12..+14 plus real fractional offsets.
    private val VALID_OFFSET_MINUTES: IntArray = buildList {
        for (h in -12..14) add(h * 60)
        // Real fractional IANA offsets: -9:30, -3:30, +3:30, +4:30, +5:30, +5:45, +6:30,
        // +8:45, +9:30, +10:30, +12:45 (plus negative mirrors for reverse EXIF interpretation).
        val fractional = intArrayOf(
            -570, -210, 210, 270, 330, 345, 390, 525, 570, 630, 765,
            570, 210, -210, -270, -330, -345, -390, -525, -570, -630, -765
        )
        fractional.forEach { add(it) }
    }.distinct().sortedBy { abs(it) }.toIntArray()

    fun matchKey(fileName: String, mimeType: String): String =
        fileName.trim().lowercase(Locale.ROOT) + "|" + normalizeMime(mimeType)

    fun findMatches(
        localItems: List<LocalMediaItem>,
        remoteItems: List<RemoteMediaInfo>,
        preferredRemoteIdByLocalId: Map<Long, String> = emptyMap()
    ): Map<Long, RemoteMediaInfo> =
        findDetailedMatches(localItems, remoteItems, preferredRemoteIdByLocalId)
            .mapValues { it.value.remote }

    fun findDetailedMatches(
        localItems: List<LocalMediaItem>,
        remoteItems: List<RemoteMediaInfo>,
        preferredRemoteIdByLocalId: Map<Long, String> = emptyMap()
    ): Map<Long, RemoteMediaMatch> {
        if (localItems.isEmpty() || remoteItems.isEmpty()) return emptyMap()
        val remoteByKey = remoteItems.groupBy { matchKey(it.fileName, it.mimeType) }
        val claimedRemoteIds = HashSet<String>()
        val result = LinkedHashMap<Long, RemoteMediaMatch>()

        for (local in localItems) {
            val candidates = remoteByKey[matchKey(local.displayName, local.mimeType)] ?: continue
            val scored = ArrayList<ScoredCandidate>(candidates.size)
            for (remote in candidates) {
                if (!matchesDimensions(local, remote)) continue
                val score = scoreTimestampMatch(local, remote.creationTimeMillis) ?: continue
                scored.add(ScoredCandidate(remote, score))
            }
            if (scored.isEmpty()) continue

            val preferredId = preferredRemoteIdByLocalId[local.mediaStoreId]
            val preferred = if (preferredId != null) {
                scored.firstOrNull { it.remote.id == preferredId }
            } else {
                null
            }
            val chosen = preferred ?: run {
                scored.sortWith(
                    compareBy<ScoredCandidate>(
                        { it.remote.id in claimedRemoteIds },
                        { it.score.usedModifiedFallback },
                        { it.score.offsetAbsMs },
                        { it.score.remainderMs }
                    )
                )
                scored.first()
            }
            claimedRemoteIds.add(chosen.remote.id)
            val hasPositiveMatchingDims = hasPositiveMatchingDimensions(local, chosen.remote)
            val strongForFreeUp = !chosen.score.usedModifiedFallback && hasPositiveMatchingDims
            result[local.mediaStoreId] = RemoteMediaMatch(
                remote = chosen.remote,
                hasStrongFreeUpMetadata = strongForFreeUp
            )
        }
        return result
    }

    internal fun isSameMoment(local: LocalMediaItem, remoteMillis: Long): Boolean =
        scoreTimestampMatch(local, remoteMillis) != null

    internal fun matchesDimensions(local: LocalMediaItem, remote: RemoteMediaInfo): Boolean {
        val lw = local.width
        val lh = local.height
        val rw = remote.width ?: 0
        val rh = remote.height ?: 0
        if (lw <= 0 || lh <= 0 || rw <= 0 || rh <= 0) return true
        return (lw == rw && lh == rh) || (lw == rh && lh == rw)
    }

    internal fun hasPositiveMatchingDimensions(local: LocalMediaItem, remote: RemoteMediaInfo): Boolean {
        val lw = local.width
        val lh = local.height
        val rw = remote.width ?: 0
        val rh = remote.height ?: 0
        if (lw <= 0 || lh <= 0 || rw <= 0 || rh <= 0) return false
        return (lw == rw && lh == rh) || (lw == rh && lh == rw)
    }

    private data class TimestampScore(
        val usedModifiedFallback: Boolean,
        val offsetAbsMs: Long,
        val remainderMs: Long
    )

    private data class ScoredCandidate(
        val remote: RemoteMediaInfo,
        val score: TimestampScore
    )

    private fun scoreTimestampMatch(local: LocalMediaItem, remoteMillis: Long): TimestampScore? {
        val takenScore = bestZoneShiftScore(remoteMillis - local.dateTakenMillis)
        if (takenScore != null) {
            return TimestampScore(
                usedModifiedFallback = false,
                offsetAbsMs = takenScore.first,
                remainderMs = takenScore.second
            )
        }
        val modifiedMillis = local.dateModifiedSec * 1000L
        if (modifiedMillis != local.dateTakenMillis) {
            val modScore = bestZoneShiftScore(remoteMillis - modifiedMillis)
            if (modScore != null) {
                return TimestampScore(
                    usedModifiedFallback = true,
                    offsetAbsMs = modScore.first,
                    remainderMs = modScore.second
                )
            }
        }
        return null
    }

    private fun bestZoneShiftScore(diffMillis: Long): Pair<Long, Long>? {
        var bestOffsetAbs = Long.MAX_VALUE
        var bestRemainder = Long.MAX_VALUE
        for (offsetMin in VALID_OFFSET_MINUTES) {
            val offsetMs = offsetMin * MINUTE_MS
            val remainder = abs(diffMillis - offsetMs)
            if (remainder <= TOLERANCE_MS) {
                val offsetAbs = abs(offsetMs)
                if (offsetAbs < bestOffsetAbs || (offsetAbs == bestOffsetAbs && remainder < bestRemainder)) {
                    bestOffsetAbs = offsetAbs
                    bestRemainder = remainder
                }
            }
        }
        return if (bestRemainder <= TOLERANCE_MS) bestOffsetAbs to bestRemainder else null
    }

    private fun normalizeMime(raw: String): String {
        val mime = raw.trim().lowercase(Locale.ROOT)
        return if (mime == "image/jpg") "image/jpeg" else mime
    }
}
