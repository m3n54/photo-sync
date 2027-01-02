package com.m3n54.photosync.domain

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.m3n54.photosync.data.local.GallerySyncRecord
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Immutable
data class DuplicateScanProgress(
    val scannedCount: Int,
    val totalCandidates: Int
)

@Immutable
data class DuplicateCopyEntry(
    val media: LocalMediaItem,
    val isPrimaryKeep: Boolean,
    val status: SyncStatus,
    val canDeleteLocal: Boolean
)

@Immutable
data class VerifiedDuplicateBackupProof(
    val googleMediaItemId: String,
    val contentSha256: String
)

@Immutable
data class DuplicateMediaGroup(
    val contentSha256: String,
    val sizeBytes: Long,
    val isVideo: Boolean,
    val copies: List<DuplicateCopyEntry>,
    val reclaimableBytes: Long,
    val freeUpEligibleRedundantItems: List<LocalMediaItem>,
    val needsBackupPrimaryId: Long?,
    val verifiedCloudProof: VerifiedDuplicateBackupProof? = null
)

@Immutable
data class DuplicateScanSummary(
    val totalCandidatesHashed: Int = 0,
    val unreadableSkippedCount: Int = 0,
    val groups: List<DuplicateMediaGroup> = emptyList(),
    val totalRedundantCount: Int = 0,
    val totalReclaimableBytes: Long = 0L,
    val freeUpEligibleRedundantItems: List<LocalMediaItem> = emptyList(),
    val freeUpEligibleRedundantBytes: Long = 0L,
    val primaryIdsNeedingBackup: List<Long> = emptyList()
)

data class RawDuplicateHashGroup(
    val contentSha256: String,
    val sizeBytes: Long,
    val isVideo: Boolean,
    val memberFingerprintsById: Map<Long, String>
)

data class RawDuplicateScanResult(
    val totalCandidatesHashed: Int,
    val unreadableSkippedCount: Int,
    val rawGroups: List<RawDuplicateHashGroup>
)

/**
 * Two-phase exact local duplicate detector:
 * - Phase 1 (instant, zero disk I/O): groups local files by exact `(sizeBytes, isVideo)` where
 *   `sizeBytes > 0` and only keeps groups with >= 2 files.
 * - Phase 2 (cancellable on [ioDispatcher]): hashes only Phase 1 candidates via SHA-256 and
 *   emits exact byte-identical duplicate groups.
 */
object DuplicateMediaScanner {

    private data class SizeKey(val sizeBytes: Long, val isVideo: Boolean)
    private data class HashGroupKey(val sha256: String, val sizeBytes: Long, val isVideo: Boolean)

    fun findSizeCollisionCandidates(media: List<LocalMediaItem>): List<LocalMediaItem> {
        if (media.size < 2) return emptyList()
        val bySize = HashMap<SizeKey, MutableList<LocalMediaItem>>()
        for (item in media) {
            if (item.sizeBytes <= 0L) continue
            bySize.getOrPut(SizeKey(item.sizeBytes, item.isVideo)) { ArrayList(2) }.add(item)
        }
        val candidates = ArrayList<LocalMediaItem>()
        for (group in bySize.values) {
            if (group.size >= 2) {
                candidates.addAll(group)
            }
        }
        // Hash larger files first so progress reflects meaningful storage savings early.
        candidates.sortWith(
            compareByDescending<LocalMediaItem> { it.sizeBytes }
                .thenBy { it.mediaStoreId }
        )
        return candidates
    }

