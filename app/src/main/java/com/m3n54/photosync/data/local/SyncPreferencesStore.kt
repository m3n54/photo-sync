package com.m3n54.photosync.data.local

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SyncSettings(
    val autoBackupEnabled: Boolean = false,
    val wifiOnly: Boolean = true,
    val requireCharging: Boolean = false,
    val monitorAllFolders: Boolean = true,
    val monitoredFolders: Set<String> = emptySet(),
    val intervalHours: Long = DEFAULT_INTERVAL_HOURS
) {
    companion object {
        const val DEFAULT_INTERVAL_HOURS = 6L
    }
}

class SyncPreferencesStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<SyncSettings> = _settings.asStateFlow()

    fun currentSettings(): SyncSettings = _settings.value

    fun setAutoBackupEnabled(enabled: Boolean) {
        update { copy(autoBackupEnabled = enabled) }
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        update { copy(wifiOnly = wifiOnly) }
    }

    fun setRequireCharging(requireCharging: Boolean) {
        update { copy(requireCharging = requireCharging) }
    }

    fun setMonitorAllFolders(monitorAll: Boolean) {
        update { copy(monitorAllFolders = monitorAll) }
    }

    fun toggleMonitoredFolder(bucketName: String) {
        update {
            val next = monitoredFolders.toMutableSet()
            if (!next.add(bucketName)) next.remove(bucketName)
            copy(monitoredFolders = next.toSet())
        }
    }

    fun setMonitoredFolders(folders: Set<String>) {
        update { copy(monitoredFolders = folders.toSet()) }
    }

    fun setIntervalHours(hours: Long) {
        val validHours = hours.coerceIn(1L, 24L)
        update { copy(intervalHours = validHours) }
    }

    private inline fun update(transform: SyncSettings.() -> SyncSettings) {
        val next = _settings.value.transform()
        prefs.edit()
            .putBoolean(KEY_AUTO_BACKUP, next.autoBackupEnabled)
            .putBoolean(KEY_WIFI_ONLY, next.wifiOnly)
            .putBoolean(KEY_REQUIRE_CHARGING, next.requireCharging)
            .putBoolean(KEY_MONITOR_ALL_FOLDERS, next.monitorAllFolders)
            .putStringSet(KEY_MONITORED_FOLDERS, next.monitoredFolders.toSet())
            .putLong(KEY_INTERVAL_HOURS, next.intervalHours)
            .apply()
        _settings.value = next
    }

    private fun readFromPrefs(): SyncSettings {
        val folders = prefs.getStringSet(KEY_MONITORED_FOLDERS, emptySet()).orEmpty().toSet()
        return SyncSettings(
            autoBackupEnabled = prefs.getBoolean(KEY_AUTO_BACKUP, false),
            wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
            requireCharging = prefs.getBoolean(KEY_REQUIRE_CHARGING, false),
            monitorAllFolders = prefs.getBoolean(KEY_MONITOR_ALL_FOLDERS, true),
            monitoredFolders = folders,
            intervalHours = prefs.getLong(KEY_INTERVAL_HOURS, SyncSettings.DEFAULT_INTERVAL_HOURS)
                .coerceIn(1L, 24L)
        )
    }

    companion object {
        private const val PREFS_NAME = "photo_sync_prefs"
        private const val KEY_AUTO_BACKUP = "auto_backup_enabled"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_REQUIRE_CHARGING = "require_charging"
        private const val KEY_MONITOR_ALL_FOLDERS = "monitor_all_folders"
        private const val KEY_MONITORED_FOLDERS = "monitored_folders"
        private const val KEY_INTERVAL_HOURS = "interval_hours"

        @Volatile
        private var INSTANCE: SyncPreferencesStore? = null

        fun getInstance(context: Context): SyncPreferencesStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SyncPreferencesStore(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
