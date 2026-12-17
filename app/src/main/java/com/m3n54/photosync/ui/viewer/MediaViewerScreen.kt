package com.m3n54.photosync.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.ui.gallery.MediaItemWithStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaViewerScreen(
    items: List<MediaItemWithStatus>,
    initialMediaId: Long,
    isSignedIn: Boolean = true,
    isSyncRunning: Boolean = false,
    onBack: () -> Unit,
    onBackupSingle: (Long) -> Unit,
    onRequireSignIn: () -> Unit = {},
    onDeleteSingle: (LocalMediaItem) -> Unit
) {
    var hadItems by remember { mutableStateOf(items.isNotEmpty()) }
    LaunchedEffect(items.isEmpty()) {
        if (items.isNotEmpty()) {
            hadItems = true
        } else if (hadItems) {
            onBack()
        }
    }

    val startIndex = remember(initialMediaId, items.isEmpty()) {
        items.indexOfFirst { it.media.mediaStoreId == initialMediaId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { items.size })
    val current = items.getOrNull(pagerState.currentPage)
    var itemPendingDelete by remember { mutableStateOf<LocalMediaItem?>(null) }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.6f)),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = Color.White
                        )
                    }
                },
                title = {
                    Text(current?.media?.displayName.orEmpty(), color = Color.White, maxLines = 1)
                }
            )
        },
        bottomBar = {
            if (current != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (current.status == SyncStatus.FAILED && !current.errorMessage.isNullOrBlank()) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = current.errorMessage,
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${current.media.bucketName} • ${localizedStatusLabel(current.status)}",
                            color = Color.LightGray,
                            modifier = Modifier.weight(1f)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (current.status) {
                                SyncStatus.SYNCED -> {
                                    OutlinedButton(onClick = { itemPendingDelete = current.media }) {
                                        Icon(Icons.Default.Delete, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.viewer_delete_local))
                                    }
                                }
                                SyncStatus.LOCAL_DELETED -> Unit
                                else -> {
                                    val isUploading = current.status == SyncStatus.UPLOADING || isSyncRunning
                                    Button(
                                        enabled = !isUploading,
                                        onClick = {
                                            if (isSignedIn) onBackupSingle(current.media.mediaStoreId)
                                            else onRequireSignIn()
                                        }
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_cloud_upload),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            when {
                                                current.status == SyncStatus.UPLOADING -> stringResource(R.string.viewer_uploading)
                                                isSyncRunning -> stringResource(R.string.viewer_sync_running)
                                                isSignedIn -> stringResource(R.string.viewer_backup)
                                                else -> stringResource(R.string.viewer_login_first)
                                            }
                                        )
                                    }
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
            key = { index -> items.getOrNull(index)?.media?.mediaStoreId ?: index.toLong() },
            modifier = Modifier.fillMaxSize().padding(padding)
        ) { page ->
            val entry = items.getOrNull(page) ?: return@HorizontalPager
            val isActivePage = pagerState.settledPage == page
            if (entry.media.isVideo) {
                VideoPlayerBox(entry.media.contentUri.toString(), isActivePage)
            } else {
                ZoomableImageBox(entry.media)
            }
        }
    }

    itemPendingDelete?.let { candidate ->
        AlertDialog(
            onDismissRequest = { itemPendingDelete = null },
            title = { Text(stringResource(R.string.viewer_delete_confirm_title)) },
            text = {
                Text(stringResource(R.string.viewer_delete_confirm_body, candidate.displayName))
            },
            confirmButton = {
                Button(onClick = {
                    val target = candidate
                    itemPendingDelete = null
                    onDeleteSingle(target)
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { itemPendingDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun localizedStatusLabel(status: SyncStatus): String = when (status) {
    SyncStatus.PENDING -> stringResource(R.string.status_pending)
    SyncStatus.UPLOADING -> stringResource(R.string.status_uploading)
    SyncStatus.SYNCED -> stringResource(R.string.status_synced)
    SyncStatus.FAILED -> stringResource(R.string.status_failed)
    SyncStatus.LOCAL_DELETED -> stringResource(R.string.status_local_deleted)
}

@Composable
private fun ZoomableImageBox(item: LocalMediaItem) {
    var scale by remember(item.mediaStoreId) { mutableFloatStateOf(1f) }
    var offset by remember(item.mediaStoreId) { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(item.mediaStoreId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        val pointerCount = event.changes.count { it.pressed }

                        if (pointerCount >= 2 || scale > 1f) {
                            val newScale = (scale * zoomChange).coerceIn(1f, 4f)
                            scale = newScale
                            if (newScale > 1f) {
                                val maxX = (boxSize.width * (newScale - 1f)) / 2f
                                val maxY = (boxSize.height * (newScale - 1f)) / 2f
                                val nextX = (offset.x + panChange.x).coerceIn(-maxX, maxX)
                                val nextY = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                offset = Offset(nextX, nextY)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else {
                                offset = Offset.Zero
                            }
                        }
                    } while (event.changes.any { it.pressed })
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
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        )
    }
}

@Composable
private fun VideoPlayerBox(uriString: String, isActivePage: Boolean) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val player = remember(uriString) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uriString))
        }
    }

    LaunchedEffect(player, isActivePage) {
        if (isActivePage) {
            if (player.playbackState == ExoPlayer.STATE_IDLE) {
                player.prepare()
            }
        } else {
            player.pause()
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.release()
        }
    }

    AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
        update = { view -> view.player = player },
        onRelease = { view -> view.player = null },
        modifier = Modifier.fillMaxSize()
    )
}
