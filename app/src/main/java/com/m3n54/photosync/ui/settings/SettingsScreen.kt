package com.m3n54.photosync.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.m3n54.photosync.R
import com.m3n54.photosync.domain.OAuthBrowserOption
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    onSelectOAuthBrowser: (String) -> Unit = {},
    onLoginClick: (allowUnpinned: Boolean, expectedPackageName: String?) -> Unit,
    onSignOut: () -> Unit,
    onRecoverBackupHistory: () -> Unit = {},
    onToggleAutoBackup: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onToggleRequireCharging: (Boolean) -> Unit,
    onSelectIntervalHours: (Long) -> Unit,
    onRunAutoBackupNow: () -> Unit,
    onToggleMonitorAllFolders: (Boolean) -> Unit,
    onToggleMonitoredFolder: (String) -> Unit,
    onResetHistory: () -> Unit,
    onCheckForUpdates: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onCancelDownload: () -> Unit = {},
    onInstallUpdate: (File) -> Unit = {},
    onDismissUpdateDialog: () -> Unit = {}
) {
    var showSignOutDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var pendingUnpinnedBrowser by remember { mutableStateOf<OAuthBrowserOption?>(null) }

    val syncSettings = uiState.syncSettings
    val folderChoices = remember(uiState.availableBuckets, syncSettings.monitoredFolders) {
        (uiState.availableBuckets + syncSettings.monitoredFolders).distinct().sorted()
    }
    val selectedBrowser = uiState.selectedBrowser
    val canLaunchLogin = uiState.isClientIdValid && selectedBrowser != null

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                title = { Text(stringResource(R.string.settings_title)) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_account_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (uiState.isSignedIn) {
                            stringResource(
                                R.string.settings_account_connected,
                                uiState.email ?: stringResource(R.string.settings_account_active_fallback)
                            )
                        } else {
                            stringResource(R.string.settings_account_not_signed_in)
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (uiState.availableBrowsers.size > 1) {
                        Text(
                            stringResource(R.string.settings_browser_picker_label),
                            style = MaterialTheme.typography.bodySmall
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            uiState.availableBrowsers.forEach { browser ->
                                FilterChip(
                                    selected = selectedBrowser?.packageName == browser.packageName,
                                    onClick = { onSelectOAuthBrowser(browser.packageName) },
                                    label = {
                                        Text(
                                            if (browser.isVerifiedPinned) {
                                                browser.displayName
                                            } else {
                                                stringResource(
                                                    R.string.settings_browser_chip_unpinned,
                                                    browser.displayName
                                                )
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                    Text(
                        when {
                            selectedBrowser == null -> stringResource(R.string.settings_browser_missing)
                            selectedBrowser.isVerifiedPinned -> stringResource(
                                R.string.settings_browser_selected_verified,
                                selectedBrowser.displayName
                            )
                            else -> stringResource(
                                R.string.settings_browser_selected_unpinned_warning,
                                selectedBrowser.displayName
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selectedBrowser != null && selectedBrowser.isVerifiedPinned) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val target = selectedBrowser ?: return@Button
                                if (target.isVerifiedPinned) {
                                    onLoginClick(false, target.packageName)
                                } else {
                                    pendingUnpinnedBrowser = target
                                }
                            },
                            enabled = canLaunchLogin && !uiState.isAuthTransitionInProgress
                        ) {
                            val browserLabel = selectedBrowser?.displayName ?: "Browser"
                            Text(
                                if (uiState.isSignedIn) {
                                    stringResource(R.string.settings_btn_switch_account_browser, browserLabel)
                                } else {
                                    stringResource(R.string.settings_btn_login_browser, browserLabel)
                                }
                            )
                        }
                        if (uiState.isSignedIn) {
                            OutlinedButton(
                                onClick = { showSignOutDialog = true },
                                enabled = !uiState.isAuthTransitionInProgress
                            ) {
                                Text(stringResource(R.string.settings_btn_sign_out))
                            }
                        }
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_recover_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_recover_subtitle),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedButton(
                        onClick = onRecoverBackupHistory,
                        enabled = uiState.isSignedIn && !uiState.isRecoveringHistory,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (uiState.isRecoveringHistory) stringResource(R.string.settings_recover_running)
                            else stringResource(R.string.settings_recover_button)
                        )
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_oauth_config_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(
                            R.string.settings_client_id_label,
                            uiState.clientId.ifBlank { stringResource(R.string.settings_client_id_empty) }
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        stringResource(R.string.settings_redirect_scheme_label, uiState.buildRedirectScheme),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!uiState.isClientIdValid) {
                        Text(
                            stringResource(R.string.settings_client_id_invalid_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_autobackup_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.settings_autobackup_subtitle),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = syncSettings.autoBackupEnabled,
                            onCheckedChange = onToggleAutoBackup
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_wifi_only), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = syncSettings.wifiOnly,
                            onCheckedChange = onToggleWifiOnly
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_charging_only), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = syncSettings.requireCharging,
                            onCheckedChange = onToggleRequireCharging
                        )
                    }

                    Text(stringResource(R.string.settings_interval_label), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(6L, 12L, 24L).forEach { hours ->
                            FilterChip(
                                selected = syncSettings.intervalHours == hours,
                                onClick = { onSelectIntervalHours(hours) },
                                label = { Text(stringResource(R.string.settings_interval_hours, hours)) }
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onRunAutoBackupNow,
                        enabled = uiState.isSignedIn,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.settings_run_autobackup_now))
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_folders_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (syncSettings.monitorAllFolders) stringResource(R.string.settings_folders_all)
                                else stringResource(R.string.settings_folders_selected_count, syncSettings.monitoredFolders.size),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = syncSettings.monitorAllFolders,
                            onCheckedChange = onToggleMonitorAllFolders
                        )
                    }

                    if (!syncSettings.monitorAllFolders) {
                        if (folderChoices.isEmpty()) {
                            Text(
                                stringResource(R.string.settings_folders_empty),
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                folderChoices.forEach { bucket ->
                                    FilterChip(
                                        selected = bucket in syncSettings.monitoredFolders,
                                        onClick = { onToggleMonitoredFolder(bucket) },
                                        label = { Text(bucket) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_update_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_update_current_version, uiState.currentVersionName),
                        style = MaterialTheme.typography.bodySmall
                    )
                    when (val state = uiState.updateState) {
                        is AppUpdateState.UpToDate -> Text(
                            stringResource(R.string.settings_update_up_to_date, state.currentVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        is AppUpdateState.NoReleasePublished -> Text(
                            stringResource(R.string.settings_update_no_release, state.currentVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        is AppUpdateState.Error -> Text(
                            state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        else -> Unit
                    }
                    OutlinedButton(
                        onClick = onCheckForUpdates,
                        enabled = uiState.updateState !is AppUpdateState.Checking &&
                            uiState.updateState !is AppUpdateState.Downloading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (uiState.updateState is AppUpdateState.Checking) {
                                stringResource(R.string.settings_update_checking)
                            } else {
                                stringResource(R.string.settings_update_check_button)
                            }
                        )
                    }
                }
            }

            OutlinedButton(onClick = { showResetDialog = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_reset_history))
            }

            if (!uiState.statusMessage.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(uiState.statusMessage, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }

    val confirmUnpinned = pendingUnpinnedBrowser
    if (confirmUnpinned != null) {
        AlertDialog(
            onDismissRequest = { pendingUnpinnedBrowser = null },
            title = {
                Text(
                    stringResource(
                        R.string.settings_unpinned_browser_confirm_title,
                        confirmUnpinned.displayName
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        R.string.settings_unpinned_browser_confirm_body,
                        confirmUnpinned.displayName,
                        confirmUnpinned.packageName
                    )
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingUnpinnedBrowser = null
                    onLoginClick(true, confirmUnpinned.packageName)
                }) {
                    Text(stringResource(R.string.settings_unpinned_browser_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUnpinnedBrowser = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text(stringResource(R.string.settings_sign_out_confirm_title)) },
            text = { Text(stringResource(R.string.settings_sign_out_confirm_body)) },
            confirmButton = {
                Button(onClick = {
                    showSignOutDialog = false
                    onSignOut()
                }) {
                    Text(stringResource(R.string.settings_btn_sign_out))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.settings_reset_confirm_title)) },
            text = { Text(stringResource(R.string.settings_reset_confirm_body)) },
            confirmButton = {
                Button(onClick = {
                    showResetDialog = false
                    onResetHistory()
                }) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    val activeUpdateState = uiState.updateState
    val activeInfo = when (activeUpdateState) {
        is AppUpdateState.Available -> activeUpdateState.info
        is AppUpdateState.Downloading -> activeUpdateState.info
        is AppUpdateState.ReadyToInstall -> activeUpdateState.info
        else -> null
    }
    if (activeInfo != null) {
        val info = activeInfo
        val sizeMb = if (info.apkSizeBytes > 0L) {
            String.format(Locale.forLanguageTag("id-ID"), "%.1f", info.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "?"
        }

        AlertDialog(
            onDismissRequest = {
                if (activeUpdateState !is AppUpdateState.Downloading) onDismissUpdateDialog()
            },
            title = { Text(stringResource(R.string.settings_update_dialog_title, info.versionTag)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.settings_update_size_label, sizeMb),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        info.changelog.ifBlank { stringResource(R.string.settings_update_no_changelog) },
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (activeUpdateState is AppUpdateState.Downloading) {
                        Text(
                            stringResource(R.string.settings_update_downloading, activeUpdateState.progressPercent),
                            style = MaterialTheme.typography.bodySmall
                        )
                        LinearProgressIndicator(
                            progress = { activeUpdateState.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (activeUpdateState is AppUpdateState.ReadyToInstall) {
                        Text(
                            stringResource(R.string.settings_update_ready),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        if (!activeUpdateState.installMessage.isNullOrBlank()) {
                            Text(
                                activeUpdateState.installMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            },
            confirmButton = {
                when (activeUpdateState) {
                    is AppUpdateState.Available -> Button(onClick = onDownloadUpdate) {
                        Text(stringResource(R.string.settings_update_btn_download))
                    }
                    is AppUpdateState.ReadyToInstall -> Button(
                        onClick = { onInstallUpdate(activeUpdateState.apkFile) }
                    ) {
                        Text(stringResource(R.string.settings_update_btn_install))
                    }
                    is AppUpdateState.Downloading -> Unit
                    else -> Unit
                }
            },
            dismissButton = {
                if (activeUpdateState is AppUpdateState.Downloading) {
                    TextButton(onClick = onCancelDownload) {
                        Text(stringResource(R.string.settings_update_btn_cancel))
                    }
                } else {
                    TextButton(onClick = onDismissUpdateDialog) {
                        Text(stringResource(R.string.settings_update_btn_later))
                    }
                }
            }
        )
    }
}
