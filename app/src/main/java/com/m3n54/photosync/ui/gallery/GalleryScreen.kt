package com.m3n54.photosync.ui.gallery

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    uiState: GalleryUiState,
    isSignedIn: Boolean,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onSelectBucket: (String?) -> Unit,
    onToggleSelect: (Long) -> Unit,
    onClearSelection: () -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onStartBackup: (List<Long>) -> Unit,
    onFreeUpSpace: (List<LocalMediaItem>) -> Unit,
    onDismissBackupSummary: () -> Unit = {},
    onOpenSettings: () -> Unit
) {
    var showFreeUpDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Personal Photos Sync") },
                actions = {
                    if (uiState.selectedIds.isNotEmpty()) {
                        TextButton(onClick = onClearSelection) { Text("Batal (${uiState.selectedIds.size})") }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Pengaturan")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!hasPermission) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Izinkan akses galeri foto & video untuk mulai mem-backup.")
                    Spacer(Modifier.size(12.dp))
                    Button(onClick = onRequestPermission) { Text("Berikan Izin Galeri") }
                    Spacer(Modifier.size(8.dp))
                    OutlinedButton(onClick = onOpenAppSettings) { Text("Buka Pengaturan Aplikasi") }
                }
                return@Scaffold
            }

            if (uiState.hasPartialMediaAccess) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Akses galeri sebagian aktif. Pilih foto tambahan atau beri akses penuh.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRequestPermission) { Text("Kelola") }
                    }
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "__all__") {
                    FilterChip(
                        selected = uiState.selectedBucket == null,
                        onClick = { onSelectBucket(null) },
                        label = { Text("Semua") }
                    )
                }
                items(uiState.buckets, key = { it }) { bucket ->
                    FilterChip(
                        selected = uiState.selectedBucket == bucket,
                        onClick = { onSelectBucket(bucket) },
                        label = { Text(bucket) }
                    )
                }
            }

            val progress = uiState.syncProgress
            if (progress.isRunning) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    val pctText = if (progress.currentBytesTotal > 0L) {
                        val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal).coerceIn(0L, 100L)
                        " ($pct%)"
                    } else ""
                    Text(
                        "Mengunggah ${progress.currentIndex}/${progress.totalCount}$pctText: ${progress.currentFileName}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    LinearProgressIndicator(
                        progress = { if (progress.totalCount > 0) progress.currentIndex.toFloat() / progress.totalCount else 0f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                }
            } else if (progress.authRequired) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.16f)),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Sesi Google kedaluwarsa. Login ulang via Opera.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Row {
                            TextButton(onClick = onDismissBackupSummary) { Text("Tutup") }
                            TextButton(onClick = onOpenSettings) { Text("Login Ulang") }
                        }
                    }
                }
            } else if (progress.completedCount > 0 || progress.failedCount > 0) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Backup selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissBackupSummary) { Text("Tutup") }
                    }
                }
            }

            val selectedPendingIds = remember(uiState.selectedIds, uiState.items) {
                val eligibleIds = uiState.items
                    .filter { it.status == SyncStatus.PENDING || it.status == SyncStatus.FAILED }
                    .map { it.media.mediaStoreId }
                    .toSet()
                uiState.selectedIds.filter { it in eligibleIds }
            }
            val pendingIds = if (uiState.selectedIds.isNotEmpty()) selectedPendingIds else uiState.pendingBackupIds

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        if (isSignedIn) onStartBackup(pendingIds) else onOpenSettings()
                    },
                    enabled = !progress.isRunning && (pendingIds.isNotEmpty() || !isSignedIn),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isSignedIn) "Backup (${pendingIds.size})" else "Login Opera Dulu")
                }

                OutlinedButton(
                    onClick = { showFreeUpDialog = true },
                    enabled = uiState.freeUpEligibleItems.isNotEmpty() && !progress.isRunning
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Free up (${uiState.freeUpEligibleItems.size})")
                }
            }

            LazyVerticalGrid(
                columns = GridCells.Adaptive(108.dp),
                contentPadding = PaddingValues(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f)
            ) {
                uiState.groupedSections.forEach { section ->
                    item(
                        key = "header_${section.dateLabel}",
                        contentType = "date_header",
                        span = { GridItemSpan(maxLineSpan) }
                    ) {
                        Text(
                            text = section.dateLabel,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                        )
                    }
                    items(
                        items = section.items,
                        key = { it.media.mediaStoreId },
                        contentType = { "media_tile" }
                    ) { entry ->
                        val isSelected = entry.media.mediaStoreId in uiState.selectedIds
                        MediaGridTile(
                            entry = entry,
                            isSelected = isSelected,
                            onClick = {
                                if (uiState.selectedIds.isNotEmpty()) onToggleSelect(entry.media.mediaStoreId)
                                else onOpenViewer(entry.media)
                            },
                            onLongClick = { onToggleSelect(entry.media.mediaStoreId) }
                        )
                    }
                }
            }
        }
    }

    if (showFreeUpDialog) {
        val mb = uiState.freeUpBytes / (1024.0 * 1024.0)
        AlertDialog(
            onDismissRequest = { showFreeUpDialog = false },
            title = { Text("Free up space") },
            text = {
                Text(
                    "Hapus ${uiState.freeUpEligibleItems.size} file (${String.format(Locale.US, "%.1f", mb)} MB) dari memori HP? " +
                        "Hanya file yang sudah terkonfirmasi sukses ter-backup ke Google Photos yang akan dihapus."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showFreeUpDialog = false
                    onFreeUpSpace(uiState.freeUpEligibleItems)
                }) {
                    Text("Lanjutkan")
                }
            },
            dismissButton = {
                TextButton(onClick = { showFreeUpDialog = false }) { Text("Batal") }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridTile(
    entry: MediaItemWithStatus,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val request = remember(entry.media.contentUri, entry.media.isVideo) {
        ImageRequest.Builder(context)
            .data(entry.media.contentUri)
            .apply { if (entry.media.isVideo) videoFrameMillis(500) }
            .crossfade(true)
            .build()
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .then(
                if (isSelected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp))
                else Modifier
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        AsyncImage(
            model = request,
            contentDescription = entry.media.displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (entry.media.isVideo) {
            Icon(
                imageVector = Icons.Default.PlayCircle,
                contentDescription = "Video",
                tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(32.dp)
            )
        }
        when (entry.status) {
            SyncStatus.UPLOADING -> Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .padding(2.dp)
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = Color.White,
                    modifier = Modifier.size(14.dp)
                )
            }
            SyncStatus.SYNCED -> Icon(
                Icons.Default.CheckCircle,
                contentDescription = "Tersimpan",
                tint = Color(0xFF10B981),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(18.dp)
            )
            SyncStatus.FAILED -> Icon(
                Icons.Default.Error,
                contentDescription = "Gagal",
                tint = Color(0xFFEF4444),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(18.dp)
            )
            else -> Unit
        }
    }
}
