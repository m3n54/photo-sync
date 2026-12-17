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
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    onLoginViaOpera: () -> Unit,
    onSignOut: () -> Unit,
    onToggleAutoBackup: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onToggleRequireCharging: (Boolean) -> Unit,
    onSelectIntervalHours: (Long) -> Unit,
    onRunAutoBackupNow: () -> Unit,
    onToggleMonitorAllFolders: (Boolean) -> Unit,
    onToggleMonitoredFolder: (String) -> Unit,
    onResetHistory: () -> Unit
) {
    var showSignOutDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }

    val syncSettings = uiState.syncSettings
    val folderChoices = remember(uiState.availableBuckets, syncSettings.monitoredFolders) {
        (uiState.availableBuckets + syncSettings.monitoredFolders).distinct().sorted()
    }
    val canLaunchLogin = uiState.isClientIdValid && uiState.resolvedBrowserName != null

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                title = { Text("Pengaturan & Akun") }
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
                    Text("Akun Google Pribadi (5 TB)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (uiState.isSignedIn) "Terhubung: ${uiState.email ?: "Akun aktif"}"
                        else "Belum login (OAuth akan dibuka lewat browser non-Chrome tepercaya)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        uiState.resolvedBrowserName?.let { "Browser OAuth terpilih: $it" }
                            ?: "Tidak ditemukan browser non-Chrome tepercaya (install Opera terlebih dahulu).",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (uiState.resolvedBrowserName != null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onLoginViaOpera,
                            enabled = canLaunchLogin
                        ) {
                            Text(
                                if (uiState.isSignedIn) "Ganti / Login Ulang"
                                else "Login via ${uiState.resolvedBrowserName ?: "Opera"}"
                            )
                        }
                        if (uiState.isSignedIn) {
                            OutlinedButton(onClick = { showSignOutDialog = true }) { Text("Keluar") }
                        }
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Konfigurasi OAuth Build-Time", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Google Android Client ID: ${uiState.clientId.ifBlank { "(Belum diisi di local.properties)" }}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Redirect scheme manifest: ${uiState.buildRedirectScheme}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!uiState.isClientIdValid) {
                        Text(
                            "GOOGLE_CLIENT_ID belum diisi atau formatnya tidak valid saat APK di-build. Isi di local.properties lalu rebuild APK.",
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
                            Text("Auto-Backup (Opsi B)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Sinkronisasi otomatis di latar belakang via WorkManager",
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
                        Text("Hanya via Wi-Fi", style = MaterialTheme.typography.bodyMedium)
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
                        Text("Hanya saat mengisi daya", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = syncSettings.requireCharging,
                            onCheckedChange = onToggleRequireCharging
                        )
                    }

                    Text("Interval berkala", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(6L, 12L, 24L).forEach { hours ->
                            FilterChip(
                                selected = syncSettings.intervalHours == hours,
                                onClick = { onSelectIntervalHours(hours) },
                                label = { Text("$hours jam") }
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onRunAutoBackupNow,
                        enabled = uiState.isSignedIn,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Jalankan Auto-Backup Sekarang")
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
                            Text("Folder yang Dipantau", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (syncSettings.monitorAllFolders) "Semua folder foto & video ikut di-backup"
                                else "${syncSettings.monitoredFolders.size} folder dipilih",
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
                                "Belum ada folder terdeteksi. Berikan izin galeri di layar utama terlebih dahulu.",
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

            OutlinedButton(onClick = { showResetDialog = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Reset Riwayat Sync Lokal")
            }

            if (!uiState.statusMessage.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(uiState.statusMessage, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text("Keluar dari akun?") },
            text = {
                Text("Token sesi akan dicabut dan riwayat sync serta peta album lokal akan dibersihkan dari perangkat.")
            },
            confirmButton = {
                Button(onClick = {
                    showSignOutDialog = false
                    onSignOut()
                }) {
                    Text("Keluar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) { Text("Batal") }
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Reset riwayat sync?") },
            text = {
                Text("Daftar status backup dan peta album lokal akan dihapus. File di HP dan di Google Photos tidak dihapus.")
            },
            confirmButton = {
                Button(onClick = {
                    showResetDialog = false
                    onResetHistory()
                }) {
                    Text("Lanjutkan")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) { Text("Batal") }
            }
        )
    }
}
