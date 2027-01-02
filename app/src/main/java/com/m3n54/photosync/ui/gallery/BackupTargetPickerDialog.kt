package com.m3n54.photosync.ui.gallery

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3n54.photosync.R
import com.m3n54.photosync.domain.BackupAlbumTarget
import kotlinx.coroutines.flow.StateFlow

private enum class BackupTargetMode {
    MATCH_LOCAL_FOLDER,
    CUSTOM_ALBUM,
    LIBRARY_ONLY
}

private const val MAX_DISPLAYED_ALBUM_CHIPS = 40

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackupTargetPickerDialog(
    itemCount: Int,
    albumPickerStateFlow: StateFlow<AlbumPickerState>,
    onRefreshAlbums: () -> Unit,
    onConfirm: (BackupAlbumTarget) -> Unit,
    onDismiss: () -> Unit
) {
    val pickerState by albumPickerStateFlow.collectAsStateWithLifecycle()
    var modeName by rememberSaveable { mutableStateOf(BackupTargetMode.MATCH_LOCAL_FOLDER.name) }
    val mode = remember(modeName) {
        BackupTargetMode.entries.firstOrNull { it.name == modeName } ?: BackupTargetMode.MATCH_LOCAL_FOLDER
    }
    var customAlbumInput by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) {
        onRefreshAlbums()
    }

    val sanitizedCustom = BackupAlbumTarget.sanitizeAlbumTitle(customAlbumInput)
    val resolvedTarget: BackupAlbumTarget? = when (mode) {
        BackupTargetMode.MATCH_LOCAL_FOLDER -> BackupAlbumTarget.MatchLocalFolder
        BackupTargetMode.CUSTOM_ALBUM -> sanitizedCustom?.let { BackupAlbumTarget.CustomAlbum(it) }
        BackupTargetMode.LIBRARY_ONLY -> BackupAlbumTarget.LibraryOnly
    }
    val visibleAlbumTitles = remember(pickerState.albumTitles, customAlbumInput) {
        val query = customAlbumInput.trim()
        val filtered = if (query.isEmpty()) {
            pickerState.albumTitles
        } else {
            pickerState.albumTitles.filter { it.contains(query, ignoreCase = true) }
        }
        filtered.take(MAX_DISPLAYED_ALBUM_CHIPS)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_target_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.backup_target_item_count, itemCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                BackupTargetOptionRow(
                    selected = mode == BackupTargetMode.MATCH_LOCAL_FOLDER,
                    title = stringResource(R.string.backup_target_match_folder_title),
                    subtitle = stringResource(R.string.backup_target_match_folder_subtitle),
                    onClick = { modeName = BackupTargetMode.MATCH_LOCAL_FOLDER.name }
                )

                BackupTargetOptionRow(
                    selected = mode == BackupTargetMode.CUSTOM_ALBUM,
                    title = stringResource(R.string.backup_target_custom_album_title),
                    subtitle = stringResource(R.string.backup_target_custom_album_subtitle),
                    onClick = { modeName = BackupTargetMode.CUSTOM_ALBUM.name }
                )

                if (mode == BackupTargetMode.CUSTOM_ALBUM) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (pickerState.isLoadingRemote) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        if (visibleAlbumTitles.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.backup_target_existing_albums_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                visibleAlbumTitles.forEach { albumTitle ->
                                    FilterChip(
                                        selected = sanitizedCustom == albumTitle,
                                        onClick = { customAlbumInput = albumTitle },
                                        label = { Text(albumTitle) }
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = customAlbumInput,
                            onValueChange = { next ->
                                customAlbumInput = next.take(BackupAlbumTarget.MAX_ALBUM_TITLE_LENGTH)
                            },
                            label = { Text(stringResource(R.string.backup_target_album_name_label)) },
                            placeholder = { Text(stringResource(R.string.backup_target_album_name_placeholder)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (pickerState.remoteError) {
                            Text(
                                text = stringResource(R.string.backup_target_remote_load_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Text(
                            text = stringResource(R.string.backup_target_app_albums_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                BackupTargetOptionRow(
                    selected = mode == BackupTargetMode.LIBRARY_ONLY,
                    title = stringResource(R.string.backup_target_library_only_title),
                    subtitle = stringResource(R.string.backup_target_library_only_subtitle),
                    onClick = { modeName = BackupTargetMode.LIBRARY_ONLY.name }
                )
            }
        },
        confirmButton = {
            Button(
                enabled = resolvedTarget != null,
                onClick = { resolvedTarget?.let(onConfirm) }
            ) {
                Text(stringResource(R.string.backup_target_confirm_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun BackupTargetOptionRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        RadioButton(
            selected = selected,
            onClick = null
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