    suspend fun scanRaw(
        media: List<LocalMediaItem>,
        hashContent: suspend (Uri, () -> Unit) -> String,
        onProgress: (DuplicateScanProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): RawDuplicateScanResult = withContext(ioDispatcher) {
        val candidates = findSizeCollisionCandidates(media)
        val total = candidates.size
        if (total == 0) {
            onProgress(DuplicateScanProgress(scannedCount = 0, totalCandidates = 0))
            return@withContext RawDuplicateScanResult(
                totalCandidatesHashed = 0,
                unreadableSkippedCount = 0,
                rawGroups = emptyList()
            )
        }

        val byHash = LinkedHashMap<HashGroupKey, MutableList<LocalMediaItem>>()
        var unreadableSkipped = 0
        var scanned = 0
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        onProgress(DuplicateScanProgress(scannedCount = 0, totalCandidates = total))

        for (item in candidates) {
            ctx.ensureActive()
            val digest = try {
                hashContent(item.contentUri) { ctx.ensureActive() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                unreadableSkipped++
                null
            }
            ctx.ensureActive()
            scanned++
            if (!digest.isNullOrBlank()) {
                val key = HashGroupKey(
                    sha256 = digest,
                    sizeBytes = item.sizeBytes,
                    isVideo = item.isVideo
                )
                byHash.getOrPut(key) { ArrayList(2) }.add(item)
            }
            if (scanned == total || scanned % PROGRESS_EMIT_STEP == 0) {
                ctx.ensureActive()
                onProgress(DuplicateScanProgress(scannedCount = scanned, totalCandidates = total))
            }
        }

        val rawGroups = byHash.entries
            .asSequence()
            .filter { it.value.size >= 2 }
            .map { (key, members) ->
                RawDuplicateHashGroup(
                    contentSha256 = key.sha256,
                    sizeBytes = key.sizeBytes,
                    isVideo = key.isVideo,
                    memberFingerprintsById = members.associate { it.mediaStoreId to it.fingerprint }
                )
            }
            .toList()

        RawDuplicateScanResult(
            totalCandidatesHashed = total,
            unreadableSkippedCount = unreadableSkipped,
            rawGroups = rawGroups
        )
    }

    /**
     * Projects raw SHA-256 duplicate groups onto the latest live local media list and Room sync
     * records. Any copy that has since been deleted or modified in-place (fingerprint changed) is
     * automatically excluded; groups that drop below 2 intact copies disappear automatically.
     *
     * When at least one intact copy in a group has a verified Google Photos backup proof matching
     * [RawDuplicateHashGroup.contentSha256], byte-identical redundant copies in the same group
     * inherit that cloud backup proof so users can safely free them up without uploading duplicate
     * bytes (actual deletion still re-hashes every file via FreeUpVerifier).
     */
    fun buildSummary(
        raw: RawDuplicateScanResult,
        liveMedia: List<LocalMediaItem>,
        liveRecords: List<GallerySyncRecord>
    ): DuplicateScanSummary {
        if (raw.rawGroups.isEmpty() || liveMedia.size < 2) {
            return DuplicateScanSummary(
                totalCandidatesHashed = raw.totalCandidatesHashed,
                unreadableSkippedCount = raw.unreadableSkippedCount
            )
        }

        val liveById = liveMedia.associateBy { it.mediaStoreId }
        val index = DuplicateIndex.fromRecords(liveRecords)

        val groups = ArrayList<DuplicateMediaGroup>()
        var totalRedundantCount = 0
        var totalReclaimableBytes = 0L
        val allFreeUpEligibleRedundant = ArrayList<LocalMediaItem>()
        var allFreeUpEligibleBytes = 0L
        val primaryIdsNeedingBackup = ArrayList<Long>()

        for (rawGroup in raw.rawGroups) {
            val intactMembers = rawGroup.memberFingerprintsById.entries
                .mapNotNull { (id, scannedFp) ->
                    val current = liveById[id] ?: return@mapNotNull null
                    if (current.fingerprint != scannedFp) return@mapNotNull null
                    val (status, canDeleteLocal, _) = StorageAnalyzer.resolveStatus(current, index)
                    Triple(current, status, canDeleteLocal)
                }
            if (intactMembers.size < 2) continue

            // Deterministic primary copy selection:
            // 1. Prefer verified SYNCED (safe backup proof) -> any SYNCED -> others
            // 2. Prefer Camera folder
            // 3. Prefer earliest dateTakenMillis -> lowest mediaStoreId
            val ordered = intactMembers.sortedWith(
                compareByDescending<Triple<LocalMediaItem, SyncStatus, Boolean>> { it.third }
                    .thenByDescending { it.second == SyncStatus.SYNCED }
                    .thenByDescending { it.first.bucketName.equals("Camera", ignoreCase = true) }
                    .thenBy { it.first.dateTakenMillis }
                    .thenBy { it.first.mediaStoreId }
            )

            // Check if any intact copy already has a verified cloud backup matching this exact SHA-256.
            val verifiedCloudProof = ordered.firstNotNullOfOrNull { (item, _, canDeleteLocal) ->
                if (!canDeleteLocal) return@firstNotNullOfOrNull null
                val rec = index.recordsById[item.mediaStoreId] ?: return@firstNotNullOfOrNull null
                val remoteId = rec.googleMediaItemId?.takeIf { it.isNotBlank() } ?: return@firstNotNullOfOrNull null
                val sha = rec.contentSha256?.takeIf { it == rawGroup.contentSha256 } ?: return@firstNotNullOfOrNull null
                VerifiedDuplicateBackupProof(googleMediaItemId = remoteId, contentSha256 = sha)
            }

            val primary = ordered.first()
            val anySynced = ordered.any { it.second == SyncStatus.SYNCED }
            val copies = ordered.mapIndexed { idx, (item, status, canDeleteLocal) ->
                DuplicateCopyEntry(
                    media = item,
                    isPrimaryKeep = idx == 0,
                    status = status,
                    canDeleteLocal = canDeleteLocal || (idx > 0 && verifiedCloudProof != null)
                )
            }
            val redundantCount = copies.size - 1
            val reclaimableBytes = rawGroup.sizeBytes * redundantCount
            val freeUpEligibleRedundant = copies
                .asSequence()
                .filter { !it.isPrimaryKeep && it.canDeleteLocal }
                .map { it.media }
                .toList()
            val needsBackupPrimaryId = if (
                !anySynced &&
                (primary.second == SyncStatus.PENDING || primary.second == SyncStatus.FAILED)
            ) {
                primary.first.mediaStoreId
            } else {
                null
            }

            groups.add(
                DuplicateMediaGroup(
                    contentSha256 = rawGroup.contentSha256,
                    sizeBytes = rawGroup.sizeBytes,
                    isVideo = rawGroup.isVideo,
                    copies = copies,
                    reclaimableBytes = reclaimableBytes,
                    freeUpEligibleRedundantItems = freeUpEligibleRedundant,
                    needsBackupPrimaryId = needsBackupPrimaryId,
                    verifiedCloudProof = verifiedCloudProof
                )
            )
            totalRedundantCount += redundantCount
            totalReclaimableBytes += reclaimableBytes
            allFreeUpEligibleRedundant.addAll(freeUpEligibleRedundant)
            allFreeUpEligibleBytes += rawGroup.sizeBytes * freeUpEligibleRedundant.size
            if (needsBackupPrimaryId != null) {
                primaryIdsNeedingBackup.add(needsBackupPrimaryId)
            }
        }

        groups.sortWith(
            compareByDescending<DuplicateMediaGroup> { it.reclaimableBytes }
                .thenByDescending { it.copies.size }
                .thenBy { it.contentSha256 }
                .thenBy { it.isVideo }
        )

        return DuplicateScanSummary(
            totalCandidatesHashed = raw.totalCandidatesHashed,
            unreadableSkippedCount = raw.unreadableSkippedCount,
            groups = groups,
            totalRedundantCount = totalRedundantCount,
            totalReclaimableBytes = totalReclaimableBytes,
            freeUpEligibleRedundantItems = allFreeUpEligibleRedundant,
            freeUpEligibleRedundantBytes = allFreeUpEligibleBytes,
            primaryIdsNeedingBackup = primaryIdsNeedingBackup
        )
    }

    private const val PROGRESS_EMIT_STEP = 4
}
