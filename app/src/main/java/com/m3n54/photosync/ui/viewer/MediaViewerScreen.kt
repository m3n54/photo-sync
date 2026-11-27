package com.m3n54.photosync.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.ui.gallery.MediaItemWithStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaViewerScreen(
    items: List<MediaItemWithStatus>,
    initialMediaId: Long,
    isSignedIn: Boolean = true,
    onBack: () -> Unit,
    onBackupSingle: (Long) -> Unit,
    onRequireSignIn: () -> Unit = {},
    onDeleteSingle: (LocalMediaItem) -> Unit
) {
    val startIndex = items.indexOfFirst { it.media.mediaStoreId == initialMediaId }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { items.size })
    val current = items.getOrNull(pagerState.currentPage)

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.6f)),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali", tint = Color.White)
                    }
                },
                title = {
                    Text(current?.media?.displayName.orEmpty(), color = Color.White, maxLines = 1)
                }
            )
        },
        bottomBar = {
            if (current != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${current.media.bucketName} • ${current.status.name}",
                        color = Color.LightGray
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when (current.status) {
                            SyncStatus.SYNCED -> {
                                OutlinedButton(onClick = { onDeleteSingle(current.media) }) {
                                    Icon(Icons.Default.Delete, contentDescription = null)
                                    Text(" Hapus Lokal")
                                }
                            }
                            SyncStatus.LOCAL_DELETED -> Unit
                            else -> {
                                val isUploading = current.status == SyncStatus.UPLOADING
                                Button(
                                    enabled = !isUploading,
                                    onClick = {
                                        if (isSignedIn) onBackupSingle(current.media.mediaStoreId)
                                        else onRequireSignIn()
                                    }
                                ) {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null)
                                    Text(
                                        when {
                                            isUploading -> " Mengunggah..."
                                            isSignedIn -> " Backup"
                                            else -> " Login Dulu"
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().padding(padding)
        ) { page ->
            val entry = items[page]
            if (entry.media.isVideo) {
                VideoPlayerBox(entry.media.contentUri.toString())
            } else {
                ZoomableImageBox(entry.media)
            }
        }
    }
}

@Composable
private fun ZoomableImageBox(item: LocalMediaItem) {
    var scale by remember(item.mediaStoreId) { mutableFloatStateOf(1f) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.mediaStoreId) {
                detectTransformGestures { _, _, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 4f)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = item.contentUri,
            contentDescription = item.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(scaleX = scale, scaleY = scale)
        )
    }
}

@Composable
private fun VideoPlayerBox(uriString: String) {
    val context = LocalContext.current
    val player = remember(uriString) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uriString))
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
        modifier = Modifier.fillMaxSize()
    )
}
