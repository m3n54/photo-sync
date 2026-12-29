package com.m3n54.photosync.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncPreferencesStoreTest {

    private lateinit var store: SyncPreferencesStore

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("photo_sync_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        store = SyncPreferencesStore(context)
    }

    @Test
    fun persistsAndUpdatesSyncSettings() {
        val initial = store.currentSettings()
        assertFalse(initial.autoBackupEnabled)
        assertTrue(initial.wifiOnly)
        assertFalse(initial.requireCharging)
        assertTrue(initial.monitorAllFolders)
        assertTrue(initial.monitoredFolders.isEmpty())
        assertEquals(SyncSettings.DEFAULT_GRID_COLUMNS, initial.galleryGridColumns)

        store.setAutoBackupEnabled(true)
        store.setWifiOnly(false)
        store.setRequireCharging(true)
        store.setMonitorAllFolders(false)
        store.toggleMonitoredFolder("Camera")
        store.toggleMonitoredFolder("WhatsApp Images")
        store.setIntervalHours(12L)

        val updated = store.currentSettings()
        assertTrue(updated.autoBackupEnabled)
        assertFalse(updated.wifiOnly)
        assertTrue(updated.requireCharging)
        assertFalse(updated.monitorAllFolders)
        assertEquals(setOf("Camera", "WhatsApp Images"), updated.monitoredFolders)
        assertEquals(12L, updated.intervalHours)
        assertEquals(updated, store.settings.value)

        store.toggleMonitoredFolder("Camera")
        assertEquals(setOf("WhatsApp Images"), store.currentSettings().monitoredFolders)
    }

    @Test
    fun concurrentUpdatesDoNotLoseChanges() {
        val threads = (1..20).map { idx ->
            Thread {
                store.toggleMonitoredFolder("Folder_$idx")
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(20, store.currentSettings().monitoredFolders.size)
    }

    @Test
    fun persistsAndClampsGalleryGridColumns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(SyncSettings.DEFAULT_GRID_COLUMNS, store.currentSettings().galleryGridColumns)
        assertEquals(3, store.currentSettings().galleryGridColumns)

        store.setGalleryGridColumns(5)
        assertEquals(5, store.currentSettings().galleryGridColumns)
        assertEquals(5, store.settings.value.galleryGridColumns)

        // New store instance reads persisted value
        val reloaded = SyncPreferencesStore(context)
        assertEquals(5, reloaded.currentSettings().galleryGridColumns)

        // Clamping lower and upper bounds
        store.setGalleryGridColumns(1)
        assertEquals(SyncSettings.MIN_GRID_COLUMNS, store.currentSettings().galleryGridColumns)

        store.setGalleryGridColumns(9)
        assertEquals(SyncSettings.MAX_GRID_COLUMNS, store.currentSettings().galleryGridColumns)

        // Out-of-range value written directly to SharedPreferences is clamped on read
        context.getSharedPreferences("photo_sync_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("gallery_grid_columns", 99)
            .commit()
        assertEquals(
            SyncSettings.MAX_GRID_COLUMNS,
            SyncPreferencesStore(context).currentSettings().galleryGridColumns
        )
    }

    @Test
    fun persistsAndNormalizesPreferredOAuthBrowserPackage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNull(store.currentSettings().preferredOAuthBrowserPackage)

        store.setPreferredOAuthBrowserPackage("  com.opera.browser  ")
        assertEquals("com.opera.browser", store.currentSettings().preferredOAuthBrowserPackage)
        assertEquals("com.opera.browser", SyncPreferencesStore(context).currentSettings().preferredOAuthBrowserPackage)

        store.setPreferredOAuthBrowserPackage("   ")
        assertNull(store.currentSettings().preferredOAuthBrowserPackage)
        assertNull(SyncPreferencesStore(context).currentSettings().preferredOAuthBrowserPackage)

        store.setPreferredOAuthBrowserPackage("org.mozilla.firefox")
        assertEquals("org.mozilla.firefox", store.currentSettings().preferredOAuthBrowserPackage)

        store.setPreferredOAuthBrowserPackage(null)
        assertNull(store.currentSettings().preferredOAuthBrowserPackage)
    }
}
