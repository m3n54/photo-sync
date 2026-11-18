package com.m3n54.photosync.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    onLoginViaOpera: () -> Unit,
    onSignOut: () -> Unit,
    onSaveClientId: (String) -> Unit,
    onResetHistory: () -> Unit
) {
    var clientIdInput by remember(uiState.clientId) { mutableStateOf(uiState.clientId) }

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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Akun Google Pribadi (5 TB)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (uiState.isSignedIn) "Terhubung: ${uiState.email ?: "Akun aktif"}"
                        else "Belum login (OAuth akan dibuka lewat Opera / non-Chrome)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onLoginViaOpera) {
                            Text(if (uiState.isSignedIn) "Ganti / Login Ulang" else "Login via Opera")
                        }
                        if (uiState.isSignedIn) {
                            OutlinedButton(onClick = onSignOut) { Text("Keluar") }
                        }
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Android OAuth Client ID", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = clientIdInput,
                        onValueChange = { clientIdInput = it },
                        singleLine = true,
                        label = { Text("xxxx.apps.googleusercontent.com") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { onSaveClientId(clientIdInput) }) { Text("Simpan Client ID") }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-Backup Wi-Fi (Opsi B)", style = MaterialTheme.typography.titleMedium)
                        Text("Akan ditambahkan di fase berikutnya", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = false, onCheckedChange = null, enabled = false)
                }
            }

            OutlinedButton(onClick = onResetHistory, modifier = Modifier.fillMaxWidth()) {
                Text("Reset Riwayat Sync Lokal")
            }

            if (!uiState.statusMessage.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(uiState.statusMessage, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}
