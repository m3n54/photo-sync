# Personal Photos Sync — Ultra Review Remediation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Remediate every verified P0 (7), P1 (10), and P2 (8) finding from the Ultra Review of Personal Photos Sync so the app guarantees zero data loss, secure Opera-prioritized non-Chrome OAuth, true chunked resumable uploads, clean `AppContainer` DI, smooth gallery/viewer performance, zero Android Lint errors, and R8-hardened release builds.

**Architecture:** Reorganize the single-module Android app (`app/`) around clean unidirectional dependencies (`ui -> domain <- data/auth`, with composition wired inside `di/AppContainer.kt` owned by `PhotoSyncApp`). Protect local media deletion and sync state with Room v2 (`contentSha256`, indexed status/fingerprint, `exportSchema = true`, `MIGRATION_1_2`), true 8 MB chunked resumable uploads with `X-Goog-Upload-Command: query` recovery and cancellable OkHttp, strict browser allowlist pinning in AppAuth, and backgrounded StateFlow projections.

**Tech Stack:** Kotlin 2.0.21, Android Gradle Plugin 8.7.3, Jetpack Compose (BOM 2024.10.01), Material 3, Navigation Compose 2.8.3 (type-safe `@Serializable` routes), AppAuth-Android 0.11.1, AndroidX Security Crypto 1.1.0, Room 2.6.1 (KSP + exported schemas), OkHttp 4.12.0, Kotlinx Serialization 1.7.3, Coil 2.7.0 (`VideoFrameDecoder`), AndroidX Media3 ExoPlayer 1.4.1, WorkManager 2.10.0, JUnit4 + Robolectric + MockWebServer + Coroutines Test.

**Spec:** `docs/superpowers/specs/2026-11-17-personal-photos-sync-design.md`

## Global Constraints

- Target directory: `C:\Menza\photo-sync`, package ID: `com.m3n54.photosync`, `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, Java/Kotlin JVM target `17`.
- Never add any account to Android `AccountManager`; store `AuthState` solely in `EncryptedSharedPreferences`.
- Never open `com.android.chrome` (or Chrome Beta/Dev/Canary) during OAuth; enforce an explicit allowlist of trusted non-Chrome browsers prioritizing Opera (`com.opera.browser`, `com.opera.touch`, `com.opera.gx`, `com.opera.mini.native`) with fallback to Firefox/Brave/Edge/Samsung Internet/Vivaldi, and construct `AuthorizationService` pinned to the selected browser descriptor so AppAuth never overwrites Opera.
- Client ID in Settings is read-only and sourced exclusively from build-time `BuildConfig.GOOGLE_CLIENT_ID` (`.trim()`ed in `app/build.gradle.kts`) and `BuildConfig.OAUTH_REDIRECT_SCHEME`, validated against `^[0-9]+-[A-Za-z0-9_-]+\.apps\.googleusercontent\.com$` before launching OAuth.
- Scopes: `https://www.googleapis.com/auth/photoslibrary.appendonly`, `https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata`, `openid`, `email`, `profile`.
- Google Photos `mediaItems:batchCreate` hard limit is **50 items per request**; commit incrementally per bucket in chunks of at most 50 items.
- Deduplication & Free up space safety: compute in-stream SHA-256 content hashes stored in Room v2 (`SyncedItemEntity.contentSha256`), require matching `fingerprint` on `mediaStoreId` hits (in-place edits become `PENDING`), require matching `mediaStoreId` + `fingerprint` + non-blank `googleMediaItemId`, and re-verify live `MediaStore` metadata + SHA-256 immediately before deleting.
- Preserve full `minSdk = 26` support: fix Android 8–10 legacy deletion (`WRITE_EXTERNAL_STORAGE maxSdkVersion="28"`, API 29 `RecoverableSecurityException` via `IntentSenderRequest`, `Dispatchers.IO`, mark `LOCAL_DELETED` only for actually deleted IDs) and Android 14+ partial access (`READ_MEDIA_VISUAL_USER_SELECTED`).
- Single-account clean state: on Sign-Out (behind confirmation dialog) or login to a different Google `accountSub`, cancel WorkManager jobs, stop `BackupForegroundService`, revoke tokens at `https://oauth2.googleapis.com/revoke`, clear `EncryptedAuthStore` synchronously (`.commit()`), clear `BackupProgressBus`, and wipe `synced_items` + `folder_album_map`.
- Default UI/notification language is Indonesian in `res/values/strings.xml` with consistent technical terms (`Backup`, `Free up space`).

---

## File Structure Map

### Files to Create
- `app/src/main/res/xml/data_extraction_rules.xml` — Android 12+ cloud-backup and D2D transfer exclusion rules.
- `app/src/main/res/xml/backup_rules.xml` — API 26–30 full-backup exclusion rules.
- `app/src/main/res/xml/network_security_config.xml` — HTTPS-only cleartext denial across API 26–35.
- `app/schemas/com.m3n54.photosync.data.local.SyncDatabase/1.json` — Committed v1 Room schema baseline for migration testing.
- `app/src/main/java/com/m3n54/photosync/domain/AuthModels.kt` — `AuthExpiredException`, `AuthSession`, `AuthTokenProvider`, `OAuthClientIdValidator`.
- `app/src/main/java/com/m3n54/photosync/domain/PhotosRemoteGateway.kt` — Domain remote contract (`PhotosRemoteGateway`, `UploadResult`, `RemoteAlbumInfo`, `BatchUploadItem`, `BatchCreateOutcome`, `HttpApiException`).
- `app/src/main/java/com/m3n54/photosync/data/media/ContentHasher.kt` — Streaming SHA-256 computation utility for `ContentResolver` URIs.
- `app/src/main/java/com/m3n54/photosync/data/remote/OkHttpCancellable.kt` — Cancellable `suspend fun Call.await(): Response` bridging OkHttp `enqueue` to coroutine cancellation.
- `app/src/main/java/com/m3n54/photosync/data/media/MediaCacheRepository.kt` — Shared cached `StateFlow<List<LocalMediaItem>>` preventing duplicate MediaStore scans.
- `app/src/main/java/com/m3n54/photosync/service/SyncRunCoordinator.kt` — Shared locked sync orchestration, stale `UPLOADING` recovery, and notification emission used by Service and Worker.
- `app/src/main/java/com/m3n54/photosync/di/AppContainer.kt` — Application-scoped dependency container (`OkHttpClient`, `SyncDatabase`, `GoogleAuthManager`, `MediaCacheRepository`, `SyncRunCoordinator`, `ViewModelProvider.Factory`, `WorkerFactory`).
- `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml` — Adaptive launcher icon definitions.
- `app/src/main/res/drawable/ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_stat_backup.xml`, `ic_cloud_upload.xml`, `ic_delete_sweep.xml`, `ic_error.xml`, `ic_play_circle.xml` — Lightweight app, notification, and UI vector assets replacing `material-icons-extended`.
- Tests:
  - `app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseMigrationTest.kt`
  - `app/src/test/java/com/m3n54/photosync/auth/GoogleAuthManagerTest.kt`
  - `app/src/test/java/com/m3n54/photosync/data/media/MediaDeleteHelperTest.kt`
  - `app/src/test/java/com/m3n54/photosync/data/media/MediaPermissionsHelperTest.kt`
  - `app/src/test/java/com/m3n54/photosync/domain/AlbumResolverTest.kt`
  - `app/src/test/java/com/m3n54/photosync/service/BackupProgressBusTest.kt`
  - `app/src/test/java/com/m3n54/photosync/service/BackupNotificationHelperTest.kt`
  - `app/src/test/java/com/m3n54/photosync/service/AutoBackupWorkerTest.kt`
  - `app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt`

### Files to Modify
- `gradle/libs.versions.toml` — Upgrade `securityCrypto = "1.1.0"`; remove unused `androidxJunit` and `androidxMaterialIconsExtended` (once Task 12 replaces icons).
- `app/build.gradle.kts` — `.trim()` `GOOGLE_CLIENT_ID`, add `ksp { arg("room.schemaLocation", ...) }`, enable `isMinifyEnabled = true` and `isShrinkResources = true` for `release`, remove `material-icons-extended` in Task 12.
- `app/proguard-rules.pro` — R8 keep rules for WorkManager, `@Serializable` models/routes, Room, AppAuth, Security-Crypto/Tink, OkHttp, Media3.
- `app/src/main/AndroidManifest.xml` — Fix `AppLinkUrlError` (remove `android:path`), add permissions (`WRITE_EXTERNAL_STORAGE maxSdkVersion="28"`, `READ_MEDIA_VISUAL_USER_SELECTED`, `WAKE_LOCK`), `dataExtractionRules`, `fullBackupContent`, `networkSecurityConfig`, `usesCleartextTraffic="false"`, `icon`/`roundIcon`.
- `app/src/main/res/values/strings.xml` — Full Indonesian UI and notification string resources.
- `app/src/main/java/com/m3n54/photosync/auth/*` — `NonChromeBrowserMatcher.kt`, `EncryptedAuthStore.kt`, `GoogleAuthManager.kt`.
- `app/src/main/java/com/m3n54/photosync/data/local/*` — `SyncedItemEntity.kt`, `SyncItemDao.kt`, `FolderAlbumDao.kt`, `SyncDatabase.kt`, `SyncPreferencesStore.kt`.
- `app/src/main/java/com/m3n54/photosync/data/media/*` — `MediaStoreRepository.kt`, `MediaDeleteHelper.kt`, `MediaPermissionsHelper.kt`.
- `app/src/main/java/com/m3n54/photosync/data/remote/*` — `ContentUriRequestBody.kt`, `PhotosApiModels.kt`, `PhotosApiClient.kt`.
- `app/src/main/java/com/m3n54/photosync/domain/*` — `DuplicateChecker.kt`, `PendingQueueFilter.kt`, `RetryPolicy.kt`, `AlbumResolver.kt`, `SyncEngine.kt`.
- `app/src/main/java/com/m3n54/photosync/service/*` — `BackupProgressBus.kt`, `BackupNotificationHelper.kt`, `BackupForegroundService.kt`, `AutoBackupWorker.kt`, `AutoBackupScheduler.kt`.
- `app/src/main/java/com/m3n54/photosync/ui/*` — `GalleryViewModel.kt`, `GalleryScreen.kt`, `MediaViewerScreen.kt`, `SettingsViewModel.kt`, `SettingsScreen.kt`, `Theme.kt`.
- `app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`, `MainActivity.kt`, `README.md`.
- Existing tests updated for expanded behavior: `BuildConfigTest.kt`, `SyncDatabaseTest.kt`, `SyncPreferencesStoreTest.kt`, `NonChromeBrowserMatcherTest.kt`, `DuplicateCheckerTest.kt`, `PendingQueueFilterTest.kt`, `PhotosApiClientTest.kt`, `RetryPolicyTest.kt`, `SyncEngineTest.kt`, `AutoBackupSchedulerTest.kt`, `GalleryViewModelTest.kt`.

### Files to Delete
- `app/src/main/java/com/m3n54/photosync/domain/SyncEngineFactory.kt` — Replaced by `di/AppContainer.kt` in Task 7.

---

## Milestone 1 — P0 Blockers: Security, Data Integrity, Sync Reliability & Lint Fix

### Task 1: Build/Manifest Hardening, Lint Fix (`AppLinkUrlError`), Security-Crypto `1.1.0`, & Extraction/Network Rules

**Files:**
- Modify: `gradle/libs.versions.toml:11,21,55`
- Modify: `app/build.gradle.kts:8-22,38-40`
- Modify: `app/src/main/AndroidManifest.xml:5-64`
- Create: `app/src/main/res/xml/data_extraction_rules.xml`
- Create: `app/src/main/res/xml/backup_rules.xml`
- Create: `app/src/main/res/xml/network_security_config.xml`
- Test: `app/src/test/java/com/m3n54/photosync/BuildConfigTest.kt`

**Interfaces:**
- Produces: Clean `:app:lintDebug` with 0 `AppLinkUrlError`, `BuildConfig` trimmed client ID, `app/schemas` KSP export configuration, and Android 8–15 manifest security/permission declarations.

- [ ] **Step 1: Update `BuildConfigTest.kt` to validate scheme prefix formatting and whitespace trimming**

```kotlin
package com.m3n54.photosync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildConfigTest {
    @Test
    fun oauthRedirectSchemeHasNoWhitespaceAndValidPrefix() {
        val scheme = BuildConfig.OAUTH_REDIRECT_SCHEME
        assertTrue(scheme.isNotBlank())
        assertEquals(scheme.trim(), scheme)
        assertFalse(scheme.contains(" "))
        assertTrue(
            scheme == "com.m3n54.photosync" ||
                scheme.startsWith("com.googleusercontent.apps.")
        )
    }
}
```

- [ ] **Step 2: Run existing unit tests and lint to confirm baseline state**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug --console=plain`
Expected: `testDebugUnitTest` PASS, `lintDebug` FAIL with `AndroidManifest.xml:53: Error: At least one host must be specified [AppLinkUrlError]`.

- [ ] **Step 3: Create `data_extraction_rules.xml`, `backup_rules.xml`, and `network_security_config.xml`**

Create `app/src/main/res/xml/data_extraction_rules.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
    </cloud-backup>
    <device-transfer>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
    </device-transfer>
</data-extraction-rules>
```

Create `app/src/main/res/xml/backup_rules.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
    <exclude domain="root" path="." />
    <exclude domain="file" path="." />
    <exclude domain="database" path="." />
    <exclude domain="sharedpref" path="." />
</full-backup-content>
```

Create `app/src/main/res/xml/network_security_config.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <base-config cleartextTrafficPermitted="false" />
</network-security-config>
```

- [ ] **Step 4: Update `gradle/libs.versions.toml`, `app/build.gradle.kts`, and `app/src/main/AndroidManifest.xml`**

In `gradle/libs.versions.toml`:
- Change line 11 to `securityCrypto = "1.1.0"`
- Remove unused lines 21 (`androidxJunit = "1.2.1"`) and 55 (`androidx-junit = { group = "androidx.test.ext", name = "junit", version.ref = "androidxJunit" }`).

In `app/build.gradle.kts`:
- Update lines 16–22 to trim `GOOGLE_CLIENT_ID`:
```kotlin
val googleClientId = localProps.getProperty("GOOGLE_CLIENT_ID", "").trim()
val clientIdPrefix = googleClientId.substringBefore(".apps.googleusercontent.com", "").trim()
val oauthRedirectScheme = if (clientIdPrefix.isNotBlank() && googleClientId.endsWith(".apps.googleusercontent.com")) {
    "com.googleusercontent.apps.$clientIdPrefix"
} else {
    "com.m3n54.photosync"
}
```
- Add `ksp` block right after `plugins { ... }`:
```kotlin
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
```

Replace `app/src/main/AndroidManifest.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED" />
    <uses-permission
        android:name="android.permission.READ_EXTERNAL_STORAGE"
        android:maxSdkVersion="32" />
    <uses-permission
        android:name="android.permission.WRITE_EXTERNAL_STORAGE"
        android:maxSdkVersion="28"
        tools:ignore="ScopedStorage" />

    <queries>
        <package android:name="com.opera.browser" />
        <package android:name="com.opera.mini.native" />
        <package android:name="com.opera.touch" />
        <package android:name="com.opera.gx" />
        <package android:name="org.mozilla.firefox" />
        <package android:name="com.brave.browser" />
        <package android:name="com.microsoft.emmx" />
        <package android:name="com.sec.android.app.sbrowser" />
        <package android:name="com.vivaldi.browser" />
        <intent>
            <action android:name="android.intent.action.VIEW" />
            <category android:name="android.intent.category.BROWSABLE" />
            <data android:scheme="https" />
        </intent>
    </queries>

    <application
        android:name=".PhotoSyncApp"
        android:allowBackup="false"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:fullBackupContent="@xml/backup_rules"
        android:networkSecurityConfig="@xml/network_security_config"
        android:usesCleartextTraffic="false"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@android:style/Theme.Material.NoActionBar">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:exported="true"
            tools:node="replace">
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="${appAuthRedirectScheme}" />
            </intent-filter>
        </activity>

        <service
            android:name=".service.BackupForegroundService"
            android:exported="false"
            android:foregroundServiceType="dataSync" />
    </application>
</manifest>
```

- [ ] **Step 5: Run tests and lint to verify `AppLinkUrlError` is gone**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug --console=plain`
Expected: PASS (`testDebugUnitTest` passes, `lintDebug` reports 0 errors and 0 `DataExtractionRules` / `SelectedPhotoAccess` warnings).

- [ ] **Step 6: Commit**

```bash
git add gradle/libs.versions.toml app/build.gradle.kts app/src/main/AndroidManifest.xml app/src/main/res/xml/ app/src/test/java/com/m3n54/photosync/BuildConfigTest.kt
git commit -m "fix(build): fix AppLinkUrlError lint, harden manifest permissions, and upgrade security-crypto"
```

---

### Task 2: Room v2 Schema Export, Indices, `contentSha256`, Chunked `updateStatusForIds`, `Migration(1, 2)` & Thread-Safe `SyncPreferencesStore`

**Files:**
- Create: `app/schemas/com.m3n54.photosync.data.local.SyncDatabase/1.json`
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/SyncedItemEntity.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/SyncItemDao.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/FolderAlbumDao.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/SyncDatabase.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/SyncPreferencesStore.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseTest.kt`
- Create: `app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseMigrationTest.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/data/local/SyncPreferencesStoreTest.kt`

**Interfaces:**
- Produces:
  - `SyncedItemEntity.contentSha256: String? = null` (persisted in Room v2 with `Index("status")` & `Index("fingerprint")`).
  - `SyncItemDao.updateStatusForIds(ids: List<Long>, status: SyncStatus, updatedAt: Long)` (chunked by 500 inside `@Transaction`).
  - `SyncItemDao.resetStaleStatus(fromStatus: SyncStatus, toStatus: SyncStatus, updatedAt: Long)`.
  - `SyncItemDao.getByIds(ids: List<Long>): List<SyncedItemEntity>` (chunked by 500).
  - `FolderAlbumDao.deleteByBucket(bucketName: String)` and `FolderAlbumDao.upsertAll(entities: List<FolderAlbumEntity>)`.
  - `SyncDatabase.MIGRATION_1_2` (`Migration(1, 2)`).
  - Thread-safe `SyncPreferencesStore` (internal constructor, `getInstance(context)` singleton, no dead `setMonitoredFolders`).

- [ ] **Step 1: Write failing tests in `SyncDatabaseTest.kt`, `SyncDatabaseMigrationTest.kt`, and `SyncPreferencesStoreTest.kt`**

Add to `app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseTest.kt`:
```kotlin
    @Test
    fun updateStatusForIdsChunksOver1200IdsWithoutSqliteVariableOverflow() = runTest {
        val entities = (1L..1205L).map { id ->
            SyncedItemEntity(
                mediaStoreId = id,
                fingerprint = "fp_$id",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 100L,
                status = SyncStatus.SYNCED,
                googleMediaItemId = "g$id",
                googleAlbumId = "a1",
                errorMessage = null,
                updatedAt = 10L,
                contentSha256 = "sha_$id"
            )
        }
        db.syncItemDao().upsertAll(entities)

        val ids = entities.map { it.mediaStoreId }
        db.syncItemDao().updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, 200L)

        val deleted = db.syncItemDao().getByStatus(SyncStatus.LOCAL_DELETED)
        assertEquals(1205, deleted.size)
        assertEquals("sha_1205", deleted.first { it.mediaStoreId == 1205L }.contentSha256)

        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "alb1", "Camera", 10L))
        db.folderAlbumDao().deleteByBucket("Camera")
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
    }
```

Create `app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseMigrationTest.kt`:
```kotlin
package com.m3n54.photosync.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncDatabaseMigrationTest {

    @Test
    fun migratesV1ToV2PreservingExistingRowsAndAddingIndices() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_${System.nanoTime()}.db"

        val v1Callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `synced_items` (
                        `mediaStoreId` INTEGER NOT NULL,
                        `fingerprint` TEXT NOT NULL,
                        `bucketName` TEXT NOT NULL,
                        `mimeType` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `googleMediaItemId` TEXT,
                        `googleAlbumId` TEXT,
                        `errorMessage` TEXT,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`mediaStoreId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `folder_album_map` (
                        `bucketName` TEXT NOT NULL,
                        `googleAlbumId` TEXT NOT NULL,
                        `albumTitle` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`bucketName`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `synced_items`
                    VALUES (42, 'IMG_42.jpg_1024_100', 'Camera', 'image/jpeg', 1024, 'SYNCED', 'g42', 'alb1', NULL, 555)
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT INTO `folder_album_map` VALUES ('Camera', 'alb1', 'Camera', 555)"
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(v1Callback)
                .build()
        )
        v1Helper.writableDatabase.close()
        v1Helper.close()

        val migratedDb = Room.databaseBuilder(context, SyncDatabase::class.java, dbName)
            .addMigrations(SyncDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val items = migratedDb.syncItemDao().getAll()
            assertEquals(1, items.size)
            assertEquals(42L, items.first().mediaStoreId)
            assertEquals(SyncStatus.SYNCED, items.first().status)
            assertNull(items.first().contentSha256)
            assertEquals("alb1", migratedDb.folderAlbumDao().getByBucket("Camera")?.googleAlbumId)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
```

Add concurrency test to `app/src/test/java/com/m3n54/photosync/data/local/SyncPreferencesStoreTest.kt`:
```kotlin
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
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.local.*" --console=plain`
Expected: FAIL (compile errors: missing `contentSha256`, `MIGRATION_1_2`, `deleteByBucket`).

- [ ] **Step 3: Create committed v1 schema baseline `app/schemas/com.m3n54.photosync.data.local.SyncDatabase/1.json`**

```json
{
  "formatVersion": 1,
  "database": {
    "version": 1,
    "identityHash": "baseline-v1",
    "entities": [
      {
        "tableName": "synced_items",
        "createSql": "CREATE TABLE IF NOT EXISTS `${TABLE_NAME}` (`mediaStoreId` INTEGER NOT NULL, `fingerprint` TEXT NOT NULL, `bucketName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `status` TEXT NOT NULL, `googleMediaItemId` TEXT, `googleAlbumId` TEXT, `errorMessage` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`mediaStoreId`))",
        "fields": [
          { "fieldPath": "mediaStoreId", "columnName": "mediaStoreId", "affinity": "INTEGER", "notNull": true },
          { "fieldPath": "fingerprint", "columnName": "fingerprint", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "bucketName", "columnName": "bucketName", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "mimeType", "columnName": "mimeType", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "sizeBytes", "columnName": "sizeBytes", "affinity": "INTEGER", "notNull": true },
          { "fieldPath": "status", "columnName": "status", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "googleMediaItemId", "columnName": "googleMediaItemId", "affinity": "TEXT", "notNull": false },
          { "fieldPath": "googleAlbumId", "columnName": "googleAlbumId", "affinity": "TEXT", "notNull": false },
          { "fieldPath": "errorMessage", "columnName": "errorMessage", "affinity": "TEXT", "notNull": false },
          { "fieldPath": "updatedAt", "columnName": "updatedAt", "affinity": "INTEGER", "notNull": true }
        ],
        "primaryKey": { "autoGenerate": false, "columnNames": ["mediaStoreId"] },
        "indices": [],
        "foreignKeys": []
      },
      {
        "tableName": "folder_album_map",
        "createSql": "CREATE TABLE IF NOT EXISTS `${TABLE_NAME}` (`bucketName` TEXT NOT NULL, `googleAlbumId` TEXT NOT NULL, `albumTitle` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`bucketName`))",
        "fields": [
          { "fieldPath": "bucketName", "columnName": "bucketName", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "googleAlbumId", "columnName": "googleAlbumId", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "albumTitle", "columnName": "albumTitle", "affinity": "TEXT", "notNull": true },
          { "fieldPath": "createdAt", "columnName": "createdAt", "affinity": "INTEGER", "notNull": true }
        ],
        "primaryKey": { "autoGenerate": false, "columnNames": ["bucketName"] },
        "indices": [],
        "foreignKeys": []
      }
    ],
    "views": [],
    "setupQueries": [
      "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
      "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'baseline-v1')"
    ]
  }
}
```

- [ ] **Step 4: Implement Room v2 entity, DAOs, migration, and thread-safe `SyncPreferencesStore`**

`app/src/main/java/com/m3n54/photosync/data/local/SyncedItemEntity.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "synced_items",
    indices = [
        Index(value = ["status"]),
        Index(value = ["fingerprint"])
    ]
)
data class SyncedItemEntity(
    @PrimaryKey val mediaStoreId: Long,
    val fingerprint: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: SyncStatus,
    val googleMediaItemId: String?,
    val googleAlbumId: String?,
    val errorMessage: String?,
    val updatedAt: Long,
    val contentSha256: String? = null
)
```

`app/src/main/java/com/m3n54/photosync/data/local/SyncItemDao.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {
    @Query("SELECT * FROM synced_items")
    fun observeAll(): Flow<List<SyncedItemEntity>>

    @Query("SELECT * FROM synced_items")
    suspend fun getAll(): List<SyncedItemEntity>

    @Query("SELECT * FROM synced_items WHERE status = :status")
    suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity>

    @Query("SELECT * FROM synced_items WHERE mediaStoreId IN (:ids)")
    suspend fun getByIdsChunk(ids: List<Long>): List<SyncedItemEntity>

    @Transaction
    suspend fun getByIds(ids: List<Long>): List<SyncedItemEntity> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk -> getByIdsChunk(chunk) }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SyncedItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SyncedItemEntity>)

    @Query("UPDATE synced_items SET status = :status, updatedAt = :updatedAt WHERE mediaStoreId IN (:ids)")
    suspend fun updateStatusForIdsChunk(ids: List<Long>, status: SyncStatus, updatedAt: Long)

    @Transaction
    suspend fun updateStatusForIds(ids: List<Long>, status: SyncStatus, updatedAt: Long) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            updateStatusForIdsChunk(chunk, status, updatedAt)
        }
    }

    @Query("UPDATE synced_items SET status = :toStatus, updatedAt = :updatedAt WHERE status = :fromStatus")
    suspend fun resetStaleStatus(fromStatus: SyncStatus, toStatus: SyncStatus, updatedAt: Long)

    @Query("DELETE FROM synced_items")
    suspend fun clearAll()

    companion object {
        private const val SQLITE_IN_CHUNK_SIZE = 500
    }
}
```

`app/src/main/java/com/m3n54/photosync/data/local/FolderAlbumDao.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface FolderAlbumDao {
    @Query("SELECT * FROM folder_album_map WHERE bucketName = :bucketName LIMIT 1")
    suspend fun getByBucket(bucketName: String): FolderAlbumEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: FolderAlbumEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<FolderAlbumEntity>)

    @Query("DELETE FROM folder_album_map WHERE bucketName = :bucketName")
    suspend fun deleteByBucket(bucketName: String)

    @Query("DELETE FROM folder_album_map")
    suspend fun clearAll()
}
```

`app/src/main/java/com/m3n54/photosync/data/local/SyncDatabase.kt`:
```kotlin
package com.m3n54.photosync.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

class SyncConverters {
    @TypeConverter
    fun fromStatus(status: SyncStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): SyncStatus = SyncStatus.valueOf(value)
}

@Database(
    entities = [SyncedItemEntity::class, FolderAlbumEntity::class],
    version = 2,
    exportSchema = true
)
@TypeConverters(SyncConverters::class)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncItemDao(): SyncItemDao
    abstract fun folderAlbumDao(): FolderAlbumDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `synced_items` ADD COLUMN `contentSha256` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_synced_items_status` ON `synced_items` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_synced_items_fingerprint` ON `synced_items` (`fingerprint`)")
            }
        }

        @Volatile
        private var INSTANCE: SyncDatabase? = null

        fun getInstance(context: Context): SyncDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncDatabase::class.java,
                    "photo_sync.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
```

In `app/src/main/java/com/m3n54/photosync/data/local/SyncPreferencesStore.kt`:
- Make constructor `internal constructor(context: Context)` (so `SyncPreferencesStoreTest` in same package still compiles directly while production uses `getInstance`).
- Remove dead `setMonitoredFolders(folders: Set<String>)`.
- Wrap `update` in `synchronized(this)`:
```kotlin
    private inline fun update(transform: SyncSettings.() -> SyncSettings) {
        synchronized(this) {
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
    }
```

- [ ] **Step 5: Run tests to verify Room v2, KSP exported schema `2.json`, migration, and concurrency**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.local.*" --console=plain`
Expected: PASS (and KSP generates `app/schemas/com.m3n54.photosync.data.local.SyncDatabase/2.json`).

- [ ] **Step 6: Commit**

```bash
git add app/schemas/ app/src/main/java/com/m3n54/photosync/data/local/ app/src/test/java/com/m3n54/photosync/data/local/
git commit -m "feat(data): export Room v2 schema with contentSha256, indices, Migration(1,2), and chunked DAO updates"
```

---

### Task 3: Trusted Non-Chrome OAuth Allowlist, Pinned Opera AppAuth Binding, Read-Only Client ID, Token Revoke, 401 Refresh & Keystore Recovery

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/domain/AuthModels.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/auth/NonChromeBrowserMatcher.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/auth/EncryptedAuthStore.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/auth/GoogleAuthManager.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/auth/NonChromeBrowserMatcherTest.kt`
- Create: `app/src/test/java/com/m3n54/photosync/auth/GoogleAuthManagerTest.kt`

**Interfaces:**
- Produces:
  - `domain.AuthExpiredException(message: String)`
  - `domain.AuthSession(isSignedIn: Boolean, email: String?, accountSub: String?, resolvedBrowserName: String?)`
  - `domain.AuthTokenProvider`: `suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T`
  - `domain.OAuthClientIdValidator.isValid(clientId: String): Boolean`
  - `NonChromeBrowserMatcher.selectBestBrowser(browsers: List<BrowserDescriptor>): BrowserDescriptor?` and `browserDisplayName(packageName: String): String`
  - `EncryptedAuthStore` with Keystore corruption recovery, `saveAccountSub`/`loadAccountSub`, synchronous `.commit()` on `clearAuth()`.
  - `GoogleAuthManager` implementing `AuthTokenProvider`, exposing `authSession: StateFlow<AuthSession>`, `refreshSession()`, `createAuthIntent(clientId: String = ...)`, `handleAuthResponse(intent: Intent): Result<AuthHandleOutcome>`, `revokeAndSignOut()`, `dispose()`.

- [ ] **Step 1: Write failing tests in `NonChromeBrowserMatcherTest.kt` and `GoogleAuthManagerTest.kt`**

`app/src/test/java/com/m3n54/photosync/auth/NonChromeBrowserMatcherTest.kt`:
```kotlin
package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NonChromeBrowserMatcherTest {

    private val matcher = NonChromeBrowserMatcher()

    private fun descriptor(pkg: String, customTab: Boolean = true): BrowserDescriptor {
        return BrowserDescriptor(pkg, emptySet(), "1.0", customTab)
    }

    @Test
    fun rejectsChromeAndUnknownPackagesWhileAllowingTrustedBrowsers() {
        assertFalse(matcher.matches(descriptor("com.android.chrome")))
        assertFalse(matcher.matches(descriptor("com.chrome.beta")))
        assertFalse(matcher.matches(descriptor("com.chrome.dev")))
        assertFalse(matcher.matches(descriptor("com.chrome.canary")))
        assertFalse(matcher.matches(descriptor("com.evil.phishing.browser")))

        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = false)))
        assertTrue(matcher.matches(descriptor("org.mozilla.firefox", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.sec.android.app.sbrowser", customTab = true)))
    }

    @Test
    fun prioritizesOperaCustomTabOverFallbackBrowsers() {
        val browsers = listOf(
            descriptor("com.android.chrome", true),
            descriptor("org.mozilla.firefox", true),
            descriptor("com.opera.browser", false),
            descriptor("com.opera.browser", true)
        )
        val best = matcher.selectBestBrowser(browsers)
        assertEquals("com.opera.browser", best?.packageName)
        assertEquals(true, best?.useCustomTab)

        assertNull(matcher.selectBestBrowser(listOf(descriptor("com.evil.fake", true))))
    }

    @Test
    fun mapsFriendlyBrowserDisplayNames() {
        assertEquals("Opera", matcher.browserDisplayName("com.opera.browser"))
        assertEquals("Opera Mini", matcher.browserDisplayName("com.opera.mini.native"))
        assertEquals("Firefox", matcher.browserDisplayName("org.mozilla.firefox"))
    }
}
```

Create `app/src/test/java/com/m3n54/photosync/auth/GoogleAuthManagerTest.kt`:
```kotlin
package com.m3n54.photosync.auth

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.OAuthClientIdValidator
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GoogleAuthManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun validatesGoogleAndroidClientIdsStrictly() {
        assertTrue(OAuthClientIdValidator.isValid("1234567890-abcDef_123.apps.googleusercontent.com"))
        assertFalse(OAuthClientIdValidator.isValid(""))
        assertFalse(OAuthClientIdValidator.isValid("   "))
        assertFalse(OAuthClientIdValidator.isValid("12345.googleusercontent.com"))
        assertFalse(OAuthClientIdValidator.isValid("bad space-123.apps.googleusercontent.com"))
    }

    @Test
    fun forcesSingleRefreshWhenBlockThrows401BeforeLocalExpiry() = runTest {
        val baseUrl = server.url("/").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"access_token":"refreshed-tok","token_type":"Bearer","expires_in":3600}""")
        )

        val store = EncryptedAuthStore(context, usePlainFallbackForTest = true)
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("$baseUrl/auth"),
            android.net.Uri.parse("$baseUrl/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq)
            .setAuthorizationCode("code-1")
            .build()
        val state = AuthState(authResp, null as AuthorizationException?)
        val tokenResp = TokenResponse.Builder(
            net.openid.appauth.TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code")
                .setAuthorizationCode("code-1")
                .setRedirectUri(android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect"))
                .build()
        )
            .setAccessToken("initial-tok")
            .setRefreshToken("refresh-tok")
            .setAccessTokenExpirationTime(System.currentTimeMillis() + 3_600_000L)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("user@example.com")
        store.saveAccountSub("sub-123")

        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke"
        )

        val seenTokens = mutableListOf<String>()
        val result = manager.withFreshAccessToken { token ->
            seenTokens.add(token)
            if (seenTokens.size == 1) throw AuthExpiredException("HTTP 401")
            "ok-after-refresh"
        }

        assertEquals("ok-after-refresh", result)
        assertEquals(listOf("initial-tok", "refreshed-tok"), seenTokens)
        manager.dispose()
    }

    @Test
    fun revokeAndSignOutRevokesTokenAndClearsStore() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val baseUrl = server.url("/").toString().trimEnd('/')
        val store = EncryptedAuthStore(context, usePlainFallbackForTest = true)
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("$baseUrl/auth"),
            android.net.Uri.parse("$baseUrl/token")
        )
        val state = AuthState(serviceConfig)
        val tokenResp = TokenResponse.Builder(
            net.openid.appauth.TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("refresh_token")
                .setRefreshToken("rt-secret")
                .build()
        )
            .setAccessToken("at-secret")
            .setRefreshToken("rt-secret")
            .setAccessTokenExpirationTime(System.currentTimeMillis() + 3_600_000L)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("user@example.com")
        store.saveAccountSub("sub-123")

        val manager = GoogleAuthManager(
            context = context,
            authStore = store,
            httpClient = OkHttpClient(),
            revokeEndpoint = "$baseUrl/revoke"
        )
        manager.revokeAndSignOut()

        assertFalse(manager.isSignedIn())
        assertNull(store.loadAuthState())
        assertNull(store.loadAccountSub())
        val req = server.takeRequest()
        assertTrue(req.body.readUtf8().contains("token=rt-secret"))
        manager.dispose()
    }
}
```

- [ ] **Step 2: Run tests to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.auth.*" --console=plain`
Expected: FAIL (missing `AuthModels`, updated matcher methods, `GoogleAuthManager` constructor/methods).

- [ ] **Step 3: Create `domain/AuthModels.kt`**

```kotlin
package com.m3n54.photosync.domain

class AuthExpiredException(message: String) : Exception(message)

data class AuthSession(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val accountSub: String? = null,
    val resolvedBrowserName: String? = null
)

interface AuthTokenProvider {
    suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T
}

object OAuthClientIdValidator {
    private val CLIENT_ID_REGEX = Regex("^[0-9]+-[A-Za-z0-9_-]+\\.apps\\.googleusercontent\\.com$")

    fun isValid(clientId: String): Boolean {
        return CLIENT_ID_REGEX.matches(clientId.trim())
    }
}
```

- [ ] **Step 4: Update `NonChromeBrowserMatcher.kt`, `EncryptedAuthStore.kt`, and `GoogleAuthManager.kt`**

`app/src/main/java/com/m3n54/photosync/auth/NonChromeBrowserMatcher.kt`:
```kotlin
package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher

class NonChromeBrowserMatcher : BrowserMatcher {

    override fun matches(descriptor: BrowserDescriptor): Boolean {
        val pkg = descriptor.packageName
        if (pkg in CHROME_PACKAGES) return false
        return pkg in TRUSTED_PACKAGES
    }

    fun isPreferredOpera(packageName: String): Boolean = packageName in OPERA_PACKAGES

    fun selectBestBrowser(browsers: List<BrowserDescriptor>): BrowserDescriptor? {
        val eligible = browsers.filter { matches(it) }
        for (pkg in OPERA_PACKAGES + TRUSTED_FALLBACK_PACKAGES) {
            val match = eligible.firstOrNull { it.packageName == pkg && it.useCustomTab }
                ?: eligible.firstOrNull { it.packageName == pkg }
            if (match != null) return match
        }
        return null
    }

    fun browserDisplayName(packageName: String): String = when (packageName) {
        "com.opera.browser" -> "Opera"
        "com.opera.touch" -> "Opera Touch"
        "com.opera.gx" -> "Opera GX"
        "com.opera.mini.native" -> "Opera Mini"
        "org.mozilla.firefox" -> "Firefox"
        "com.brave.browser" -> "Brave"
        "com.microsoft.emmx" -> "Microsoft Edge"
        "com.sec.android.app.sbrowser" -> "Samsung Internet"
        "com.vivaldi.browser" -> "Vivaldi"
        else -> packageName
    }

    companion object {
        val CHROME_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary"
        )

        val OPERA_PACKAGES = listOf(
            "com.opera.browser",
            "com.opera.touch",
            "com.opera.gx",
            "com.opera.mini.native"
        )

        val TRUSTED_FALLBACK_PACKAGES = listOf(
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.sec.android.app.sbrowser",
            "com.vivaldi.browser"
        )

        val TRUSTED_PACKAGES: Set<String> = (OPERA_PACKAGES + TRUSTED_FALLBACK_PACKAGES).toSet()
    }
}
```

`app/src/main/java/com/m3n54/photosync/auth/EncryptedAuthStore.kt`:
```kotlin
package com.m3n54.photosync.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthState
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

class EncryptedAuthStore(
    private val context: Context,
    private val usePlainFallbackForTest: Boolean = false
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    @Volatile
    private var recoveredFromCorruption = false

    private val prefs: SharedPreferences by lazy {
        synchronized(lock) {
            if (usePlainFallbackForTest) {
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                createEncryptedPrefsWithRecovery()
            }
        }
    }

    private fun createEncryptedPrefsWithRecovery(): SharedPreferences {
        return try {
            buildEncryptedPrefs()
        } catch (_: GeneralSecurityException) {
            wipeCorruptedStore()
            recoveredFromCorruption = true
            buildEncryptedPrefs()
        } catch (_: IOException) {
            wipeCorruptedStore()
            recoveredFromCorruption = true
            buildEncryptedPrefs()
        }
    }

    private fun buildEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun wipeCorruptedStore() {
        runCatching {
            appContext.deleteSharedPreferences(PREFS_NAME)
        }
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }
    }

    fun consumeRecoveryFlag(): Boolean {
        val wasRecovered = recoveredFromCorruption
        recoveredFromCorruption = false
        return wasRecovered
    }

    fun saveAuthState(state: AuthState) {
        synchronized(lock) {
            prefs.edit().putString(KEY_AUTH_STATE, state.jsonSerializeString()).apply()
        }
    }

    fun loadAuthState(): AuthState? = synchronized(lock) {
        val raw = prefs.getString(KEY_AUTH_STATE, null) ?: return null
        runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    fun saveUserEmail(email: String?) {
        synchronized(lock) {
            prefs.edit().putString(KEY_USER_EMAIL, email).apply()
        }
    }

    fun loadUserEmail(): String? = synchronized(lock) { prefs.getString(KEY_USER_EMAIL, null) }

    fun saveAccountSub(sub: String?) {
        synchronized(lock) {
            prefs.edit().putString(KEY_ACCOUNT_SUB, sub).apply()
        }
    }

    fun loadAccountSub(): String? = synchronized(lock) { prefs.getString(KEY_ACCOUNT_SUB, null) }

    fun clearAuth() {
        synchronized(lock) {
            prefs.edit()
                .remove(KEY_AUTH_STATE)
                .remove(KEY_USER_EMAIL)
                .remove(KEY_ACCOUNT_SUB)
                .commit()
        }
    }

    private companion object {
        const val PREFS_NAME = "photo_sync_auth_encrypted"
        const val KEY_AUTH_STATE = "auth_state_json"
        const val KEY_USER_EMAIL = "user_email"
        const val KEY_ACCOUNT_SUB = "account_sub"
    }
}
```

`app/src/main/java/com/m3n54/photosync/auth/GoogleAuthManager.kt`:
```kotlin
package com.m3n54.photosync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.AuthSession
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.OAuthClientIdValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.BrowserSelector
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AuthHandleOutcome(
    val email: String?,
    val accountChanged: Boolean
)

class GoogleAuthManager(
    context: Context,
    private val authStore: EncryptedAuthStore,
    private val httpClient: OkHttpClient,
    private val revokeEndpoint: String = "https://oauth2.googleapis.com/revoke"
) : AuthTokenProvider {

    private val appContext = context.applicationContext
    private val matcher = NonChromeBrowserMatcher()
    private val tokenMutex = Mutex()
    private val authEpoch = AtomicLong(0L)

    @Volatile
    private var cachedState: AuthState? = null

    @Volatile
    private var activeAuthService: AuthorizationService? = null
    private val serviceLock = Any()

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token")
    )

    private val _authSession = MutableStateFlow(AuthSession())
    val authSession: StateFlow<AuthSession> = _authSession.asStateFlow()

    fun refreshSession() {
        val state = loadOrCacheState()
        val browser = resolvePreferredBrowser()
        _authSession.value = AuthSession(
            isSignedIn = state?.isAuthorized == true,
            email = authStore.loadUserEmail(),
            accountSub = authStore.loadAccountSub(),
            resolvedBrowserName = browser?.let { matcher.browserDisplayName(it.packageName) }
        )
    }

    fun resolveClientId(): String = BuildConfig.GOOGLE_CLIENT_ID.trim()

    fun resolveRedirectUri(): Uri = Uri.parse("${BuildConfig.OAUTH_REDIRECT_SCHEME}:/oauth2redirect")

    fun resolvePreferredBrowser(): BrowserDescriptor? {
        val browsers = BrowserSelector.getAllBrowsers(appContext)
        return matcher.selectBestBrowser(browsers)
    }

    private fun getOrBuildAuthService(pinnedBrowser: BrowserDescriptor? = null): AuthorizationService {
        synchronized(serviceLock) {
            if (pinnedBrowser != null) {
                activeAuthService?.dispose()
                val exactMatcher = BrowserMatcher { descriptor ->
                    descriptor.packageName == pinnedBrowser.packageName &&
                        descriptor.useCustomTab == pinnedBrowser.useCustomTab
                }
                val config = AppAuthConfiguration.Builder()
                    .setBrowserMatcher(exactMatcher)
                    .build()
                return AuthorizationService(appContext, config).also { activeAuthService = it }
            }
            return activeAuthService ?: run {
                val config = AppAuthConfiguration.Builder()
                    .setBrowserMatcher(matcher)
                    .build()
                AuthorizationService(appContext, config).also { activeAuthService = it }
            }
        }
    }

    fun createAuthIntent(): Intent {
        val clientId = resolveClientId()
        require(OAuthClientIdValidator.isValid(clientId)) {
            "GOOGLE_CLIENT_ID di local.properties kosong atau tidak valid. Isi lalu rebuild APK."
        }
        val selectedBrowser = resolvePreferredBrowser()
            ?: throw IllegalStateException(
                "Tidak ditemukan browser non-Chrome tepercaya (install Opera terlebih dahulu)."
            )

        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            resolveRedirectUri()
        )
            .setScopes(SCOPES)
            .setPrompt("select_account")
            .build()

        val pinnedService = getOrBuildAuthService(selectedBrowser)
        val customTabsIntent = pinnedService.createCustomTabsIntentBuilder(request.toUri()).build()
        return pinnedService.getAuthorizationRequestIntent(request, customTabsIntent)
    }

    suspend fun handleAuthResponse(intent: Intent): Result<AuthHandleOutcome> {
        return try {
            val resp = AuthorizationResponse.fromIntent(intent)
            val ex = AuthorizationException.fromIntent(intent)
            if (ex != null) throw ex
            requireNotNull(resp) { "Authorization response kosong." }

            val state = AuthState(resp, null)
            val service = getOrBuildAuthService()
            val tokenResponse = suspendCancellableCoroutine { cont ->
                service.performTokenRequest(resp.createTokenExchangeRequest()) { tokenResp, tokenEx ->
                    if (tokenEx != null) {
                        cont.resumeWithException(tokenEx)
                    } else if (tokenResp != null) {
                        state.update(tokenResp, null)
                        cont.resume(tokenResp)
                    } else {
                        cont.resumeWithException(IllegalStateException("Token exchange kosong."))
                    }
                }
            }

            val claims = extractIdTokenClaims(tokenResponse.idToken)
            val previousSub = withContext(Dispatchers.IO) { authStore.loadAccountSub() }
            val accountChanged = previousSub != null && claims.sub != null && previousSub != claims.sub

            withContext(Dispatchers.IO) {
                authEpoch.incrementAndGet()
                cachedState = state
                authStore.saveAuthState(state)
                authStore.saveUserEmail(claims.email)
                authStore.saveAccountSub(claims.sub)
            }
            refreshSession()
            Result.success(AuthHandleOutcome(email = claims.email, accountChanged = accountChanged))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
        val token = obtainAccessToken(forceRefresh = false)
        return try {
            block(token)
        } catch (authEx: AuthExpiredException) {
            val refreshed = obtainAccessToken(forceRefresh = true)
            if (refreshed == token) throw authEx
            block(refreshed)
        }
    }

    private suspend fun obtainAccessToken(forceRefresh: Boolean): String = tokenMutex.withLock {
        val startEpoch = authEpoch.get()
        val state = withContext(Dispatchers.IO) { loadOrCacheState() }
            ?: throw AuthExpiredException("Belum login ke akun Google pribadi.")

        if (forceRefresh) {
            state.needsTokenRefresh = true
        }
        val beforeAccessToken = state.accessToken
        val beforeExpiry = state.accessTokenExpirationTime
        val service = getOrBuildAuthService()

        val freshToken = suspendCancellableCoroutine<String> { cont ->
            state.performActionWithFreshTokens(service) { token, _, ex ->
                if (ex != null || token.isNullOrBlank()) {
                    cont.resumeWithException(
                        AuthExpiredException(
                            ex?.errorDescription ?: "Sesi login kedaluwarsa, silakan login ulang via Opera."
                        )
                    )
                } else {
                    cont.resume(token)
                }
            }
        }

        if (authEpoch.get() != startEpoch) {
            throw AuthExpiredException("Sesi akun telah ditutup.")
        }

        if (state.accessToken != beforeAccessToken || state.accessTokenExpirationTime != beforeExpiry) {
            withContext(Dispatchers.IO) {
                if (authEpoch.get() == startEpoch) {
                    cachedState = state
                    authStore.saveAuthState(state)
                }
            }
        }
        freshToken
    }

    fun isSignedIn(): Boolean = loadOrCacheState()?.isAuthorized == true

    fun currentEmail(): String? = authStore.loadUserEmail()

    suspend fun revokeAndSignOut() {
        authEpoch.incrementAndGet()
        val tokenToRevoke = withContext(Dispatchers.IO) {
            val state = loadOrCacheState()
            cachedState = null
            state?.refreshToken ?: state?.accessToken
        }
        if (!tokenToRevoke.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val body = FormBody.Builder().add("token", tokenToRevoke).build()
                    val req = Request.Builder().url(revokeEndpoint).post(body).build()
                    httpClient.newCall(req).execute().close()
                }
            }
        }
        withContext(Dispatchers.IO) {
            authStore.clearAuth()
        }
        refreshSession()
    }

    fun dispose() {
        synchronized(serviceLock) {
            activeAuthService?.dispose()
            activeAuthService = null
        }
    }

    private fun loadOrCacheState(): AuthState? {
        return cachedState ?: authStore.loadAuthState()?.also { cachedState = it }
    }

    private data class IdClaims(val sub: String?, val email: String?)

    private fun extractIdTokenClaims(idToken: String?): IdClaims {
        val payloadPart = idToken?.split(".")?.getOrNull(1) ?: return IdClaims(null, null)
        return runCatching {
            val decoded = String(Base64.decode(payloadPart, Base64.URL_SAFE or Base64.NO_WRAP))
            val obj = JSONObject(decoded)
            IdClaims(
                sub = obj.optString("sub").takeIf { it.isNotBlank() },
                email = obj.optString("email").takeIf { it.isNotBlank() }
            )
        }.getOrDefault(IdClaims(null, null))
    }

    companion object {
        val SCOPES = listOf(
            "https://www.googleapis.com/auth/photoslibrary.appendonly",
            "https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata",
            "openid",
            "email",
            "profile"
        )
    }
}
```

- [ ] **Step 5: Run auth tests**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.auth.*" --console=plain`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/domain/AuthModels.kt app/src/main/java/com/m3n54/photosync/auth/ app/src/test/java/com/m3n54/photosync/auth/
git commit -m "feat(auth): enforce trusted browser allowlist, pinned Opera AppAuth service, 401 refresh, and token revocation"
```

---

### Task 4: Strict `DuplicateChecker`, `ContentHasher` (SHA-256), Pre-Delete Verifier, & Fixed API 26–29 `MediaDeleteHelper`

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/data/media/ContentHasher.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/media/MediaStoreRepository.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/media/MediaDeleteHelper.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/media/MediaPermissionsHelper.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/domain/DuplicateChecker.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/domain/PendingQueueFilter.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/domain/DuplicateCheckerTest.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/domain/PendingQueueFilterTest.kt`
- Create: `app/src/test/java/com/m3n54/photosync/data/media/MediaDeleteHelperTest.kt`
- Create: `app/src/test/java/com/m3n54/photosync/data/media/MediaPermissionsHelperTest.kt`

**Interfaces:**
- Produces:
  - `ContentHasher.sha256(contentResolver: ContentResolver, uri: Uri): String`
  - `MediaStoreRepository.loadMediaByIds(ids: Set<Long>): List<LocalMediaItem>` and `loadMediaById(id: Long): LocalMediaItem?`
  - `MediaDeleteHelper.RecoverableDeleteItem(mediaStoreId: Long, contentUri: Uri, intentSender: IntentSender)` and `MediaDeleteHelper.DeleteLegacyResult(deletedIds: List<Long>, recoverableItems: List<RecoverableDeleteItem>)`
  - `MediaDeleteHelper.verifyItemsBeforeDelete(items, recordsById, liveLookup, contentResolver): List<LocalMediaItem>`
  - `MediaPermissionsHelper.hasPartialMediaPermission(context: Context): Boolean`
  - `DuplicateIndex.from(records: List<SyncedItemEntity>)`
  - `DuplicateChecker.isAlreadySynced(mediaStoreId, fingerprint, index)` & `DuplicateChecker.isEligibleForFreeUp(item, record)`

- [ ] **Step 1: Write failing tests in `DuplicateCheckerTest.kt`, `PendingQueueFilterTest.kt`, `MediaDeleteHelperTest.kt`, and `MediaPermissionsHelperTest.kt`**

Replace `app/src/test/java/com/m3n54/photosync/domain/DuplicateCheckerTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import android.net.Uri
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DuplicateCheckerTest {

    private fun entity(
        id: Long,
        fp: String,
        status: SyncStatus,
        googleMediaId: String? = "g-$id"
    ) = SyncedItemEntity(
        mediaStoreId = id,
        fingerprint = fp,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = 1000L,
        status = status,
        googleMediaItemId = googleMediaId,
        googleAlbumId = "a-1",
        errorMessage = null,
        updatedAt = 1L
    )

    private fun media(id: Long, name: String = "IMG_1.jpg", size: Long = 1000L, mod: Long = 500L) =
        LocalMediaItem(
            mediaStoreId = id,
            contentUri = Uri.parse("content://media/$id"),
            displayName = name,
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = size,
            dateTakenMillis = 500_000L,
            dateModifiedSec = mod,
            isVideo = false
        )

    @Test
    fun inPlaceEditedFileWithChangedFingerprintIsNotTreatedAsSynced() {
        val synced = listOf(entity(10L, "IMG_1.jpg_1000_500", SyncStatus.SYNCED))
        val index = DuplicateIndex.from(synced)

        assertTrue(DuplicateChecker.isAlreadySynced(10L, "IMG_1.jpg_1000_500", index))
        assertFalse(DuplicateChecker.isAlreadySynced(10L, "IMG_1.jpg_1420_999", index))
        assertTrue(DuplicateChecker.isAlreadySynced(99L, "IMG_1.jpg_1000_500", index))
    }

    @Test
    fun freeUpEligibilityRequiresExactIdFingerprintAndGoogleMediaId() {
        val item = media(10L)
        val validRecord = entity(10L, item.fingerprint, SyncStatus.SYNCED, "g-10")
        val missingRemoteId = entity(10L, item.fingerprint, SyncStatus.SYNCED, null)
        val changedFp = entity(10L, "IMG_1.jpg_999_400", SyncStatus.SYNCED, "g-10")

        assertTrue(DuplicateChecker.isEligibleForFreeUp(item, validRecord))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, missingRemoteId))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, changedFp))
        assertFalse(DuplicateChecker.isEligibleForFreeUp(item, null))
    }
}
```

Create `app/src/test/java/com/m3n54/photosync/data/media/MediaDeleteHelperTest.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class MediaDeleteHelperTest {

    @Test
    fun verifyItemsBeforeDeleteRejectsModifiedHashOrMissingLiveItem() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file1 = File(context.cacheDir, "del_valid.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val file2 = File(context.cacheDir, "del_modified.jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val uri1 = Uri.fromFile(file1)
        val uri2 = Uri.fromFile(file2)

        val expectedSha1 = ContentHasher.sha256(context.contentResolver, uri1)
        val item1 = LocalMediaItem(1L, uri1, "del_valid.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)
        val item2 = LocalMediaItem(2L, uri2, "del_modified.jpg", "Camera", "image/jpeg", 3L, 1000L, 100L, false)

        val records = mapOf(
            1L to SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g1", "a1", null, 1L, expectedSha1),
            2L to SyncedItemEntity(2L, item2.fingerprint, "Camera", "image/jpeg", 3L, SyncStatus.SYNCED, "g2", "a1", null, 1L, "old-sha-mismatch")
        )

        val verified = MediaDeleteHelper.verifyItemsBeforeDelete(
            items = listOf(item1, item2),
            recordsById = records,
            liveLookup = { ids -> ids.associateWith { id -> if (id == 1L) item1 else item2 } },
            contentResolver = context.contentResolver
        )

        assertEquals(listOf(1L), verified.map { it.mediaStoreId })
        assertTrue(verified.size == 1)
    }
}
```

Create `app/src/test/java/com/m3n54/photosync/data/media/MediaPermissionsHelperTest.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MediaPermissionsHelperTest {

    @Test
    @Config(sdk = [34])
    fun grantsAccessOnAndroid14PartialPhotoSelection() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)

        assertFalse(MediaPermissionsHelper.hasMediaPermissions(app))
        shadowApp.grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertTrue(MediaPermissionsHelper.hasMediaPermissions(app))
        assertTrue(MediaPermissionsHelper.hasPartialMediaPermission(app))
    }

    @Test
    @Config(sdk = [28])
    fun includesWriteExternalStorageOnApi28() {
        val perms = MediaPermissionsHelper.requiredPermissions()
        assertTrue(Manifest.permission.READ_EXTERNAL_STORAGE in perms)
        assertTrue(Manifest.permission.WRITE_EXTERNAL_STORAGE in perms)
    }
}
```

- [ ] **Step 2: Run domain & media tests to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.DuplicateCheckerTest" --tests "com.m3n54.photosync.data.media.*" --console=plain`
Expected: FAIL (missing `DuplicateIndex`, `ContentHasher`, `verifyItemsBeforeDelete`, `hasPartialMediaPermission`).

- [ ] **Step 3: Create `ContentHasher.kt` and update `MediaStoreRepository.kt`, `MediaDeleteHelper.kt`, `MediaPermissionsHelper.kt`, `DuplicateChecker.kt`, and `PendingQueueFilter.kt`**

Create `app/src/main/java/com/m3n54/photosync/data/media/ContentHasher.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.net.Uri
import java.security.MessageDigest

object ContentHasher {
    private const val BUFFER_SIZE = 64 * 1024

    fun sha256(contentResolver: ContentResolver, uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka file untuk verifikasi hash: $uri")
        stream.use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
}
```

Update `app/src/main/java/com/m3n54/photosync/data/media/MediaStoreRepository.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MediaStoreRepository(private val contentResolver: ContentResolver) {

    suspend fun loadAllMedia(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val combined = ArrayList<LocalMediaItem>(256)
        combined.addAll(
            queryCollection(
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                isVideo = false,
                defaultMime = "image/jpeg",
                selection = null,
                selectionArgs = null
            )
        )
        combined.addAll(
            queryCollection(
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                isVideo = true,
                defaultMime = "video/mp4",
                selection = null,
                selectionArgs = null
            )
        )
        combined.sortByDescending { it.dateTakenMillis }
        combined
    }

    suspend fun loadMediaByIds(ids: Set<Long>): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val combined = ArrayList<LocalMediaItem>(ids.size)
        for (chunk in ids.chunked(250)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val selection = "${MediaStore.MediaColumns._ID} IN ($placeholders)"
            val args = chunk.map { it.toString() }.toTypedArray()
            combined.addAll(
                queryCollection(
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    isVideo = false,
                    defaultMime = "image/jpeg",
                    selection = selection,
                    selectionArgs = args
                )
            )
            combined.addAll(
                queryCollection(
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    isVideo = true,
                    defaultMime = "video/mp4",
                    selection = selection,
                    selectionArgs = args
                )
            )
        }
        combined.sortByDescending { it.dateTakenMillis }
        combined
    }

    suspend fun loadMediaById(id: Long): LocalMediaItem? = loadMediaByIds(setOf(id)).firstOrNull()

    private fun queryCollection(
        collection: Uri,
        isVideo: Boolean,
        defaultMime: String,
        selection: String?,
        selectionArgs: Array<String>?
    ): List<LocalMediaItem> {
        val results = mutableListOf<LocalMediaItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            "datetaken",
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        contentResolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = cursor.getColumnIndex("datetaken")
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val size = cursor.getLong(sizeCol)
                if (size <= 0L) continue

                val dateMod = cursor.getLong(modCol)
                val dateTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                val effectiveDate = if (dateTaken > 0L) dateTaken else dateMod * 1000L

                results.add(
                    LocalMediaItem(
                        mediaStoreId = id,
                        contentUri = ContentUris.withAppendedId(collection, id),
                        displayName = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "media_$id",
                        bucketName = cursor.getString(bucketCol)?.takeIf { it.isNotBlank() } ?: "Other",
                        mimeType = cursor.getString(mimeCol)?.takeIf { it.isNotBlank() } ?: defaultMime,
                        sizeBytes = size,
                        dateTakenMillis = effectiveDate,
                        dateModifiedSec = dateMod,
                        isVideo = isVideo
                    )
                )
            }
        }
        return results
    }

    companion object {
        fun extractBuckets(items: List<LocalMediaItem>): List<String> {
            return items.map { it.bucketName }.distinct().sorted()
        }
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/data/media/MediaDeleteHelper.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class RecoverableDeleteItem(
    val mediaStoreId: Long,
    val contentUri: Uri,
    val intentSender: IntentSender
)

data class DeleteLegacyResult(
    val deletedIds: List<Long>,
    val recoverableItems: List<RecoverableDeleteItem>
)

object MediaDeleteHelper {

    const val DELETE_BATCH_LIMIT = 400

    fun requiresSystemDeleteConfirmation(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    fun createDeleteIntentSender(contentResolver: ContentResolver, uris: List<Uri>): IntentSender {
        require(uris.isNotEmpty()) { "Daftar URI untuk dihapus tidak boleh kosong." }
        return MediaStore.createDeleteRequest(contentResolver, uris).intentSender
    }

    suspend fun deleteLegacy(
        contentResolver: ContentResolver,
        items: List<LocalMediaItem>
    ): DeleteLegacyResult = withContext(Dispatchers.IO) {
        val deletedIds = mutableListOf<Long>()
        val recoverable = mutableListOf<RecoverableDeleteItem>()

        for (item in items) {
            try {
                if (contentResolver.delete(item.contentUri, null, null) > 0) {
                    deletedIds.add(item.mediaStoreId)
                }
            } catch (sec: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                    recoverable.add(
                        RecoverableDeleteItem(
                            mediaStoreId = item.mediaStoreId,
                            contentUri = item.contentUri,
                            intentSender = sec.userAction.actionIntent.intentSender
                        )
                    )
                }
            } catch (_: Exception) {
                // Keep item eligible if delete failed
            }
        }
        DeleteLegacyResult(deletedIds = deletedIds, recoverableItems = recoverable)
    }

    suspend fun deleteSingleLegacyUri(contentResolver: ContentResolver, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        }

    suspend fun verifyItemsBeforeDelete(
        items: List<LocalMediaItem>,
        recordsById: Map<Long, SyncedItemEntity>,
        liveLookup: suspend (Set<Long>) -> Map<Long, LocalMediaItem>,
        contentResolver: ContentResolver
    ): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()
        val liveById = liveLookup(items.map { it.mediaStoreId }.toSet())
        val verified = mutableListOf<LocalMediaItem>()

        for (candidate in items) {
            val live = liveById[candidate.mediaStoreId] ?: continue
            val record = recordsById[candidate.mediaStoreId] ?: continue
            if (record.status != SyncStatus.SYNCED) continue
            if (record.googleMediaItemId.isNullOrBlank()) continue
            if (record.fingerprint != live.fingerprint) continue

            val expectedSha = record.contentSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = runCatching { ContentHasher.sha256(contentResolver, live.contentUri) }.getOrNull()
                if (actualSha != expectedSha) continue
            }
            verified.add(live)
        }
        verified
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/data/media/MediaPermissionsHelper.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

object MediaPermissionsHelper {

    fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                list.add(Manifest.permission.READ_MEDIA_IMAGES)
                list.add(Manifest.permission.READ_MEDIA_VIDEO)
                list.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                list.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                list.add(Manifest.permission.READ_MEDIA_IMAGES)
                list.add(Manifest.permission.READ_MEDIA_VIDEO)
                list.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            else -> {
                list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        return list.toTypedArray()
    }

    fun hasMediaPermissions(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                hasFullMediaPermissionsApi33(context) || hasPartialMediaPermission(context)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                hasFullMediaPermissionsApi33(context)
            }
            else -> {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
    }

    fun hasPartialMediaPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        ) == PackageManager.PERMISSION_GRANTED && !hasFullMediaPermissionsApi33(context)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun createAppSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun hasFullMediaPermissionsApi33(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_IMAGES
        ) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/domain/DuplicateChecker.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem

data class DuplicateIndex(
    val recordsById: Map<Long, SyncedItemEntity>,
    val syncedFingerprints: Set<String>
) {
    companion object {
        fun from(records: List<SyncedItemEntity>): DuplicateIndex {
            val byId = records.associateBy { it.mediaStoreId }
            val syncedFps = records
                .asSequence()
                .filter { it.status == SyncStatus.SYNCED || it.status == SyncStatus.LOCAL_DELETED }
                .map { it.fingerprint }
                .toSet()
            return DuplicateIndex(recordsById = byId, syncedFingerprints = syncedFps)
        }
    }
}

object DuplicateChecker {
    fun isAlreadySynced(
        mediaStoreId: Long,
        fingerprint: String,
        index: DuplicateIndex
    ): Boolean {
        val byId = index.recordsById[mediaStoreId]
        if (byId != null) {
            if (byId.fingerprint != fingerprint) return false
            return byId.status == SyncStatus.SYNCED || byId.status == SyncStatus.LOCAL_DELETED
        }
        return fingerprint in index.syncedFingerprints
    }

    fun isEligibleForFreeUp(
        item: LocalMediaItem,
        record: SyncedItemEntity?
    ): Boolean {
        if (record == null) return false
        return record.mediaStoreId == item.mediaStoreId &&
            record.status == SyncStatus.SYNCED &&
            record.fingerprint == item.fingerprint &&
            !record.googleMediaItemId.isNullOrBlank()
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/domain/PendingQueueFilter.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem

object PendingQueueFilter {

    fun isFolderMonitored(bucketName: String, settings: SyncSettings): Boolean {
        return settings.monitorAllFolders || bucketName in settings.monitoredFolders
    }

    fun selectPendingItems(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        settings: SyncSettings
    ): List<LocalMediaItem> {
        val index = DuplicateIndex.from(records)
        return media.filter { item ->
            isFolderMonitored(item.bucketName, settings) &&
                !DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, index)
        }
    }
}
```

- [ ] **Step 5: Run tests to verify all media, duplicate, and queue filter suites pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.*" --tests "com.m3n54.photosync.data.media.*" --console=plain`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/media/ app/src/main/java/com/m3n54/photosync/domain/DuplicateChecker.kt app/src/main/java/com/m3n54/photosync/domain/PendingQueueFilter.kt app/src/test/java/com/m3n54/photosync/domain/ app/src/test/java/com/m3n54/photosync/data/media/
git commit -m "fix(integrity): enforce fingerprint+SHA256 verification and fix API 26-35 media delete and permissions"
```

---

### Task 5: Domain Gateway Interface, Cancellable OkHttp, True 8 MB Chunked Resumable Upload, Header/URL Sanitization & Bounded Error Bodies

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/domain/PhotosRemoteGateway.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/domain/RetryPolicy.kt`
- Create: `app/src/main/java/com/m3n54/photosync/data/remote/OkHttpCancellable.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/remote/ContentUriRequestBody.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/remote/PhotosApiModels.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/data/remote/PhotosApiClient.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/data/remote/PhotosApiClientTest.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/domain/RetryPolicyTest.kt`

**Interfaces:**
- Produces:
  - `domain.TransientApiException(val statusCode: Int, message: String)`
  - `domain.HttpApiException(val statusCode: Int, message: String)`
  - `domain.UploadResult(val uploadToken: String, val contentSha256: String)`
  - `domain.RemoteAlbumInfo(val id: String, val title: String?)`
  - `domain.BatchUploadItem(val fileName: String, val uploadToken: String)`
  - `domain.BatchCreateOutcome(val uploadToken: String?, val success: Boolean, val mediaItemId: String?, val errorMessage: String?)`
  - `domain.PhotosRemoteGateway`: `uploadResumable(...)`, `listAppAlbums(...)`, `createAlbum(...)`, `batchCreateMediaItems(...)`

- [ ] **Step 1: Write failing tests in `PhotosApiClientTest.kt` and `RetryPolicyTest.kt`**

Replace `app/src/test/java/com/m3n54/photosync/data/remote/PhotosApiClientTest.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.HttpApiException
import com.m3n54.photosync.domain.TransientApiException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PhotosApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PhotosApiClient
    private lateinit var context: android.content.Context

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
        client = PhotosApiClient(
            httpClient = OkHttpClient(),
            contentResolver = context.contentResolver,
            baseUrl = server.url("/").toString().trimEnd('/'),
            chunkSizeBytes = 4L
        )
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun createsAlbumAndBatchesMediaItemsWithTokenMatching() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"album-123","title":"Camera"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"newMediaItemResults":[{"uploadToken":"tok-1","status":{"message":"Success"},"mediaItem":{"id":"media-1"}},{"uploadToken":"tok-2","status":{}}]}"""
            )
        )

        val album = client.createAlbum("access-tok", "Camera")
        assertEquals("album-123", album.id)

        val results = client.batchCreateMediaItems(
            accessToken = "access-tok",
            albumId = album.id,
            items = listOf(BatchUploadItem("IMG_1.jpg", "tok-1"), BatchUploadItem("IMG_2.jpg", "tok-2"))
        )
        assertEquals(2, results.size)
        assertTrue(results[0].success)
        assertEquals("media-1", results[0].mediaItemId)
        assertFalse(results[1].success)
    }

    @Test
    fun uploadsInChunksSanitizesNonAsciiHeaderAndResumesFromQueryOffset() = runTest {
        val sampleFile = File(context.cacheDir, "chunked_test.bin").apply {
            writeBytes("ABCDEFGHIJ".toByteArray()) // 10 bytes
        }
        val base = server.url("/").toString().trimEnd('/')

        // 1. start session with granularity = 4
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "$base/up/session-1")
                .addHeader("X-Goog-Upload-Chunk-Granularity", "4")
        )
        // 2. chunk 0..3 -> 308 Resume Incomplete
        server.enqueue(MockResponse().setResponseCode(308))
        // 3. chunk 4..7 -> simulated 503 transient interruption
        server.enqueue(MockResponse().setResponseCode(503).setBody("try again"))
        // 4. resume query reports 4 bytes already received
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-Status", "active")
                .addHeader("X-Goog-Upload-Size-Received", "4")
        )
        // 5. re-upload chunk 4..7 -> 308
        server.enqueue(MockResponse().setResponseCode(308))
        // 6. final chunk 8..9 -> 200 final token
        server.enqueue(MockResponse().setResponseCode(200).setBody("final-upload-token"))

        val progressEvents = mutableListOf<Long>()
        val result = client.uploadResumable(
            accessToken = "tok",
            contentUri = Uri.fromFile(sampleFile),
            fileName = "Foto Ulang Tahun 🎂.jpg\r\n",
            mimeType = "image/jpeg",
            sizeBytes = 10L,
            onProgress = { written, _ -> progressEvents.add(written) }
        )

        assertEquals("final-upload-token", result.uploadToken)
        assertTrue(result.contentSha256.length == 64)
        assertEquals(10L, progressEvents.last())

        val startReq = server.takeRequest()
        val headerFileName = startReq.getHeader("X-Goog-Upload-File-Name").orEmpty()
        assertFalse(headerFileName.contains("🎂"))
        assertFalse(headerFileName.contains("\n"))

        server.takeRequest() // chunk 0..3
        server.takeRequest() // failed chunk 4..7
        val queryReq = server.takeRequest()
        assertEquals("query", queryReq.getHeader("X-Goog-Upload-Command"))
        val resumedChunkReq = server.takeRequest()
        assertEquals("4", resumedChunkReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("EFGH", resumedChunkReq.body.readUtf8())
        val finalChunkReq = server.takeRequest()
        assertEquals("8", finalChunkReq.getHeader("X-Goog-Upload-Offset"))
        assertEquals("upload, finalize", finalChunkReq.getHeader("X-Goog-Upload-Command"))
        assertEquals("IJ", finalChunkReq.body.readUtf8())
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsUntrustedUploadUrlHost() = runTest {
        val sampleFile = File(context.cacheDir, "untrusted.bin").apply { writeBytes(byteArrayOf(1, 2)) }
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("X-Goog-Upload-URL", "http://evil.example.com/steal")
        )
        client.uploadResumable("tok", Uri.fromFile(sampleFile), "a.jpg", "image/jpeg", 2L)
    }

    @Test(expected = AuthExpiredException::class)
    fun maps401ToAuthExpiredException() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        client.listAppAlbums("bad-tok")
    }

    @Test(expected = TransientApiException::class)
    fun maps429ToTransientApiException() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
        client.createAlbum("tok", "Camera")
    }

    @Test(expected = HttpApiException::class)
    fun maps400ToHttpApiExceptionWithCappedBody() = runTest {
        val hugeBody = "x".repeat(4000)
        server.enqueue(MockResponse().setResponseCode(400).setBody(hugeBody))
        try {
            client.createAlbum("tok", "Camera")
        } catch (ex: HttpApiException) {
            assertEquals(400, ex.statusCode)
            assertTrue(ex.message!!.length < 400)
            throw ex
        }
    }

    @Test
    fun paginatesAlbumsAndStopsOnRepeatedNextPageToken() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[{"id":"a1","title":"One"}],"nextPageToken":"p2"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[{"id":"a2","title":"Two"}],"nextPageToken":"p2"}"""))

        val albums = client.listAppAlbums("tok")
        assertEquals(2, albums.size)
    }
}
```

Update `app/src/test/java/com/m3n54/photosync/domain/RetryPolicyTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class RetryPolicyTest {

    @Test
    fun retriesTransientAndIoErrorsThenSucceeds() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        var attempts = 0
        val result = policy.execute {
            attempts++
            when (attempts) {
                1 -> throw TransientApiException(503, "Unavailable")
                2 -> throw IOException("Reset")
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test(expected = AuthExpiredException::class)
    fun doesNotRetryAuthErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw AuthExpiredException("401") }
    }

    @Test(expected = HttpApiException::class)
    fun doesNotRetryPermanent4xxErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw HttpApiException(400, "Bad Request") }
    }

    @Test(expected = CancellationException::class)
    fun rethrowsCancellationImmediately() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw CancellationException("cancelled") }
    }
}
```

- [ ] **Step 2: Run remote and retry tests to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.remote.*" --tests "com.m3n54.photosync.domain.RetryPolicyTest" --console=plain`
Expected: FAIL.

- [ ] **Step 3: Create `domain/PhotosRemoteGateway.kt`, update `domain/RetryPolicy.kt`, create `data/remote/OkHttpCancellable.kt`**

Create `app/src/main/java/com/m3n54/photosync/domain/PhotosRemoteGateway.kt`:
```kotlin
package com.m3n54.photosync.domain

import android.net.Uri

class HttpApiException(val statusCode: Int, message: String) : Exception(message)

data class UploadResult(
    val uploadToken: String,
    val contentSha256: String
)

data class RemoteAlbumInfo(
    val id: String,
    val title: String?
)

data class BatchUploadItem(
    val fileName: String,
    val uploadToken: String
)

data class BatchCreateOutcome(
    val uploadToken: String?,
    val success: Boolean,
    val mediaItemId: String?,
    val errorMessage: String?
)

interface PhotosRemoteGateway {
    suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): UploadResult

    suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo>

    suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome>
}
```

Update `app/src/main/java/com/m3n54/photosync/domain/RetryPolicy.kt`:
```kotlin
package com.m3n54.photosync.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

class TransientApiException(val statusCode: Int, message: String) : Exception(message)

class RetryPolicy(
    private val maxAttempts: Int = 3,
    private val baseDelayMs: Long = 1000L
) {
    suspend fun <T> execute(block: suspend () -> T): T {
        var currentDelay = baseDelayMs
        var lastError: Throwable? = null

        repeat(maxAttempts) { attempt ->
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: AuthExpiredException) {
                throw ex
            } catch (ex: HttpApiException) {
                throw ex
            } catch (ex: TransientApiException) {
                lastError = ex
            } catch (ex: IOException) {
                lastError = ex
            }
            if (attempt < maxAttempts - 1) {
                delay(currentDelay)
                currentDelay *= 2
            }
        }
        throw lastError ?: IllegalStateException("Retry exhausted")
    }
}
```

Create `app/src/main/java/com/m3n54/photosync/data/remote/OkHttpCancellable.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        cancel()
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) {
                cont.resumeWithException(e)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response)
        }
    })
}
```

- [ ] **Step 4: Update `ContentUriRequestBody.kt`, `PhotosApiModels.kt`, and `PhotosApiClient.kt`**

`app/src/main/java/com/m3n54/photosync/data/remote/ContentUriRequestBody.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException

class ContentUriRequestBody(
    private val contentResolver: ContentResolver,
    private val uri: Uri,
    private val mimeType: String,
    private val offset: Long,
    private val length: Long,
    private val isCancelled: () -> Boolean = { false },
    private val onProgress: (chunkBytesWritten: Long) -> Unit = {}
) : RequestBody() {

    override fun contentType(): MediaType? = mimeType.toMediaTypeOrNull()

    override fun contentLength(): Long = length

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IOException("Tidak dapat membuka stream file: $uri")
        stream.use { input ->
            var remainingToSkip = offset
            while (remainingToSkip > 0L) {
                val skipped = input.skip(remainingToSkip)
                if (skipped <= 0L) {
                    if (input.read() == -1) throw IOException("EOF sebelum offset $offset")
                    remainingToSkip -= 1L
                } else {
                    remainingToSkip -= skipped
                }
            }

            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = length
            var written = 0L
            while (remaining > 0L) {
                if (isCancelled()) throw IOException("Upload dibatalkan")
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) throw IOException("EOF tak terduga saat membaca chunk")
                sink.write(buffer, 0, read)
                remaining -= read
                written += read
                onProgress(written)
            }
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}
```

`app/src/main/java/com/m3n54/photosync/data/remote/PhotosApiModels.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import kotlinx.serialization.Serializable

@Serializable
data class RemoteAlbum(
    val id: String,
    val title: String? = null
)

@Serializable
data class ListAlbumsResponse(
    val albums: List<RemoteAlbum> = emptyList(),
    val nextPageToken: String? = null
)

@Serializable
data class CreateAlbumRequest(
    val album: NewAlbumPayload
)

@Serializable
data class NewAlbumPayload(
    val title: String
)

@Serializable
data class BatchCreateRequest(
    val albumId: String? = null,
    val newMediaItems: List<NewMediaItem>
)

@Serializable
data class NewMediaItem(
    val description: String = "Uploaded via Personal Photos Sync",
    val simpleMediaItem: SimpleMediaItem
)

@Serializable
data class SimpleMediaItem(
    val fileName: String,
    val uploadToken: String
)

@Serializable
data class BatchCreateResponse(
    val newMediaItemResults: List<BatchCreateResultItem> = emptyList()
)

@Serializable
data class BatchCreateResultItem(
    val uploadToken: String? = null,
    val status: ApiStatus? = null,
    val mediaItem: CreatedMediaItem? = null
)

@Serializable
data class ApiStatus(
    val code: Int? = null,
    val message: String? = null
) {
    fun isSuccess(): Boolean {
        val codeOk = code == null || code == 0
        val messageOk = message.equals("Success", ignoreCase = true) ||
            message.equals("OK", ignoreCase = true)
        if (code == 0) return message == null || messageOk
        return codeOk && messageOk
    }
}

@Serializable
data class CreatedMediaItem(
    val id: String
)
```

`app/src/main/java/com/m3n54/photosync/data/remote/PhotosApiClient.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import com.m3n54.photosync.data.media.ContentHasher
import com.m3n54.photosync.domain.AuthExpiredException
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.HttpApiException
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.TransientApiException
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest

class PhotosApiClient(
    private val httpClient: OkHttpClient,
    private val contentResolver: ContentResolver,
    private val baseUrl: String = "https://photoslibrary.googleapis.com",
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : PhotosRemoteGateway {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val baseHttpUrl = baseUrl.toHttpUrl()

    override suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): UploadResult = withContext(Dispatchers.IO) {
        val actualSize = resolveExactSize(contentUri, sizeBytes)
        val safeMime = sanitizeMimeType(mimeType)
        val safeHeaderName = sanitizeAsciiHeaderValue(fileName)

        val session = startUploadSession(
            accessToken = accessToken,
            safeHeaderName = safeHeaderName,
            safeMime = safeMime,
            totalSize = actualSize
        )

        val effectiveChunkSize = alignChunkSize(chunkSizeBytes, session.granularity)
        val expectedSha = ContentHasher.sha256(contentResolver, contentUri)

        var offset = 0L
        var attemptsOnSession = 0
        while (offset < actualSize) {
            val remaining = actualSize - offset
            val partLength = minOf(effectiveChunkSize, remaining)
            val isFinal = (offset + partLength) >= actualSize
            val command = if (isFinal) "upload, finalize" else "upload"

            val body = ContentUriRequestBody(
                contentResolver = contentResolver,
                uri = contentUri,
                mimeType = safeMime,
                offset = offset,
                length = partLength,
                isCancelled = { !currentCoroutineContext().isActive },
                onProgress = { chunkWritten -> onProgress(offset + chunkWritten, actualSize) }
            )
            val uploadRequest = Request.Builder()
                .url(session.uploadUrl)
                .header("Authorization", "Bearer $accessToken")
                .header("X-Goog-Upload-Command", command)
                .header("X-Goog-Upload-Offset", offset.toString())
                .post(body)
                .build()

            try {
                val tokenResult = httpClient.newCall(uploadRequest).awaitResponse().use { resp ->
                    if (resp.code == 308 && !isFinal) {
                        null
                    } else {
                        ensureSuccess(resp, "Upload bytes")
                        if (isFinal) {
                            resp.body?.string()?.takeIf { it.isNotBlank() }
                                ?: throw IllegalStateException("Upload token kosong")
                        } else {
                            null
                        }
                    }
                }
                offset += partLength
                attemptsOnSession = 0
                if (tokenResult != null) {
                    return@withContext UploadResult(uploadToken = tokenResult, contentSha256 = expectedSha)
                }
            } catch (ex: Exception) {
                if (ex !is TransientApiException && ex !is IOException) throw ex
                attemptsOnSession++
                if (attemptsOnSession >= MAX_SESSION_QUERY_RETRIES) throw ex
                offset = queryUploadOffset(accessToken, session.uploadUrl).coerceIn(0L, actualSize)
            }
        }

        throw IllegalStateException("Upload selesai tanpa menerima uploadToken")
    }

    private data class UploadSession(val uploadUrl: String, val granularity: Long)

    private suspend fun startUploadSession(
        accessToken: String,
        safeHeaderName: String,
        safeMime: String,
        totalSize: Long
    ): UploadSession {
        val startRequest = Request.Builder()
            .url("$baseUrl/v1/uploads")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Length", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Content-Type", safeMime)
            .header("X-Goog-Upload-File-Name", safeHeaderName)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Raw-Size", totalSize.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()

        return httpClient.newCall(startRequest).awaitResponse().use { resp ->
            ensureSuccess(resp, "Start resumable upload")
            val rawUrl = resp.header("X-Goog-Upload-URL")
                ?: throw IllegalStateException("Header X-Goog-Upload-URL tidak ditemukan")
            val validatedUrl = validateUploadUrl(rawUrl)
            val granularity = resp.header("X-Goog-Upload-Chunk-Granularity")?.toLongOrNull() ?: 1L
            UploadSession(validatedUrl, granularity)
        }
    }

    private suspend fun queryUploadOffset(accessToken: String, uploadUrl: String): Long {
        val queryReq = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Goog-Upload-Command", "query")
            .post(ByteArray(0).toRequestBody(null))
            .build()

        return httpClient.newCall(queryReq).awaitResponse().use { resp ->
            ensureSuccess(resp, "Query resumable upload")
            resp.header("X-Goog-Upload-Size-Received")?.toLongOrNull() ?: 0L
        }
    }

    override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> = withContext(Dispatchers.IO) {
        val all = mutableListOf<RemoteAlbumInfo>()
        var pageToken: String? = null
        val seenTokens = mutableSetOf<String>()

        do {
            val urlBuilder = StringBuilder("$baseUrl/v1/albums?pageSize=50")
            if (!pageToken.isNullOrBlank()) {
                if (!seenTokens.add(pageToken)) break
                urlBuilder.append("&pageToken=").append(Uri.encode(pageToken))
            }
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val parsed = httpClient.newCall(request).awaitResponse().use { resp ->
                ensureSuccess(resp, "List albums")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListAlbumsResponse>(raw)
            }
            all.addAll(parsed.albums.map { RemoteAlbumInfo(id = it.id, title = it.title) })
            pageToken = parsed.nextPageToken
        } while (!pageToken.isNullOrBlank() && seenTokens.size < MAX_ALBUM_PAGES)

        all
    }

    override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(CreateAlbumRequest(NewAlbumPayload(title)))
        val request = Request.Builder()
            .url("$baseUrl/v1/albums")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).awaitResponse().use { resp ->
            ensureSuccess(resp, "Create album")
            val raw = resp.body?.string().orEmpty()
            val album = json.decodeFromString<RemoteAlbum>(raw)
            RemoteAlbumInfo(id = album.id, title = album.title)
        }
    }

    override suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateOutcome> = withContext(Dispatchers.IO) {
        require(items.isNotEmpty() && items.size <= 50) { "Jumlah item batchCreate harus 1..50" }
        val payload = json.encodeToString(
            BatchCreateRequest(
                albumId = albumId,
                newMediaItems = items.map {
                    NewMediaItem(simpleMediaItem = SimpleMediaItem(it.fileName, it.uploadToken))
                }
            )
        )
        val request = Request.Builder()
            .url("$baseUrl/v1/mediaItems:batchCreate")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).awaitResponse().use { resp ->
            ensureSuccess(resp, "batchCreate")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<BatchCreateResponse>(raw).newMediaItemResults.map { item ->
                val ok = item.status?.isSuccess() == true && !item.mediaItem?.id.isNullOrBlank()
                BatchCreateOutcome(
                    uploadToken = item.uploadToken,
                    success = ok,
                    mediaItemId = item.mediaItem?.id,
                    errorMessage = item.status?.message ?: if (!ok) "batchCreate ditolak" else null
                )
            }
        }
    }

    private fun resolveExactSize(uri: Uri, fallbackSize: Long): Long {
        val afdSize = runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()
        return if (afdSize != null && afdSize > 0L) afdSize else fallbackSize
    }

    private fun validateUploadUrl(rawUrl: String): String {
        val parsed = rawUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("X-Goog-Upload-URL tidak valid")
        val schemeOk = if (baseHttpUrl.isHttps) parsed.isHttps else parsed.scheme == baseHttpUrl.scheme
        val hostOk = parsed.host == baseHttpUrl.host || parsed.host.endsWith(".googleapis.com")
        if (!schemeOk || !hostOk) {
            throw IllegalStateException("Host/scheme X-Goog-Upload-URL ditolak: ${parsed.host}")
        }
        return rawUrl
    }

    private fun sanitizeAsciiHeaderValue(raw: String): String {
        val ascii = buildString(raw.length) {
            for (ch in raw) {
                if (ch.code in 0x20..0x7E) append(ch)
                else if (ch == '\t') append(' ')
                else if (ch !in listOf('\r', '\n')) append('_')
            }
        }.trim()
        return ascii.ifBlank { "media_upload" }.take(200)
    }

    private fun sanitizeMimeType(raw: String): String {
        return if (MIME_REGEX.matches(raw.trim())) raw.trim() else "application/octet-stream"
    }

    private fun alignChunkSize(requested: Long, granularity: Long): Long {
        if (granularity <= 1L) return requested
        val multiple = maxOf(1L, requested / granularity)
        return multiple * granularity
    }

    private fun ensureSuccess(resp: Response, operation: String) {
        if (resp.isSuccessful) return
        val code = resp.code
        val errBody = runCatching {
            resp.peekBody(MAX_ERROR_PEEK_BYTES).string()
                .replace(Regex("[\\r\\n]+"), " ")
                .trim()
                .take(MAX_ERROR_CHARS)
        }.getOrDefault("")
        if (code == 401) throw AuthExpiredException("$operation: HTTP 401 Unauthorized")
        if (code == 429 || code in 500..599) {
            throw TransientApiException(code, "$operation: HTTP $code $errBody")
        }
        throw HttpApiException(code, "$operation gagal (HTTP $code): $errBody")
    }

    private companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 8L * 1024L * 1024L
        const val MAX_SESSION_QUERY_RETRIES = 3
        const val MAX_ALBUM_PAGES = 100
        const val MAX_ERROR_PEEK_BYTES = 512L
        const val MAX_ERROR_CHARS = 240
        val MIME_REGEX = Regex("^[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+$")
    }
}
```

- [ ] **Step 5: Run remote and retry tests**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.remote.*" --tests "com.m3n54.photosync.domain.RetryPolicyTest" --console=plain`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/domain/PhotosRemoteGateway.kt app/src/main/java/com/m3n54/photosync/domain/RetryPolicy.kt app/src/main/java/com/m3n54/photosync/data/remote/ app/src/test/java/com/m3n54/photosync/data/remote/ app/src/test/java/com/m3n54/photosync/domain/RetryPolicyTest.kt
git commit -m "feat(remote): implement chunked resumable upload, cancellable OkHttp, URL/header sanitization, and domain gateway"
```

---

### Task 6: Resilient Incremental `SyncEngine` & Session-Cached `AlbumResolver` with Stale-Album Eviction

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/domain/AlbumResolver.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/domain/SyncEngine.kt`
- Create: `app/src/test/java/com/m3n54/photosync/domain/AlbumResolverTest.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/domain/SyncEngineTest.kt`

**Interfaces:**
- Produces:
  - `SyncProgress(isRunning, currentIndex, totalCount, currentFileName, currentBytesUploaded, currentBytesTotal, completedCount, failedCount, authRequired)`
  - `AlbumResolver(folderAlbumDao, apiClient)` with `resolveOrCreateAlbumId(accessToken, bucketName)` and `evictBucket(bucketName)`
  - `SyncEngine(tokenProvider: AuthTokenProvider, syncItemDao, albumResolver, apiClient: PhotosRemoteGateway, retryPolicy)`

- [ ] **Step 1: Write failing tests in `AlbumResolverTest.kt` and `SyncEngineTest.kt`**

Create `app/src/test/java/com/m3n54/photosync/domain/AlbumResolverTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AlbumResolverTest {

    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun cachesAllRemoteAlbumsInSessionAndEvictsStaleBucket() = runTest {
        var listCalls = 0
        var createCalls = 0
        val fakeGateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = error("unused")

            override suspend fun listAppAlbums(accessToken: String): List<RemoteAlbumInfo> {
                listCalls++
                return listOf(
                    RemoteAlbumInfo("alb-cam", "Camera"),
                    RemoteAlbumInfo("alb-wa", "WhatsApp")
                )
            }

            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo {
                createCalls++
                return RemoteAlbumInfo("alb-new-$createCalls", title)
            }

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> = error("unused")
        }

        val resolver = AlbumResolver(db.folderAlbumDao(), fakeGateway)
        assertEquals("alb-cam", resolver.resolveOrCreateAlbumId("t", "Camera"))
        assertEquals("alb-wa", resolver.resolveOrCreateAlbumId("t", "WhatsApp"))
        assertEquals(1, listCalls)
        assertEquals(0, createCalls)

        resolver.evictBucket("Camera")
        assertEquals("alb-cam", resolver.resolveOrCreateAlbumId("t", "Camera"))
        assertEquals(2, listCalls)
    }
}
```

Replace `app/src/test/java/com/m3n54/photosync/domain/SyncEngineTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncEngineTest {

    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun teardown() {
        db.close()
    }

    private fun items(count: Int, bucket: String = "Camera") = (1L..count.toLong()).map { idx ->
        LocalMediaItem(
            mediaStoreId = idx,
            contentUri = Uri.parse("content://media/$idx"),
            displayName = "IMG_$idx.jpg",
            bucketName = bucket,
            mimeType = "image/jpeg",
            sizeBytes = 100L,
            dateTakenMillis = 1700000000000L + idx,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
    }

    private val passThroughTokens = object : AuthTokenProvider {
        override suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T = block("tok")
    }

    @Test
    fun commitsIncrementallyByMax50ItemsAndRecordsContentSha256() = runTest {
        val batchSizes = mutableListOf<Int>()
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = UploadResult("tok-$fileName", "sha-$fileName")

            override suspend fun listAppAlbums(accessToken: String) =
                listOf(RemoteAlbumInfo("alb-cam", "Camera"))

            override suspend fun createAlbum(accessToken: String, title: String) =
                RemoteAlbumInfo("alb-cam", title)

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                batchSizes.add(items.size)
                return items.map { BatchCreateOutcome(it.uploadToken, true, "m-${it.uploadToken}", null) }
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(52)) { lastProgress = it }

        assertEquals(listOf(50, 2), batchSizes)
        assertEquals(52, lastProgress.completedCount)
        assertFalse(lastProgress.isRunning)
        val synced = db.syncItemDao().getByStatus(SyncStatus.SYNCED)
        assertEquals(52, synced.size)
        assertEquals("sha-IMG_1.jpg", synced.first { it.mediaStoreId == 1L }.contentSha256)
    }

    @Test
    fun authExpiredRevertsUncommittedUploadingItemsToPendingAndMarksAuthRequired() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult {
                if (fileName == "IMG_2.jpg") throw AuthExpiredException("expired")
                return UploadResult("tok-$fileName", "sha-$fileName")
            }

            override suspend fun listAppAlbums(accessToken: String) = listOf(RemoteAlbumInfo("alb", "Camera"))
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("alb", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(2)) { lastProgress = it }

        assertTrue(lastProgress.authRequired)
        assertFalse(lastProgress.isRunning)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
        assertEquals(2, db.syncItemDao().getByStatus(SyncStatus.PENDING).size)
    }

    @Test
    fun cancellationRethrowsAndResetsUploadingToPendingAndEmitsIsRunningFalse() = runTest {
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ): UploadResult = throw CancellationException("stopped")

            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("a", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress(isRunning = true)
        var threwCancellation = false
        try {
            engine.syncItems(items(1)) { lastProgress = it }
        } catch (_: CancellationException) {
            threwCancellation = true
        }

        assertTrue(threwCancellation)
        assertFalse(lastProgress.isRunning)
        assertEquals(0, db.syncItemDao().getByStatus(SyncStatus.UPLOADING).size)
    }

    @Test
    fun evictsStaleAlbumAndRetriesBatchCreateOn404AndRejectsNullMediaId() = runTest {
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "stale-alb", "Camera", 1L))
        var albumCreates = 0
        val gateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String,
                contentUri: Uri,
                fileName: String,
                mimeType: String,
                sizeBytes: Long,
                onProgress: (Long, Long) -> Unit
            ) = UploadResult("tok-$fileName", "sha-$fileName")

            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String): RemoteAlbumInfo {
                albumCreates++
                return RemoteAlbumInfo("fresh-alb", title)
            }

            override suspend fun batchCreateMediaItems(
                accessToken: String,
                albumId: String?,
                items: List<BatchUploadItem>
            ): List<BatchCreateOutcome> {
                if (albumId == "stale-alb") throw HttpApiException(404, "Album missing")
                return listOf(
                    BatchCreateOutcome("tok-IMG_2.jpg", true, "m-2", null),
                    BatchCreateOutcome("tok-IMG_1.jpg", true, null, null) // missing mediaItemId -> must fail
                )
            }
        }

        val engine = SyncEngine(
            tokenProvider = passThroughTokens,
            syncItemDao = db.syncItemDao(),
            albumResolver = AlbumResolver(db.folderAlbumDao(), gateway),
            apiClient = gateway,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items(2)) { lastProgress = it }

        assertEquals(1, albumCreates)
        assertEquals(1, lastProgress.completedCount)
        assertEquals(1, lastProgress.failedCount)
        assertEquals(1, db.syncItemDao().getByStatus(SyncStatus.SYNCED).size)
        assertEquals(1, db.syncItemDao().getByStatus(SyncStatus.FAILED).size)
    }
}
```

- [ ] **Step 2: Run domain tests to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.*" --console=plain`
Expected: FAIL.

- [ ] **Step 3: Update `AlbumResolver.kt` and `SyncEngine.kt`**

`app/src/main/java/com/m3n54/photosync/domain/AlbumResolver.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AlbumResolver(
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosRemoteGateway
) {
    private val mutex = Mutex()
    private val remoteTitleToIdCache = mutableMapOf<String, String>()
    private var fetchedRemoteList = false

    suspend fun resolveOrCreateAlbumId(accessToken: String, bucketName: String): String = mutex.withLock {
        val cached = folderAlbumDao.getByBucket(bucketName)
        if (cached != null) return cached.googleAlbumId

        if (!fetchedRemoteList) {
            val remoteAlbums = apiClient.listAppAlbums(accessToken)
            for (album in remoteAlbums) {
                val title = album.title?.takeIf { it.isNotBlank() } ?: continue
                remoteTitleToIdCache.putIfAbsent(title, album.id)
            }
            fetchedRemoteList = true
        }

        val existingId = remoteTitleToIdCache[bucketName]
        val resolvedId = if (existingId != null) {
            existingId
        } else {
            val created = apiClient.createAlbum(accessToken, bucketName)
            remoteTitleToIdCache[bucketName] = created.id
            created.id
        }

        folderAlbumDao.upsert(
            FolderAlbumEntity(
                bucketName = bucketName,
                googleAlbumId = resolvedId,
                albumTitle = bucketName,
                createdAt = System.currentTimeMillis()
            )
        )
        resolvedId
    }

    suspend fun evictBucket(bucketName: String) = mutex.withLock {
        folderAlbumDao.deleteByBucket(bucketName)
        remoteTitleToIdCache.remove(bucketName)
        fetchedRemoteList = false
    }
}
```

`app/src/main/java/com/m3n54/photosync/domain/SyncEngine.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class SyncProgress(
    val isRunning: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentFileName: String = "",
    val currentBytesUploaded: Long = 0L,
    val currentBytesTotal: Long = 0L,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val authRequired: Boolean = false
)

class SyncEngine(
    private val tokenProvider: AuthTokenProvider,
    private val syncItemDao: SyncItemDao,
    private val albumResolver: AlbumResolver,
    private val apiClient: PhotosRemoteGateway,
    private val retryPolicy: RetryPolicy = RetryPolicy()
) {
    private data class UploadedEntry(
        val item: LocalMediaItem,
        val uploadToken: String,
        val contentSha256: String
    )

    suspend fun syncItems(
        items: List<LocalMediaItem>,
        onProgress: (SyncProgress) -> Unit
    ) {
        if (items.isEmpty()) return

        var completed = 0
        var failed = 0
        var processedIndex = 0
        var authRequired = false
        val inFlightItems = linkedMapOf<Long, LocalMediaItem>()

        try {
            val groupedByBucket = items.groupBy { it.bucketName }
            for ((bucketName, bucketItems) in groupedByBucket) {
                var albumId: String? = null
                try {
                    albumId = retryPolicy.execute {
                        tokenProvider.withFreshAccessToken { token ->
                            albumResolver.resolveOrCreateAlbumId(token, bucketName)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (authEx: AuthExpiredException) {
                    authRequired = true
                    throw authEx
                } catch (err: Exception) {
                    val entities = bucketItems.map { item ->
                        processedIndex++
                        failed++
                        entity(item, SyncStatus.FAILED, null, null, err.message ?: "Gagal menyiapkan album", null)
                    }
                    syncItemDao.upsertAll(entities)
                    continue
                }

                for (chunk in bucketItems.chunked(MAX_BATCH_SIZE)) {
                    val uploadedChunk = mutableListOf<UploadedEntry>()
                    val uploadingEntities = chunk.map { item ->
                        inFlightItems[item.mediaStoreId] = item
                        entity(item, SyncStatus.UPLOADING, null, albumId, null, null)
                    }
                    syncItemDao.upsertAll(uploadingEntities)

                    val failedUploadEntities = mutableListOf<SyncedItemEntity>()
                    for (item in chunk) {
                        processedIndex++
                        var lastEmitMs = 0L
                        onProgress(
                            SyncProgress(
                                isRunning = true,
                                currentIndex = processedIndex,
                                totalCount = items.size,
                                currentFileName = item.displayName,
                                currentBytesUploaded = 0L,
                                currentBytesTotal = item.sizeBytes,
                                completedCount = completed,
                                failedCount = failed
                            )
                        )
                        try {
                            var uploadResult: UploadResult? = null
                            retryPolicy.execute {
                                tokenProvider.withFreshAccessToken { token ->
                                    uploadResult = apiClient.uploadResumable(
                                        accessToken = token,
                                        contentUri = item.contentUri,
                                        fileName = item.displayName,
                                        mimeType = item.mimeType,
                                        sizeBytes = item.sizeBytes
                                    ) { uploadedBytes, totalBytes ->
                                        val now = System.currentTimeMillis()
                                        if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || uploadedBytes >= totalBytes) {
                                            lastEmitMs = now
                                            onProgress(
                                                SyncProgress(
                                                    isRunning = true,
                                                    currentIndex = processedIndex,
                                                    totalCount = items.size,
                                                    currentFileName = item.displayName,
                                                    currentBytesUploaded = uploadedBytes,
                                                    currentBytesTotal = totalBytes,
                                                    completedCount = completed,
                                                    failedCount = failed
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                            val result = uploadResult ?: throw IllegalStateException("Upload token kosong")
                            uploadedChunk.add(UploadedEntry(item, result.uploadToken, result.contentSha256))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (authEx: AuthExpiredException) {
                            authRequired = true
                            throw authEx
                        } catch (err: Exception) {
                            failed++
                            inFlightItems.remove(item.mediaStoreId)
                            failedUploadEntities.add(
                                entity(item, SyncStatus.FAILED, null, albumId, err.message ?: "Upload gagal", null)
                            )
                        }
                    }
                    if (failedUploadEntities.isNotEmpty()) {
                        syncItemDao.upsertAll(failedUploadEntities)
                    }

                    if (uploadedChunk.isEmpty()) continue

                    try {
                        var activeAlbumId = albumId!!
                        val outcomes = try {
                            batchCreateWithRetry(activeAlbumId, uploadedChunk)
                        } catch (httpEx: HttpApiException) {
                            if (httpEx.statusCode in listOf(400, 403, 404)) {
                                albumResolver.evictBucket(bucketName)
                                activeAlbumId = retryPolicy.execute {
                                    tokenProvider.withFreshAccessToken { token ->
                                        albumResolver.resolveOrCreateAlbumId(token, bucketName)
                                    }
                                }
                                albumId = activeAlbumId
                                batchCreateWithRetry(activeAlbumId, uploadedChunk)
                            } else {
                                throw httpEx
                            }
                        }

                        val outcomeByToken = outcomes.mapNotNull { outcome ->
                            outcome.uploadToken?.let { it to outcome }
                        }.toMap()

                        val committedEntities = uploadedChunk.mapIndexed { idx, entry ->
                            inFlightItems.remove(entry.item.mediaStoreId)
                            val res = outcomeByToken[entry.uploadToken] ?: outcomes.getOrNull(idx)
                            val mediaId = res?.mediaItemId?.takeIf { it.isNotBlank() }
                            if (res?.success == true && mediaId != null) {
                                completed++
                                entity(
                                    item = entry.item,
                                    status = SyncStatus.SYNCED,
                                    googleMediaId = mediaId,
                                    googleAlbumId = activeAlbumId,
                                    error = null,
                                    contentSha256 = entry.contentSha256
                                )
                            } else {
                                failed++
                                entity(
                                    item = entry.item,
                                    status = SyncStatus.FAILED,
                                    googleMediaId = null,
                                    googleAlbumId = activeAlbumId,
                                    error = res?.errorMessage ?: "batchCreate ditolak",
                                    contentSha256 = null
                                )
                            }
                        }
                        syncItemDao.upsertAll(committedEntities)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (authEx: AuthExpiredException) {
                        authRequired = true
                        throw authEx
                    } catch (err: Exception) {
                        val failedEntities = uploadedChunk.map { entry ->
                            failed++
                            inFlightItems.remove(entry.item.mediaStoreId)
                            entity(
                                entry.item,
                                SyncStatus.FAILED,
                                null,
                                albumId,
                                err.message ?: "batchCreate gagal",
                                null
                            )
                        }
                        syncItemDao.upsertAll(failedEntities)
                    }
                }
            }
        } catch (_: AuthExpiredException) {
            authRequired = true
        } finally {
            withContext(NonCancellable) {
                if (inFlightItems.isNotEmpty()) {
                    val reverted = inFlightItems.values.map { item ->
                        entity(item, SyncStatus.PENDING, null, null, null, null)
                    }
                    syncItemDao.upsertAll(reverted)
                    inFlightItems.clear()
                }
                onProgress(
                    SyncProgress(
                        isRunning = false,
                        currentIndex = completed + failed,
                        totalCount = items.size,
                        currentFileName = "",
                        currentBytesUploaded = 0L,
                        currentBytesTotal = 0L,
                        completedCount = completed,
                        failedCount = failed,
                        authRequired = authRequired
                    )
                )
            }
        }
    }

    private suspend fun batchCreateWithRetry(
        albumId: String,
        entries: List<UploadedEntry>
    ): List<BatchCreateOutcome> {
        return retryPolicy.execute {
            tokenProvider.withFreshAccessToken { token ->
                apiClient.batchCreateMediaItems(
                    accessToken = token,
                    albumId = albumId,
                    items = entries.map { BatchUploadItem(it.item.displayName, it.uploadToken) }
                )
            }
        }
    }

    private fun entity(
        item: LocalMediaItem,
        status: SyncStatus,
        googleMediaId: String?,
        googleAlbumId: String?,
        error: String?,
        contentSha256: String?
    ): SyncedItemEntity = SyncedItemEntity(
        mediaStoreId = item.mediaStoreId,
        fingerprint = item.fingerprint,
        bucketName = item.bucketName,
        mimeType = item.mimeType,
        sizeBytes = item.sizeBytes,
        status = status,
        googleMediaItemId = googleMediaId,
        googleAlbumId = googleAlbumId,
        errorMessage = error,
        updatedAt = System.currentTimeMillis(),
        contentSha256 = contentSha256
    )

    private companion object {
        const val MAX_BATCH_SIZE = 50
        const val PROGRESS_THROTTLE_MS = 250L
    }
}
```

- [ ] **Step 4: Run all Milestone 1 tests**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.*" --tests "com.m3n54.photosync.data.*" --tests "com.m3n54.photosync.auth.*" --console=plain`
Expected: PASS across all tests in `domain`, `data`, and `auth`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/domain/AlbumResolver.kt app/src/main/java/com/m3n54/photosync/domain/SyncEngine.kt app/src/test/java/com/m3n54/photosync/domain/AlbumResolverTest.kt app/src/test/java/com/m3n54/photosync/domain/SyncEngineTest.kt
git commit -m "feat(sync): commit batchCreate incrementally, add album session cache/eviction, and fix cancellation/auth recovery"
```


---

## Milestone 2 — P1 High: `AppContainer` DI, Hardened Services/Worker, Video Thumbnails, Gallery Performance & `MediaViewerScreen`

### Task 7: Manual `AppContainer`, Shared `MediaCacheRepository`, `SyncRunCoordinator`, Safe `BackupProgressBus`, & Coil `VideoFrameDecoder`

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/data/media/MediaCacheRepository.kt`
- Create: `app/src/main/java/com/m3n54/photosync/service/SyncRunCoordinator.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/BackupProgressBus.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`
- Create: `app/src/test/java/com/m3n54/photosync/service/BackupProgressBusTest.kt`

**Interfaces:**
- Produces:
  - `MediaCacheRepository`: `val mediaFlow: StateFlow<List<LocalMediaItem>>`, `suspend fun refresh(force: Boolean = true): List<LocalMediaItem>`
  - `SyncRunCoordinator.recoverStaleUploadingRows()` and `SyncRunCoordinator.runWithExistingLock(queue: List<LocalMediaItem>, onProgressUpdate: (SyncProgress) -> Unit = {}): SyncProgress`
  - `BackupProgressBus.tryAcquire()`, `release()`, `isSyncActive()`, `update(SyncProgress)`, `clearSummary()`, `resetAll()`
  - `PhotoSyncApp` implementing `coil.ImageLoaderFactory` with `VideoFrameDecoder.Factory()` registered

- [ ] **Step 1: Write failing tests in `BackupProgressBusTest.kt`**

Create `app/src/test/java/com/m3n54/photosync/service/BackupProgressBusTest.kt`:
```kotlin
package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupProgressBusTest {

    @After
    fun cleanup() {
        BackupProgressBus.resetAll()
    }

    @Test
    fun releaseAlwaysClearsIsRunningFlagEvenAfterAbnormalTermination() {
        assertTrue(BackupProgressBus.tryAcquire())
        assertFalse(BackupProgressBus.tryAcquire())

        BackupProgressBus.update(
            SyncProgress(isRunning = true, currentIndex = 2, totalCount = 5, currentFileName = "a.jpg")
        )
        assertTrue(BackupProgressBus.progress.value.isRunning)

        BackupProgressBus.release()
        assertFalse(BackupProgressBus.isSyncActive())
        assertFalse(BackupProgressBus.progress.value.isRunning)
    }
}
```

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.service.BackupProgressBusTest" --console=plain`
Expected: FAIL (`resetAll` missing and `release()` does not reset `isRunning`).

- [ ] **Step 3: Update `BackupProgressBus.kt` and create `MediaCacheRepository.kt` and `SyncRunCoordinator.kt`**

`app/src/main/java/com/m3n54/photosync/service/BackupProgressBus.kt`:
```kotlin
package com.m3n54.photosync.service

import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

object BackupProgressBus {
    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    private val active = AtomicBoolean(false)

    fun tryAcquire(): Boolean = active.compareAndSet(false, true)

    fun release() {
        _progress.update { current ->
            if (current.isRunning) current.copy(isRunning = false, currentFileName = "")
            else current
        }
        active.set(false)
    }

    fun isSyncActive(): Boolean = active.get()

    fun update(value: SyncProgress) {
        _progress.value = value
    }

    fun clearSummary() {
        if (!_progress.value.isRunning) {
            _progress.value = SyncProgress()
        }
    }

    fun resetAll() {
        active.set(false)
        _progress.value = SyncProgress()
    }
}
```

`app/src/main/java/com/m3n54/photosync/data/media/MediaCacheRepository.kt`:
```kotlin
package com.m3n54.photosync.data.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MediaCacheRepository(
    private val mediaStoreRepository: MediaStoreRepository
) {
    private val refreshMutex = Mutex()
    private val _mediaFlow = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    val mediaFlow: StateFlow<List<LocalMediaItem>> = _mediaFlow.asStateFlow()

    @Volatile
    private var hasLoadedOnce = false

    suspend fun refresh(force: Boolean = true): List<LocalMediaItem> = refreshMutex.withLock {
        if (!force && hasLoadedOnce) return _mediaFlow.value
        val fresh = mediaStoreRepository.loadAllMedia()
        _mediaFlow.value = fresh
        hasLoadedOnce = true
        fresh
    }
}
```

`app/src/main/java/com/m3n54/photosync/service/SyncRunCoordinator.kt`:
```kotlin
package com.m3n54.photosync.service

import android.content.Context
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.AlbumResolver
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.SyncEngine
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class SyncRunCoordinator(
    private val appContext: Context,
    private val tokenProvider: AuthTokenProvider,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosRemoteGateway
) {
    suspend fun recoverStaleUploadingRows() {
        syncItemDao.resetStaleStatus(
            fromStatus = SyncStatus.UPLOADING,
            toStatus = SyncStatus.PENDING,
            updatedAt = System.currentTimeMillis()
        )
    }

    /**
     * Executes a locked sync run. Returns null when another sync already holds the lock.
     */
    suspend fun runWithExistingLock(
        queue: List<LocalMediaItem>,
        onProgressUpdate: (SyncProgress) -> Unit = {}
    ): SyncProgress {
        var lastProgress = SyncProgress()
        val resolver = AlbumResolver(folderAlbumDao, apiClient)
        val engine = SyncEngine(
            tokenProvider = tokenProvider,
            syncItemDao = syncItemDao,
            albumResolver = resolver,
            apiClient = apiClient
        )
        try {
            if (queue.isNotEmpty()) {
                engine.syncItems(queue) { progress ->
                    lastProgress = progress
                    BackupProgressBus.update(progress)
                    BackupNotificationHelper.notifyProgressIfPermitted(appContext, progress)
                    onProgressUpdate(progress)
                }
            }
        } finally {
            withContext(NonCancellable) {
                recoverStaleUploadingRows()
                BackupProgressBus.release()
            }
        }
        return lastProgress
    }
}
```

- [ ] **Step 4: Update `PhotoSyncApp.kt` (Coil `VideoFrameDecoder`, channel init, & async WorkManager reconciliation)**

`app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`:
```kotlin
package com.m3n54.photosync

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PhotoSyncApp : Application(), ImageLoaderFactory {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        BackupNotificationHelper.createChannel(this)
        appScope.launch {
            val settings = SyncPreferencesStore.getInstance(this@PhotoSyncApp).currentSettings()
            if (settings.autoBackupEnabled) {
                AutoBackupScheduler.syncSchedule(this@PhotoSyncApp, settings)
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_thumb_cache"))
                    .maxSizeBytes(128L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .build()
    }
}
```

- [ ] **Step 5: Run `BackupProgressBusTest`**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.service.BackupProgressBusTest" --console=plain`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/service/BackupProgressBus.kt app/src/main/java/com/m3n54/photosync/data/media/MediaCacheRepository.kt app/src/main/java/com/m3n54/photosync/service/SyncRunCoordinator.kt app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt app/src/test/java/com/m3n54/photosync/service/BackupProgressBusTest.kt
git commit -m "feat(service): add MediaCacheRepository, SyncRunCoordinator, safe BackupProgressBus, and Coil VideoFrameDecoder"
```

---

### Task 8: Hardened `BackupForegroundService`, `AutoBackupWorker`, `BackupNotificationHelper`, & `AutoBackupScheduler`

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/service/BackupNotificationHelper.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/AutoBackupWorker.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/AutoBackupScheduler.kt`
- Create: `app/src/test/java/com/m3n54/photosync/service/BackupNotificationHelperTest.kt`
- Create: `app/src/test/java/com/m3n54/photosync/service/AutoBackupWorkerTest.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/service/AutoBackupSchedulerTest.kt`

**Interfaces:**
- Produces:
  - `BackupNotificationHelper.formatProgressText(SyncProgress)` (includes byte percentage for active uploads), `buildProgressNotification(context, text, progress, max, isRunning)` (attaches `PendingIntent` to `MainActivity`, sets `setOngoing(isRunning)`, clears progress bar when `!isRunning`), throttled `notifyProgressIfPermitted`.
  - `BackupForegroundService`: safe against 2nd `onStartCommand` while active, skips already-synced items via `DuplicateChecker`, queries targeted `loadMediaByIds`, acquires `WakeLock` + `WifiLock`, handles Android 15 `onTimeout`.
  - `AutoBackupWorker`: acquires `BackupProgressBus.tryAcquire()` BEFORE reading MediaStore/Room, promotes via `setForeground()` with Android 12+ fallback, caps `Result.retry()` at `runAttemptCount < 3`.
  - `AutoBackupScheduler.cancelAll(context)` cancelling both periodic and one-time work.

- [ ] **Step 1: Write failing tests in `BackupNotificationHelperTest.kt`, `AutoBackupWorkerTest.kt`, and `AutoBackupSchedulerTest.kt`**

Create `app/src/test/java/com/m3n54/photosync/service/BackupNotificationHelperTest.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.domain.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupNotificationHelperTest {

    @Test
    fun authExpiredNotificationIsNotOngoingAndHasContentIntent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        BackupNotificationHelper.createChannel(context)

        val progress = SyncProgress(
            isRunning = false,
            currentIndex = 2,
            totalCount = 10,
            completedCount = 2,
            authRequired = true
        )
        val notification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = BackupNotificationHelper.formatProgressText(progress),
            progress = progress.currentIndex,
            max = progress.totalCount,
            isRunning = progress.isRunning
        )

        assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull(notification.contentIntent)
        assertTrue(BackupNotificationHelper.formatProgressText(progress).contains("kedaluwarsa", ignoreCase = true))
    }

    @Test
    fun runningNotificationIncludesBytePercentAndOngoingFlag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val progress = SyncProgress(
            isRunning = true,
            currentIndex = 1,
            totalCount = 3,
            currentFileName = "VID_1.mp4",
            currentBytesUploaded = 50L,
            currentBytesTotal = 100L
        )
        val text = BackupNotificationHelper.formatProgressText(progress)
        assertTrue(text.contains("50%"))

        val notification = BackupNotificationHelper.buildProgressNotification(
            context = context,
            text = text,
            progress = 1,
            max = 3,
            isRunning = true
        )
        assertFalse((notification.flags and Notification.FLAG_ONGOING_EVENT) == 0)
    }
}
```

Create `app/src/test/java/com/m3n54/photosync/service/AutoBackupWorkerTest.kt`:
```kotlin
package com.m3n54.photosync.service

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.AuthTokenProvider
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class AutoBackupWorkerTest {

    private lateinit var app: Application

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        BackupProgressBus.resetAll()
    }

    @After
    fun teardown() {
        BackupProgressBus.resetAll()
    }

    @Test
    fun returnsRetryImmediatelyWhenSyncLockHeldAndFailsAfterMaxAttempts() = runTest {
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        val store = EncryptedAuthStore(app, usePlainFallbackForTest = true)
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
            android.net.Uri.parse("https://oauth2.googleapis.com/token")
        )
        val req = AuthorizationRequest.Builder(
            serviceConfig, "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE, android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val resp = AuthorizationResponse.Builder(req).setAuthorizationCode("c").build()
        val state = AuthState(resp, null)
        val tok = TokenResponse.Builder(
            TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code").setAuthorizationCode("c")
                .setRedirectUri(android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")).build()
        ).setAccessToken("at").setAccessTokenExpirationTime(System.currentTimeMillis() + 60_000L).build()
        state.update(tok, null)
        store.saveAuthState(state)

        val authManager = GoogleAuthManager(app, store, OkHttpClient())
        val db = SyncDatabase.getInstance(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val prefs = SyncPreferencesStore.getInstance(app)
        val dummyGateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String, contentUri: android.net.Uri, fileName: String,
                mimeType: String, sizeBytes: Long, onProgress: (Long, Long) -> Unit
            ) = UploadResult("t", "s")
            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("a", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String, albumId: String?, items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }
        val coordinator = SyncRunCoordinator(app, authManager, db.syncItemDao(), db.folderAlbumDao(), dummyGateway)

        assertTrue(BackupProgressBus.tryAcquire())
        val worker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setRunAttemptCount(0)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator)
            })
            .build()

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val exhaustedWorker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setRunAttemptCount(3)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator)
            })
            .build()
        assertEquals(ListenableWorker.Result.failure(), exhaustedWorker.doWork())
        authManager.dispose()
    }
}
```

Add `cancelAll` assertion to `app/src/test/java/com/m3n54/photosync/service/AutoBackupSchedulerTest.kt`:
```kotlin
    @Test
    fun cancelAllCancelsBothPeriodicAndOneTimeWork() {
        val wm = WorkManager.getInstance(context)
        val settings = SyncSettings(autoBackupEnabled = true, wifiOnly = false, intervalHours = 6L)
        AutoBackupScheduler.syncSchedule(context, settings)
        AutoBackupScheduler.enqueueImmediate(context, settings)

        AutoBackupScheduler.cancelAll(context)
        val periodic = wm.getWorkInfosForUniqueWork(AutoBackupScheduler.PERIODIC_WORK_NAME).get()
        val oneTime = wm.getWorkInfosForUniqueWork(AutoBackupScheduler.ONE_TIME_WORK_NAME).get()
        assertTrue(periodic.isEmpty() || periodic.all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(oneTime.isEmpty() || oneTime.all { it.state == WorkInfo.State.CANCELLED })
    }
```

- [ ] **Step 2: Run service tests to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.service.*" --console=plain`
Expected: FAIL.

- [ ] **Step 3: Update `BackupNotificationHelper.kt`, `BackupForegroundService.kt`, `AutoBackupWorker.kt`, and `AutoBackupScheduler.kt`**

`app/src/main/java/com/m3n54/photosync/service/BackupNotificationHelper.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.m3n54.photosync.MainActivity
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.SyncProgress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BackupNotificationHelper {
    const val CHANNEL_ID = "backup_progress"
    const val NOTIFICATION_ID = 1001
    private const val THROTTLE_MS = 500L

    private val channelCreated = AtomicBoolean(false)
    private val lastNotifyTimeMs = AtomicLong(0L)

    fun createChannel(context: Context) {
        if (!channelCreated.compareAndSet(false, true)) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Photo Backup Progress",
            NotificationManager.IMPORTANCE_LOW
        )
        context.applicationContext
            .getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    fun formatProgressText(progress: SyncProgress): String {
        return when {
            progress.isRunning && progress.currentBytesTotal > 0L -> {
                val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                    .coerceIn(0L, 100L)
                "Mengunggah ${progress.currentIndex}/${progress.totalCount} ($pct%): ${progress.currentFileName}"
            }
            progress.isRunning -> {
                "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
            }
            progress.authRequired -> {
                "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
            }
            else -> {
                "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
            }
        }
    }

    fun buildProgressNotification(
        context: Context,
        text: String,
        progress: Int,
        max: Int,
        isRunning: Boolean = true
    ): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Personal Photos Sync")
            .setContentText(text)
            .setContentIntent(contentPendingIntent)
            .setOngoing(isRunning)
            .setAutoCancel(!isRunning)

        if (isRunning) {
            builder.setProgress(max, progress, max == 0)
        } else {
            builder.setProgress(0, 0, false)
        }
        return builder.build()
    }

    fun notifyProgressIfPermitted(context: Context, progress: SyncProgress) {
        if (!MediaPermissionsHelper.hasNotificationPermission(context)) return
        val now = System.currentTimeMillis()
        if (progress.isRunning) {
            val prev = lastNotifyTimeMs.get()
            if (now - prev < THROTTLE_MS) return
            lastNotifyTimeMs.set(now)
        } else {
            lastNotifyTimeMs.set(now)
        }
        createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildProgressNotification(
                context = context,
                text = formatProgressText(progress),
                progress = progress.currentIndex,
                max = progress.totalCount,
                isRunning = progress.isRunning
            )
        )
    }
}
```

`app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BackupForegroundService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        BackupProgressBus.release()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val activeJob = AtomicReference<Job?>(null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeJob.getAndSet(null)?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        if (activeJob.get()?.isActive == true) {
            // Do not disturb active sync notification or call stopSelf(latestStartId)
            return START_NOT_STICKY
        }

        BackupNotificationHelper.createChannel(this)
        val initialNotification = BackupNotificationHelper.buildProgressNotification(
            context = this,
            text = "Menyiapkan backup...",
            progress = 0,
            max = targetIds.size,
            isRunning = true
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                BackupNotificationHelper.NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(BackupNotificationHelper.NOTIFICATION_ID, initialNotification)
        }

        if (targetIds.isEmpty() || !BackupProgressBus.tryAcquire()) {
            val behavior = if (targetIds.isEmpty()) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH
            stopForeground(behavior)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var ranNonEmptyQueue = false
        val job = scope.launch {
            val wakeLock = acquireWakeLock()
            val wifiLock = acquireWifiLock()
            var localAuthManager: GoogleAuthManager? = null
            try {
                val app = applicationContext
                val db = SyncDatabase.getInstance(app)
                val okHttp = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(180, TimeUnit.SECONDS)
                    .readTimeout(300, TimeUnit.SECONDS)
                    .build()
                val authManager = GoogleAuthManager(app, EncryptedAuthStore(app), okHttp)
                localAuthManager = authManager
                val apiClient = PhotosApiClient(okHttp, app.contentResolver)
                val coordinator = SyncRunCoordinator(
                    appContext = app,
                    tokenProvider = authManager,
                    syncItemDao = db.syncItemDao(),
                    folderAlbumDao = db.folderAlbumDao(),
                    apiClient = apiClient
                )

                val mediaRepo = MediaStoreRepository(contentResolver)
                val selectedMedia = mediaRepo.loadMediaByIds(targetIds)
                val index = DuplicateIndex.from(db.syncItemDao().getByIds(targetIds.toList()))
                val queue = selectedMedia.filter {
                    !DuplicateChecker.isAlreadySynced(it.mediaStoreId, it.fingerprint, index)
                }
                ranNonEmptyQueue = queue.isNotEmpty()
                coordinator.runWithExistingLock(queue)
            } finally {
                activeJob.set(null)
                localAuthManager?.dispose()
                runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                val shouldRemoveNotif = !ranNonEmptyQueue ||
                    !MediaPermissionsHelper.hasNotificationPermission(applicationContext)
                stopForeground(if (shouldRemoveNotif) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
                stopSelf(startId)
            }
        }
        activeJob.set(job)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeJob.getAndSet(null)?.cancel()
        BackupProgressBus.release()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf(startId)
    }

    override fun onDestroy() {
        activeJob.getAndSet(null)?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java)
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoSync:BackupWakeLock").apply {
                setReferenceCounted(false)
                acquire(30L * 60L * 1000L)
            }
        }.getOrNull()
    }

    private fun acquireWifiLock(): WifiManager.WifiLock? {
        return runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(mode, "PhotoSync:BackupWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    companion object {
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"
        private const val ACTION_STOP = "com.m3n54.photosync.action.STOP_BACKUP"

        fun startBackup(context: Context, mediaIds: LongArray) {
            if (mediaIds.isEmpty()) return
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }

        fun stopBackup(context: Context) {
            val intent = Intent(context, BackupForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
```
*(Note: `AppContainer` in Task 11 replaces the per-service `OkHttpClient`/`GoogleAuthManager` instantiation above with shared application singletons, and removes this fallback secondary constructor on `AutoBackupWorker` once `PhotoSyncApp` provides `container.workerFactory`.)*

`app/src/main/java/com/m3n54/photosync/service/AutoBackupWorker.kt`:
```kotlin
package com.m3n54.photosync.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.PendingQueueFilter
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val authManager: GoogleAuthManager,
    private val syncItemDao: SyncItemDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val syncRunCoordinator: SyncRunCoordinator,
    private val disposeAuthOnFinish: Boolean = false
) : CoroutineWorker(appContext, params) {

    // Temporary default WorkManager constructor removed once AppContainer.workerFactory is wired in Task 11.
    constructor(appContext: Context, params: WorkerParameters) : this(
        appContext = appContext,
        params = params,
        deps = DefaultWorkerDeps.create(appContext)
    )

    private constructor(
        appContext: Context,
        params: WorkerParameters,
        deps: DefaultWorkerDeps
    ) : this(
        appContext = appContext,
        params = params,
        authManager = deps.authManager,
        syncItemDao = deps.db.syncItemDao(),
        prefsStore = SyncPreferencesStore.getInstance(appContext),
        mediaCacheRepo = deps.mediaCacheRepo,
        syncRunCoordinator = deps.coordinator,
        disposeAuthOnFinish = true
    )

    private class DefaultWorkerDeps(
        val db: SyncDatabase,
        val authManager: GoogleAuthManager,
        val mediaCacheRepo: MediaCacheRepository,
        val coordinator: SyncRunCoordinator
    ) {
        companion object {
            fun create(context: Context): DefaultWorkerDeps {
                val app = context.applicationContext
                val db = SyncDatabase.getInstance(app)
                val http = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(180, TimeUnit.SECONDS)
                    .readTimeout(300, TimeUnit.SECONDS)
                    .build()
                val auth = GoogleAuthManager(app, EncryptedAuthStore(app), http)
                val mediaCache = MediaCacheRepository(MediaStoreRepository(app.contentResolver))
                val coordinator = SyncRunCoordinator(
                    appContext = app,
                    tokenProvider = auth,
                    syncItemDao = db.syncItemDao(),
                    folderAlbumDao = db.folderAlbumDao(),
                    apiClient = PhotosApiClient(http, app.contentResolver)
                )
                return DefaultWorkerDeps(db, auth, mediaCache, coordinator)
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        BackupNotificationHelper.createChannel(applicationContext)
        val notification = BackupNotificationHelper.buildProgressNotification(
            context = applicationContext,
            text = "Auto-backup berjalan...",
            progress = 0,
            max = 0,
            isRunning = true
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                BackupNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(BackupNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        if (!authManager.isSignedIn()) return Result.success()
        if (!MediaPermissionsHelper.hasMediaPermissions(applicationContext)) return Result.success()

        if (!BackupProgressBus.tryAcquire()) {
            return if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
        }

        return try {
            val settings = prefsStore.currentSettings()
            val media = mediaCacheRepo.refresh(force = true)
            val records = syncItemDao.getAll()
            val queue = PendingQueueFilter.selectPendingItems(media, records, settings)
            if (queue.isEmpty()) {
                return Result.success()
            }

            runCatching { setForeground(getForegroundInfo()) }
            val lastProgress = syncRunCoordinator.runWithExistingLock(queue)

            when {
                lastProgress.authRequired -> Result.success()
                lastProgress.failedCount > 0 && lastProgress.completedCount == 0 -> {
                    if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
                }
                else -> Result.success()
            }
        } finally {
            if (disposeAuthOnFinish) authManager.dispose()
            BackupProgressBus.release()
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 3
    }
}
```

Add `cancelAll` to `app/src/main/java/com/m3n54/photosync/service/AutoBackupScheduler.kt`:
```kotlin
    fun cancelAll(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(ONE_TIME_WORK_NAME)
    }
```

- [ ] **Step 4: Run service tests**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.service.*" --console=plain`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/service/ app/src/test/java/com/m3n54/photosync/service/
git commit -m "fix(service): harden ForegroundService lifecycle, AutoBackupWorker lock/retry/foreground, and notifications"
```

---

### Task 9: High-Performance `GalleryViewModel` & `GalleryScreen` (Background Merge/Grouping, Android 14+ Partial Access, Selection Safety)

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryViewModel.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt`
- Modify: `app/src/test/java/com/m3n54/photosync/ui/gallery/GalleryViewModelTest.kt`

**Interfaces:**
- Produces:
  - `GalleryDateSection(dateLabel: String, items: List<MediaItemWithStatus>)`
  - `GalleryUiState` with `buckets: List<String>`, `selectedBucket: String?` (`null` = semua folder), `groupedSections: List<GalleryDateSection>`, `hasPartialMediaAccess: Boolean`
  - `GalleryViewModel` with constructor `(savedStateHandle, syncItemDao, mediaCacheRepo, mediaRepo, prefsStore, contentResolver)` + `setPartialAccess(Boolean)`, `selectBucket(String?)`, `var pendingDeleteIds: List<Long>`, `suspend fun verifyEligibleForDelete(candidates: List<LocalMediaItem>): List<LocalMediaItem>`, `markLocalDeleted(List<Long>)`

- [ ] **Step 1: Write failing tests in `GalleryViewModelTest.kt`**

Replace `app/src/test/java/com/m3n54/photosync/ui/gallery/GalleryViewModelTest.kt`:
```kotlin
package com.m3n54.photosync.ui.gallery

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GalleryViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setupMain() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private fun sampleItem(id: Long, bucket: String, sizeBytes: Long = 1024L, isVideo: Boolean = false) =
        LocalMediaItem(
            mediaStoreId = id,
            contentUri = Uri.parse("content://media/$id"),
            displayName = "file_$id.jpg",
            bucketName = bucket,
            mimeType = if (isVideo) "video/mp4" else "image/jpeg",
            sizeBytes = sizeBytes,
            dateTakenMillis = 1700000000000L + id,
            dateModifiedSec = 1700000000L,
            isVideo = isVideo
        )

    @Test
    fun mergesMediaItemsComputesDateSectionsAndRequiresVerifiedRecordForFreeUp() {
        val item1 = sampleItem(1L, "Camera", 1024L)
        val item2 = sampleItem(2L, "All", 2048L, isVideo = true)
        val item3 = sampleItem(3L, "Camera", 1024L)
        val synced = listOf(
            SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L),
            // No googleMediaItemId -> must NOT be eligible for Free Up
            SyncedItemEntity(3L, item3.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, null, "a1", null, 1L)
        )

        val merged = GalleryStateMapper.merge(listOf(item1, item2, item3), synced, selectedBucket = null)
        assertEquals(3, merged.items.size)
        assertEquals(listOf("All", "Camera"), merged.buckets)
        assertEquals(1, merged.groupedSections.size)
        assertEquals(listOf(2L), merged.pendingBackupIds)
        assertEquals(1, merged.freeUpEligibleItems.size)
        assertEquals(1024L, merged.freeUpBytes)
    }

    @Test
    fun selectBucketClearsSelectionAndHandlesRealFolderNamedAll() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java).allowMainThreadQueries().build()
        try {
            val mediaRepo = MediaStoreRepository(app.contentResolver)
            val cacheRepo = MediaCacheRepository(mediaRepo)
            val vm = GalleryViewModel(
                savedStateHandle = SavedStateHandle(),
                syncItemDao = db.syncItemDao(),
                mediaCacheRepo = cacheRepo,
                mediaRepo = mediaRepo,
                prefsStore = SyncPreferencesStore.getInstance(app),
                contentResolver = app.contentResolver
            )
            vm.toggleSelection(10L)
            assertEquals(setOf(10L), vm.uiState.first().selectedIds)

            vm.selectBucket("Camera")
            assertEquals(emptySet<Long>(), vm.uiState.first().selectedIds)
            assertEquals("Camera", vm.uiState.first().selectedBucket)

            vm.selectBucket(null)
            assertNull(vm.uiState.first().selectedBucket)
            assertTrue(vm.pendingDeleteIds.isEmpty())
        } finally {
            db.close()
        }
    }
}
```

- [ ] **Step 2: Run GalleryViewModelTest to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.*" --console=plain`
Expected: FAIL.

- [ ] **Step 3: Update `GalleryViewModel.kt` and `GalleryScreen.kt`**

`app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryViewModel.kt`:
```kotlin
package com.m3n54.photosync.ui.gallery

import android.app.Application
import android.content.ContentResolver
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import com.m3n54.photosync.domain.PendingQueueFilter
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class MediaItemWithStatus(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val errorMessage: String? = null
)

data class GalleryDateSection(
    val dateLabel: String,
    val items: List<MediaItemWithStatus>
)

data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val groupedSections: List<GalleryDateSection> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val selectedIds: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncProgress: SyncProgress = SyncProgress(),
    val hasPartialMediaAccess: Boolean = false
)

object GalleryStateMapper {
    private val dateFormatter: DateTimeFormatter = DateTimeFormatter
        .ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID"))
        .withZone(ZoneId.systemDefault())

    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String?,
        settings: SyncSettings = SyncSettings()
    ): GalleryUiState {
        val index = DuplicateIndex.from(records)
        val buckets = MediaStoreRepository.extractBuckets(media)
        val effectiveBucket = if (selectedBucket != null && selectedBucket in buckets) {
            selectedBucket
        } else {
            null
        }

        val allMerged = media.map { item ->
            val record = index.recordsById[item.mediaStoreId]
            val status = when {
                record?.status == SyncStatus.LOCAL_DELETED && record.fingerprint == item.fingerprint ->
                    SyncStatus.LOCAL_DELETED
                DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, index) ->
                    SyncStatus.SYNCED
                record != null && record.fingerprint == item.fingerprint ->
                    record.status
                else -> SyncStatus.PENDING
            }
            MediaItemWithStatus(
                media = item,
                status = status,
                errorMessage = if (status == SyncStatus.FAILED) record?.errorMessage else null
            )
        }

        val filtered = if (effectiveBucket == null) {
            allMerged
        } else {
            allMerged.filter { it.media.bucketName == effectiveBucket }
        }

        val groupedSections = filtered
            .groupBy { dateFormatter.format(Instant.ofEpochMilli(it.media.dateTakenMillis)) }
            .map { (label, groupItems) -> GalleryDateSection(label, groupItems) }

        val pendingTargets = filtered.filter { entry ->
            val eligibleStatus = entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED
            val matchesScope = effectiveBucket != null ||
                PendingQueueFilter.isFolderMonitored(entry.media.bucketName, settings)
            eligibleStatus && matchesScope
        }.map { it.media.mediaStoreId }

        val freeUpTargets = filtered
            .filter { entry ->
                entry.status == SyncStatus.SYNCED &&
                    DuplicateChecker.isEligibleForFreeUp(entry.media, index.recordsById[entry.media.mediaStoreId])
            }
            .map { it.media }

        return GalleryUiState(
            items = filtered,
            groupedSections = groupedSections,
            buckets = buckets,
            selectedBucket = effectiveBucket,
            pendingBackupIds = pendingTargets,
            freeUpEligibleItems = freeUpTargets,
            freeUpBytes = freeUpTargets.sumOf { it.sizeBytes }
        )
    }
}

class GalleryViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val syncItemDao: SyncItemDao,
    private val mediaCacheRepo: MediaCacheRepository,
    private val mediaRepo: MediaStoreRepository,
    private val prefsStore: SyncPreferencesStore,
    private val contentResolver: ContentResolver
) : ViewModel() {

    // Temporary AndroidViewModel-compatible constructor removed once AppContainer.viewModelFactory is wired in Task 11.
    constructor(application: Application) : this(
        savedStateHandle = SavedStateHandle(),
        syncItemDao = SyncDatabase.getInstance(application).syncItemDao(),
        mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(application.contentResolver)),
        mediaRepo = MediaStoreRepository(application.contentResolver),
        prefsStore = SyncPreferencesStore.getInstance(application),
        contentResolver = application.contentResolver
    )

    private val selectedBucket = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val partialAccess = MutableStateFlow(false)

    var pendingDeleteIds: List<Long>
        get() = savedStateHandle.get<LongArray>(KEY_PENDING_DELETE_IDS)?.toList().orEmpty()
        set(value) {
            savedStateHandle[KEY_PENDING_DELETE_IDS] = value.toLongArray()
        }

    private val mergedStateFlow = combine(
        mediaCacheRepo.mediaFlow,
        syncItemDao.observeAll(),
        selectedBucket,
        prefsStore.settings
    ) { media, records, bucket, settings ->
        GalleryStateMapper.merge(
            media = media,
            records = records,
            selectedBucket = bucket,
            settings = settings
        )
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<GalleryUiState> = combine(
        mergedStateFlow,
        selectedIds,
        BackupProgressBus.progress,
        partialAccess
    ) { base, selection, progress, isPartial ->
        val validSelection = if (selection.isEmpty()) emptySet() else {
            val visibleIds = base.items.asSequence().map { it.media.mediaStoreId }.toSet()
            selection.intersect(visibleIds)
        }
        base.copy(
            selectedIds = validSelection,
            syncProgress = progress,
            hasPartialMediaAccess = isPartial
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    fun refreshGallery() {
        viewModelScope.launch {
            mediaCacheRepo.refresh(force = true)
        }
    }

    fun setPartialAccess(isPartial: Boolean) {
        partialAccess.value = isPartial
    }

    fun selectBucket(bucket: String?) {
        selectedBucket.value = bucket
        selectedIds.value = emptySet()
    }

    fun toggleSelection(id: Long) {
        selectedIds.value = if (id in selectedIds.value) {
            selectedIds.value - id
        } else {
            selectedIds.value + id
        }
    }

    fun clearSelection() {
        selectedIds.value = emptySet()
    }

    fun dismissBackupSummary() {
        BackupProgressBus.clearSummary()
    }

    suspend fun verifyEligibleForDelete(candidates: List<LocalMediaItem>): List<LocalMediaItem> {
        if (candidates.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            val recordsById = syncItemDao.getByIds(candidates.map { it.mediaStoreId })
                .associateBy { it.mediaStoreId }
            MediaDeleteHelper.verifyItemsBeforeDelete(
                items = candidates,
                recordsById = recordsById,
                liveLookup = { ids -> mediaRepo.loadMediaByIds(ids).associateBy { it.mediaStoreId } },
                contentResolver = contentResolver
            )
        }
    }

    fun markLocalDeleted(ids: List<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                syncItemDao.updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, System.currentTimeMillis())
            }
            refreshGallery()
        }
    }

    private companion object {
        const val KEY_PENDING_DELETE_IDS = "pending_delete_ids"
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt`:
```kotlin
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
```

- [ ] **Step 4: Run `GalleryViewModelTest` and compile debug sources**

*(Note: Keep `MainActivity.kt` calling `selectBucket(String)` smoothly during Tasks 9–10 by keeping temporary adapter helpers or wait — in `GalleryViewModel`, include `constructor(application: Application)` and temporary overload `fun selectBucket(bucket: String)` calling `selectBucket(bucket.takeUnless { it == "All" })` until Task 11 removes them and updates `MainActivity.kt`!)*

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.*" --console=plain`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/gallery/ app/src/test/java/com/m3n54/photosync/ui/gallery/
git commit -m "perf(gallery): move merge/grouping to Default dispatcher, guard Free Up eligibility, and handle Android 14 partial access"
```

---

### Task 10: Fixed `MediaViewerScreen` (`ExoPlayer` Lifecycle, Safe Pager, Zoom+Pan, Localized Status & Error Display)

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/ui/viewer/MediaViewerScreen.kt`

**Interfaces:**
- Produces:
  - `MediaViewerScreen(items, initialMediaId, isSignedIn, isSyncRunning, onBack, onBackupSingle, onRequireSignIn, onDeleteSingle)`

- [ ] **Step 1: Update `MediaViewerScreen.kt` to fix all viewer lifecycle, crash, gesture, and UI state issues**

```kotlin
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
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
                            text = "${current.media.bucketName} • ${formatStatusLabel(current.status)}",
                            color = Color.LightGray,
                            modifier = Modifier.weight(1f)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (current.status) {
                                SyncStatus.SYNCED -> {
                                    OutlinedButton(onClick = { itemPendingDelete = current.media }) {
                                        Icon(Icons.Default.Delete, contentDescription = null)
                                        Text(" Hapus Lokal")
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
                                        Icon(Icons.Default.CloudUpload, contentDescription = null)
                                        Text(
                                            when {
                                                current.status == SyncStatus.UPLOADING -> " Mengunggah..."
                                                isSyncRunning -> " Backup Berjalan..."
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
            title = { Text("Hapus salinan lokal?") },
            text = {
                Text("File ${candidate.displayName} akan dihapus dari penyimpanan HP karena sudah tersimpan di Google Photos.")
            },
            confirmButton = {
                Button(onClick = {
                    val target = candidate
                    itemPendingDelete = null
                    onDeleteSingle(target)
                }) {
                    Text("Hapus")
                }
            },
            dismissButton = {
                TextButton(onClick = { itemPendingDelete = null }) { Text("Batal") }
            }
        )
    }
}

private fun formatStatusLabel(status: SyncStatus): String = when (status) {
    SyncStatus.PENDING -> "Belum di-backup"
    SyncStatus.UPLOADING -> "Mengunggah"
    SyncStatus.SYNCED -> "Tersimpan"
    SyncStatus.FAILED -> "Gagal"
    SyncStatus.LOCAL_DELETED -> "Dihapus dari HP"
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
```

- [ ] **Step 2: Commit `MediaViewerScreen` fixes**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/viewer/MediaViewerScreen.kt
git commit -m "fix(viewer): harden ExoPlayer lifecycle, pager bounds, zoom/pan gestures, and error display"
```

---

### Task 11: Refactored `SettingsViewModel`, `SettingsScreen`, `AppContainer` DI Wiring, & Clean `MainActivity`

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/di/AppContainer.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt`
- Delete: `app/src/main/java/com/m3n54/photosync/domain/SyncEngineFactory.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsViewModel.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/MainActivity.kt`
- Create: `app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt`

**Interfaces:**
- Produces:
  - Type-safe `@Serializable` routes: `GalleryRoute`, `ViewerRoute(val mediaId: Long)`, `SettingsRoute`
  - `SettingsViewModel`: private `authManager`, async init on `Dispatchers.IO`, `handleAuthResponse(intent)`, `createAuthIntent(): Result<Intent>`, `signOut()` (stops service, cancels WorkManager, revokes token, clears DB & progress bus), `resetSyncHistory()` blocked while `BackupProgressBus.isSyncActive()`
  - `AppContainer` wired into `PhotoSyncApp` (`Configuration.Provider`) and `MainActivity` (`viewModel(factory = appContainer.viewModelFactory)`)

- [ ] **Step 1: Write failing test `SettingsViewModelTest.kt`**

Create `app/src/test/java/com/m3n54/photosync/ui/settings/SettingsViewModelTest.kt`:
```kotlin
package com.m3n54.photosync.ui.settings

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var app: Application
    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java).allowMainThreadQueries().build()
        BackupProgressBus.resetAll()
    }

    @After
    fun teardown() {
        BackupProgressBus.resetAll()
        db.close()
        Dispatchers.resetMain()
    }

    private fun buildVm(): Pair<SettingsViewModel, GoogleAuthManager> {
        val store = EncryptedAuthStore(app, usePlainFallbackForTest = true)
        val auth = GoogleAuthManager(app, store, OkHttpClient())
        val vm = SettingsViewModel(
            appContext = app,
            authManager = auth,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            prefsStore = SyncPreferencesStore.getInstance(app),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver)),
            progressBus = BackupProgressBus
        )
        return vm to auth
    }

    @Test
    fun resetSyncHistoryIsBlockedWhileSyncActiveAndWipesDbWhenIdle() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        assertTrue(BackupProgressBus.tryAcquire())
        vm.resetSyncHistory()
        assertEquals(1, db.syncItemDao().getAll().size)

        BackupProgressBus.release()
        vm.resetSyncHistory()
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        auth.dispose()
    }

    @Test
    fun signOutWipesLocalSyncTablesAndAuthState() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        vm.signOut()

        assertFalse(vm.uiState.value.isSignedIn)
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        auth.dispose()
    }
}
```

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.settings.*" --console=plain`
Expected: FAIL.

- [ ] **Step 3: Create `AppContainer.kt`, update `PhotoSyncApp.kt` & `BackupForegroundService.kt`, clean temporary constructors in `AutoBackupWorker.kt`/`GalleryViewModel.kt`, and delete `SyncEngineFactory.kt`**

Create `app/src/main/java/com/m3n54/photosync/di/AppContainer.kt`:
```kotlin
package com.m3n54.photosync.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.service.AutoBackupWorker
import com.m3n54.photosync.service.BackupProgressBus
import com.m3n54.photosync.service.SyncRunCoordinator
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsViewModel
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    val database: SyncDatabase by lazy { SyncDatabase.getInstance(appContext) }
    val prefsStore: SyncPreferencesStore by lazy { SyncPreferencesStore.getInstance(appContext) }
    val authStore: EncryptedAuthStore by lazy { EncryptedAuthStore(appContext) }
    val authManager: GoogleAuthManager by lazy { GoogleAuthManager(appContext, authStore, httpClient) }
    val mediaRepo: MediaStoreRepository by lazy { MediaStoreRepository(appContext.contentResolver) }
    val mediaCacheRepo: MediaCacheRepository by lazy { MediaCacheRepository(mediaRepo) }
    val apiClient: PhotosApiClient by lazy { PhotosApiClient(httpClient, appContext.contentResolver) }

    val syncRunCoordinator: SyncRunCoordinator by lazy {
        SyncRunCoordinator(
            appContext = appContext,
            tokenProvider = authManager,
            syncItemDao = database.syncItemDao(),
            folderAlbumDao = database.folderAlbumDao(),
            apiClient = apiClient
        )
    }

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            return when {
                modelClass.isAssignableFrom(GalleryViewModel::class.java) -> GalleryViewModel(
                    savedStateHandle = extras.createSavedStateHandle(),
                    syncItemDao = database.syncItemDao(),
                    mediaCacheRepo = mediaCacheRepo,
                    mediaRepo = mediaRepo,
                    prefsStore = prefsStore,
                    contentResolver = appContext.contentResolver
                ) as T

                modelClass.isAssignableFrom(SettingsViewModel::class.java) -> SettingsViewModel(
                    appContext = appContext,
                    authManager = authManager,
                    authStore = authStore,
                    syncItemDao = database.syncItemDao(),
                    folderAlbumDao = database.folderAlbumDao(),
                    prefsStore = prefsStore,
                    mediaCacheRepo = mediaCacheRepo,
                    progressBus = BackupProgressBus
                ) as T

                else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
    }

    val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters
        ): ListenableWorker? {
            return when (workerClassName) {
                AutoBackupWorker::class.java.name -> AutoBackupWorker(
                    appContext = appContext,
                    params = workerParameters,
                    authManager = authManager,
                    syncItemDao = database.syncItemDao(),
                    prefsStore = prefsStore,
                    mediaCacheRepo = mediaCacheRepo,
                    syncRunCoordinator = syncRunCoordinator
                )
                else -> null
            }
        }
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`:
```kotlin
package com.m3n54.photosync

import android.app.Application
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.m3n54.photosync.di.AppContainer
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PhotoSyncApp : Application(), ImageLoaderFactory, Configuration.Provider {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(container.workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        BackupNotificationHelper.createChannel(this)
        appScope.launch {
            container.syncRunCoordinator.recoverStaleUploadingRows()
            val settings = container.prefsStore.currentSettings()
            if (settings.autoBackupEnabled) {
                AutoBackupScheduler.syncSchedule(this@PhotoSyncApp, settings)
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_thumb_cache"))
                    .maxSizeBytes(128L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .build()
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.m3n54.photosync.PhotoSyncApp
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.DuplicateIndex
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

class BackupForegroundService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        BackupProgressBus.release()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val activeJob = AtomicReference<Job?>(null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeJob.getAndSet(null)?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        if (activeJob.get()?.isActive == true) {
            return START_NOT_STICKY
        }

        BackupNotificationHelper.createChannel(this)
        val initialNotification = BackupNotificationHelper.buildProgressNotification(
            context = this,
            text = "Menyiapkan backup...",
            progress = 0,
            max = targetIds.size,
            isRunning = true
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                BackupNotificationHelper.NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(BackupNotificationHelper.NOTIFICATION_ID, initialNotification)
        }

        if (targetIds.isEmpty() || !BackupProgressBus.tryAcquire()) {
            val behavior = if (targetIds.isEmpty()) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH
            stopForeground(behavior)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var ranNonEmptyQueue = false
        val job = scope.launch {
            val wakeLock = acquireWakeLock()
            val wifiLock = acquireWifiLock()
            try {
                val container = (applicationContext as PhotoSyncApp).container
                val selectedMedia = container.mediaRepo.loadMediaByIds(targetIds)
                val index = DuplicateIndex.from(
                    container.database.syncItemDao().getByIds(targetIds.toList())
                )
                val queue = selectedMedia.filter {
                    !DuplicateChecker.isAlreadySynced(it.mediaStoreId, it.fingerprint, index)
                }
                ranNonEmptyQueue = queue.isNotEmpty()
                container.syncRunCoordinator.runWithExistingLock(queue)
            } finally {
                activeJob.set(null)
                runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                val shouldRemoveNotif = !ranNonEmptyQueue ||
                    !MediaPermissionsHelper.hasNotificationPermission(applicationContext)
                stopForeground(if (shouldRemoveNotif) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
                stopSelf(startId)
            }
        }
        activeJob.set(job)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeJob.getAndSet(null)?.cancel()
        BackupProgressBus.release()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf(startId)
    }

    override fun onDestroy() {
        activeJob.getAndSet(null)?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java)
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoSync:BackupWakeLock").apply {
                setReferenceCounted(false)
                acquire(30L * 60L * 1000L)
            }
        }.getOrNull()
    }

    private fun acquireWifiLock(): WifiManager.WifiLock? {
        return runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(mode, "PhotoSync:BackupWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    companion object {
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"
        private const val ACTION_STOP = "com.m3n54.photosync.action.STOP_BACKUP"

        fun startBackup(context: Context, mediaIds: LongArray) {
            if (mediaIds.isEmpty()) return
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }

        fun stopBackup(context: Context) {
            val intent = Intent(context, BackupForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
```

Remove the temporary secondary constructors (`constructor(application: Application)` in `GalleryViewModel.kt`, `constructor(appContext, params)` + `DefaultWorkerDeps` in `AutoBackupWorker.kt`) and delete `app/src/main/java/com/m3n54/photosync/domain/SyncEngineFactory.kt`.

- [ ] **Step 4: Update `SettingsViewModel.kt`, `SettingsScreen.kt`, and `MainActivity.kt`**

`app/src/main/java/com/m3n54/photosync/ui/settings/SettingsViewModel.kt`:
```kotlin
package com.m3n54.photosync.ui.settings

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.OAuthClientIdValidator
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val isClientIdValid: Boolean = OAuthClientIdValidator.isValid(BuildConfig.GOOGLE_CLIENT_ID),
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val resolvedBrowserName: String? = null,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null
)

class SettingsViewModel(
    private val appContext: Context,
    private val authManager: GoogleAuthManager,
    private val authStore: EncryptedAuthStore,
    private val syncItemDao: SyncItemDao,
    private val folderAlbumDao: FolderAlbumDao,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val progressBus: BackupProgressBus
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SettingsUiState(syncSettings = prefsStore.currentSettings())
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                authManager.refreshSession()
            }
            if (authStore.consumeRecoveryFlag()) {
                _uiState.update {
                    it.copy(statusMessage = "Penyimpanan sesi direset karena kunci keamanan berubah. Silakan login ulang.")
                }
            }
        }
        viewModelScope.launch {
            authManager.authSession.collect { session ->
                _uiState.update {
                    it.copy(
                        isSignedIn = session.isSignedIn,
                        email = session.email,
                        resolvedBrowserName = session.resolvedBrowserName
                    )
                }
            }
        }
        viewModelScope.launch {
            prefsStore.settings.collect { settings ->
                _uiState.update { it.copy(syncSettings = settings) }
            }
        }
        viewModelScope.launch {
            mediaCacheRepo.mediaFlow.collect { media ->
                val buckets = MediaStoreRepository.extractBuckets(media)
                _uiState.update { it.copy(availableBuckets = buckets) }
            }
        }
    }

    suspend fun createAuthIntent(): Result<Intent> = withContext(Dispatchers.IO) {
        runCatching { authManager.createAuthIntent() }
    }

    fun handleAuthResponse(intent: Intent) {
        viewModelScope.launch {
            authManager.handleAuthResponse(intent)
                .onSuccess { outcome ->
                    if (outcome.accountChanged) {
                        BackupForegroundService.stopBackup(appContext)
                        AutoBackupScheduler.cancelAll(appContext)
                        withContext(Dispatchers.IO) {
                            syncItemDao.clearAll()
                            folderAlbumDao.clearAll()
                        }
                    }
                    progressBus.clearSummary()
                    _uiState.update {
                        val suffix = if (outcome.accountChanged) " (riwayat akun lama dibersihkan)" else ""
                        it.copy(statusMessage = "Login berhasil: ${outcome.email ?: "Terhubung"}$suffix")
                    }
                }
                .onFailure { err ->
                    val safeMsg = err.message?.take(120) ?: "Otentikasi gagal"
                    _uiState.update { it.copy(statusMessage = "Login gagal: $safeMsg") }
                }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            BackupForegroundService.stopBackup(appContext)
            AutoBackupScheduler.cancelAll(appContext)
            authManager.revokeAndSignOut()
            withContext(Dispatchers.IO) {
                syncItemDao.clearAll()
                folderAlbumDao.clearAll()
            }
            progressBus.resetAll()
            _uiState.update {
                it.copy(statusMessage = "Akun terputus dan riwayat sync lokal dibersihkan.")
            }
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        prefsStore.setAutoBackupEnabled(enabled)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
        _uiState.update {
            it.copy(
                statusMessage = if (enabled) "Auto-Backup terjadwal aktif." else "Auto-Backup terjadwal dimatikan."
            )
        }
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefsStore.setWifiOnly(wifiOnly)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setRequireCharging(requireCharging: Boolean) {
        prefsStore.setRequireCharging(requireCharging)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setIntervalHours(hours: Long) {
        prefsStore.setIntervalHours(hours)
        AutoBackupScheduler.syncSchedule(appContext, prefsStore.currentSettings())
    }

    fun setMonitorAllFolders(monitorAll: Boolean) {
        prefsStore.setMonitorAllFolders(monitorAll)
    }

    fun toggleMonitoredFolder(bucketName: String) {
        prefsStore.toggleMonitoredFolder(bucketName)
    }

    fun runAutoBackupNow() {
        val current = prefsStore.currentSettings()
        AutoBackupScheduler.enqueueImmediate(appContext, current)
        _uiState.update {
            it.copy(
                statusMessage = if (current.wifiOnly) {
                    "Auto-backup diantrekan (menunggu Wi-Fi)."
                } else {
                    "Auto-backup diantrekan."
                }
            )
        }
    }

    fun resetSyncHistory() {
        if (progressBus.isSyncActive()) {
            _uiState.update {
                it.copy(statusMessage = "Tidak dapat mereset riwayat saat proses backup sedang berjalan.")
            }
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                syncItemDao.clearAll()
                folderAlbumDao.clearAll()
            }
            _uiState.update { it.copy(statusMessage = "Riwayat sync dan peta album direset.") }
        }
    }
}
```

`app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt`:
```kotlin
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
```

`app/src/main/java/com/m3n54/photosync/MainActivity.kt`:
```kotlin
package com.m3n54.photosync

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.RecoverableDeleteItem
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.ui.gallery.GalleryScreen
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
import com.m3n54.photosync.ui.theme.PhotoSyncTheme
import com.m3n54.photosync.ui.viewer.MediaViewerScreen
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
object GalleryRoute

@Serializable
data class ViewerRoute(val mediaId: Long)

@Serializable
object SettingsRoute

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhotoSyncApp).container

        setContent {
            PhotoSyncTheme {
                val navController = rememberNavController()
                val galleryVm: GalleryViewModel = viewModel(factory = container.viewModelFactory)
                val settingsVm: SettingsViewModel = viewModel(factory = container.viewModelFactory)
                val coroutineScope = rememberCoroutineScope()

                var hasMediaPermission by remember {
                    mutableStateOf(MediaPermissionsHelper.hasMediaPermissions(this))
                }
                val recoverableQueue = remember { mutableStateListOf<RecoverableDeleteItem>() }
                var activeRecoverableItem by remember { mutableStateOf<RecoverableDeleteItem?>(null) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasMediaPermission = MediaPermissionsHelper.hasMediaPermissions(this)
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this))
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                    }
                }

                val authLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data ?: return@rememberLauncherForActivityResult
                    settingsVm.handleAuthResponse(data)
                }

                val deleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    val pending = galleryVm.pendingDeleteIds
                    if (result.resultCode == Activity.RESULT_OK && pending.isNotEmpty()) {
                        galleryVm.markLocalDeleted(pending)
                        Toast.makeText(this, "File lokal berhasil dihapus.", Toast.LENGTH_SHORT).show()
                    }
                    galleryVm.pendingDeleteIds = emptyList()
                }

                lateinit var launchNextRecoverable: () -> Unit
                val recoverableDeleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    val current = activeRecoverableItem
                    activeRecoverableItem = null
                    if (result.resultCode == Activity.RESULT_OK && current != null) {
                        coroutineScope.launch {
                            if (MediaDeleteHelper.deleteSingleLegacyUri(contentResolver, current.contentUri)) {
                                galleryVm.markLocalDeleted(listOf(current.mediaStoreId))
                            }
                            launchNextRecoverable()
                        }
                    } else {
                        launchNextRecoverable()
                    }
                }
                launchNextRecoverable = {
                    if (recoverableQueue.isNotEmpty()) {
                        val next = recoverableQueue.removeAt(0)
                        activeRecoverableItem = next
                        recoverableDeleteLauncher.launch(IntentSenderRequest.Builder(next.intentSender).build())
                    }
                }

                val triggerFreeUp: (List<LocalMediaItem>) -> Unit = { rawItems ->
                    coroutineScope.launch {
                        val verified = galleryVm.verifyEligibleForDelete(rawItems)
                        if (verified.isEmpty()) {
                            Toast.makeText(
                                this@MainActivity,
                                "Tidak ada file valid yang lolos verifikasi penghapusan.",
                                Toast.LENGTH_SHORT
                            ).show()
                            galleryVm.refreshGallery()
                            return@launch
                        }

                        if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                            val batch = verified.take(MediaDeleteHelper.DELETE_BATCH_LIMIT)
                            galleryVm.pendingDeleteIds = batch.map { it.mediaStoreId }
                            runCatching {
                                MediaDeleteHelper.createDeleteIntentSender(
                                    contentResolver,
                                    batch.map { it.contentUri }
                                )
                            }.onSuccess { sender ->
                                deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                            }.onFailure {
                                galleryVm.pendingDeleteIds = emptyList()
                                Toast.makeText(
                                    this@MainActivity,
                                    "Gagal meminta izin penghapusan sistem.",
                                    Toast.LENGTH_SHORT
                                ).show()
                                galleryVm.refreshGallery()
                            }
                        } else {
                            val legacyResult = MediaDeleteHelper.deleteLegacy(contentResolver, verified)
                            if (legacyResult.deletedIds.isNotEmpty()) {
                                galleryVm.markLocalDeleted(legacyResult.deletedIds)
                                Toast.makeText(
                                    this@MainActivity,
                                    "${legacyResult.deletedIds.size} file lokal dihapus.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            if (legacyResult.recoverableItems.isNotEmpty()) {
                                recoverableQueue.clear()
                                recoverableQueue.addAll(legacyResult.recoverableItems)
                                launchNextRecoverable()
                            }
                        }
                    }
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    val granted = MediaPermissionsHelper.hasMediaPermissions(this@MainActivity)
                    hasMediaPermission = granted
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (granted) {
                        galleryVm.refreshGallery()
                    }
                }

                LaunchedEffect(hasMediaPermission) {
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                    }
                }

                NavHost(navController = navController, startDestination = GalleryRoute) {
                    composable<GalleryRoute> {
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val authSession by container.authManager.authSession.collectAsStateWithLifecycle()
                        GalleryScreen(
                            uiState = galleryState,
                            isSignedIn = authSession.isSignedIn,
                            hasPermission = hasMediaPermission,
                            onRequestPermission = {
                                permissionLauncher.launch(MediaPermissionsHelper.requiredPermissions())
                            },
                            onOpenAppSettings = {
                                startActivity(MediaPermissionsHelper.createAppSettingsIntent(this@MainActivity))
                            },
                            onSelectBucket = galleryVm::selectBucket,
                            onToggleSelect = galleryVm::toggleSelection,
                            onClearSelection = galleryVm::clearSelection,
                            onOpenViewer = { item -> navController.navigate(ViewerRoute(item.mediaStoreId)) },
                            onStartBackup = { ids ->
                                BackupForegroundService.startBackup(this@MainActivity, ids.toLongArray())
                                galleryVm.clearSelection()
                            },
                            onFreeUpSpace = triggerFreeUp,
                            onDismissBackupSummary = galleryVm::dismissBackupSummary,
                            onOpenSettings = { navController.navigate(SettingsRoute) }
                        )
                    }
                    composable<ViewerRoute> { entry ->
                        val route = entry.toRoute<ViewerRoute>()
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val authSession by container.authManager.authSession.collectAsStateWithLifecycle()
                        MediaViewerScreen(
                            items = galleryState.items,
                            initialMediaId = route.mediaId,
                            isSignedIn = authSession.isSignedIn,
                            isSyncRunning = galleryState.syncProgress.isRunning,
                            onBack = { navController.popBackStack() },
                            onBackupSingle = { id ->
                                BackupForegroundService.startBackup(this@MainActivity, longArrayOf(id))
                            },
                            onRequireSignIn = { navController.navigate(SettingsRoute) },
                            onDeleteSingle = { item -> triggerFreeUp(listOf(item)) }
                        )
                    }
                    composable<SettingsRoute> {
                        val settingsState by settingsVm.uiState.collectAsStateWithLifecycle()
                        SettingsScreen(
                            uiState = settingsState,
                            onBack = { navController.popBackStack() },
                            onLoginViaOpera = {
                                coroutineScope.launch {
                                    settingsVm.createAuthIntent()
                                        .onSuccess { authLauncher.launch(it) }
                                        .onFailure {
                                            Toast.makeText(this@MainActivity, it.message, Toast.LENGTH_LONG).show()
                                        }
                                }
                            },
                            onSignOut = settingsVm::signOut,
                            onToggleAutoBackup = settingsVm::setAutoBackupEnabled,
                            onToggleWifiOnly = settingsVm::setWifiOnly,
                            onToggleRequireCharging = settingsVm::setRequireCharging,
                            onSelectIntervalHours = settingsVm::setIntervalHours,
                            onRunAutoBackupNow = settingsVm::runAutoBackupNow,
                            onToggleMonitorAllFolders = settingsVm::setMonitorAllFolders,
                            onToggleMonitoredFolder = settingsVm::toggleMonitoredFolder,
                            onResetHistory = settingsVm::resetSyncHistory
                        )
                    }
                }
            }
        }
    }
}
```

- [ ] **Step 5: Run full unit test suite to verify Milestone 1 + Milestone 2**

Run: `.\gradlew.bat :app:testDebugUnitTest --rerun-tasks --console=plain`
Expected: PASS (all unit tests across all packages pass with 0 failures).

- [ ] **Step 6: Commit**

```bash
git rm app/src/main/java/com/m3n54/photosync/domain/SyncEngineFactory.kt
git add app/src/main/java/com/m3n54/photosync/di/ app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt app/src/main/java/com/m3n54/photosync/MainActivity.kt app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt app/src/main/java/com/m3n54/photosync/ui/settings/ app/src/test/java/com/m3n54/photosync/ui/settings/
git commit -m "refactor(di): wire AppContainer, type-safe navigation, async settings, and ON_RESUME refresh"
```


---

## Milestone 3 — P2 Polish, Localization, Adaptive Icons, R8 Release Hardening & Final Verification

### Task 12: Indonesian `strings.xml`, Light + Dark Material 3 Theme, Adaptive Launcher Icon & Remove `material-icons-extended`

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `app/build.gradle.kts`
- Modify: `app/src/main/AndroidManifest.xml`
- Create: `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`
- Create: `app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml`
- Create: `app/src/main/res/drawable/ic_launcher_background.xml`
- Create: `app/src/main/res/drawable/ic_launcher_foreground.xml`
- Create: `app/src/main/res/drawable/ic_stat_backup.xml`
- Create: `app/src/main/res/drawable/ic_cloud_upload.xml`
- Create: `app/src/main/res/drawable/ic_delete_sweep.xml`
- Create: `app/src/main/res/drawable/ic_error.xml`
- Create: `app/src/main/res/drawable/ic_play_circle.xml`
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/theme/Theme.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/service/BackupNotificationHelper.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/viewer/MediaViewerScreen.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt`

**Interfaces:**
- Produces: Adaptive launcher icon (`@mipmap/ic_launcher`), notification small icon (`R.drawable.ic_stat_backup`), 4 lightweight UI vector icons replacing `material-icons-extended`, Indonesian default `strings.xml`, and system-aware `PhotoSyncTheme(darkTheme = isSystemInDarkTheme())`.

- [ ] **Step 1: Create adaptive launcher icons and lightweight vector drawables**

Create `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
```

Create `app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
```

Create `app/src/main/res/drawable/ic_launcher_background.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#0F172A"
        android:pathData="M0,0h108v108h-108z" />
</vector>
```

Create `app/src/main/res/drawable/ic_launcher_foreground.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="24"
    android:viewportHeight="24">
    <group
        android:scaleX="0.52"
        android:scaleY="0.52"
        android:translateX="5.76"
        android:translateY="5.76">
        <path
            android:fillColor="#3B82F6"
            android:pathData="M19.35,10.04C18.67,6.59 15.64,4 12,4 9.11,4 6.6,5.64 5.35,8.04 2.34,8.36 0,10.91 0,14c0,3.31 2.69,6 6,6h13c2.76,0 5,-2.24 5,-5 0,-2.64 -2.05,-4.78 -4.65,-4.96z" />
        <path
            android:fillColor="#FFFFFF"
            android:pathData="M14,13v4h-4v-4H7l5,-5 5,5h-3z" />
    </group>
</vector>
```

Create `app/src/main/res/drawable/ic_stat_backup.xml` and `app/src/main/res/drawable/ic_cloud_upload.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24"
    android:tint="#FFFFFF">
    <path
        android:fillColor="@android:color/white"
        android:pathData="M19.35,10.04C18.67,6.59 15.64,4 12,4 9.11,4 6.6,5.64 5.35,8.04 2.34,8.36 0,10.91 0,14c0,3.31 2.69,6 6,6h13c2.76,0 5,-2.24 5,-5 0,-2.64 -2.05,-4.78 -4.65,-4.96zM14,13v4h-4v-4H7l5,-5 5,5h-3z" />
</vector>
```

Create `app/src/main/res/drawable/ic_delete_sweep.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24"
    android:tint="#FFFFFF">
    <path
        android:fillColor="@android:color/white"
        android:pathData="M15,16h4v2h-4zM15,8h7v2h-7zM15,12h6v2h-6zM3,18c0,1.1 0.9,2 2,2h6c1.1,0 2,-0.9 2,-2V8H3v10zM14,5h-3l-1,-1H6L5,5H2v2h12z" />
</vector>
```

Create `app/src/main/res/drawable/ic_error.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24"
    android:tint="#FFFFFF">
    <path
        android:fillColor="@android:color/white"
        android:pathData="M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM13,17h-2v-2h2v2zM13,13h-2V7h2v6z" />
</vector>
```

Create `app/src/main/res/drawable/ic_play_circle.xml`:
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24"
    android:tint="#FFFFFF">
    <path
        android:fillColor="@android:color/white"
        android:pathData="M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM10,16.5v-9l6,4.5 -6,4.5z" />
</vector>
```

- [ ] **Step 2: Populate `app/src/main/res/values/strings.xml`, update `AndroidManifest.xml`, remove `material-icons-extended` from Gradle**

Replace `app/src/main/res/values/strings.xml`:
```xml
<resources>
    <string name="app_name">Personal Photos Sync</string>
    <string name="action_back">Kembali</string>
    <string name="action_settings">Pengaturan</string>
    <string name="action_cancel">Batal</string>
    <string name="action_cancel_count">Batal (%1$d)</string>
    <string name="action_continue">Lanjutkan</string>
    <string name="action_close">Tutup</string>
    <string name="action_delete">Hapus</string>
    <string name="action_manage">Kelola</string>
    <string name="action_relogin">Login Ulang</string>
    <string name="action_backup_count">Backup (%1$d)</string>
    <string name="action_free_up_count">Free up (%1$d)</string>
    <string name="action_login_opera_first">Login Opera Dulu</string>

    <string name="permission_gallery_prompt">Izinkan akses galeri foto &amp; video untuk mulai mem-backup.</string>
    <string name="permission_grant_gallery">Berikan Izin Galeri</string>
    <string name="permission_open_app_settings">Buka Pengaturan Aplikasi</string>
    <string name="permission_partial_banner">Akses galeri sebagian aktif. Pilih foto tambahan atau beri akses penuh.</string>

    <string name="bucket_all">Semua</string>
    <string name="status_pending">Belum di-backup</string>
    <string name="status_uploading">Mengunggah</string>
    <string name="status_synced">Tersimpan</string>
    <string name="status_failed">Gagal</string>
    <string name="status_local_deleted">Dihapus dari HP</string>
    <string name="label_video">Video</string>

    <string name="sync_progress_uploading">Mengunggah %1$d/%2$d: %3$s</string>
    <string name="sync_progress_uploading_percent">Mengunggah %1$d/%2$d (%3$d%%): %4$s</string>
    <string name="sync_auth_expired_banner">Sesi Google kedaluwarsa. Login ulang via Opera.</string>
    <string name="sync_summary_done">Backup selesai: %1$d berhasil, %2$d gagal</string>

    <string name="free_up_dialog_title">Free up space</string>
    <string name="free_up_dialog_message">Hapus %1$d file (%2$s MB) dari memori HP? Hanya file yang sudah terkonfirmasi sukses ter-backup ke Google Photos yang akan dihapus.</string>
    <string name="viewer_delete_local">Hapus Lokal</string>
    <string name="viewer_delete_confirm_title">Hapus salinan lokal?</string>
    <string name="viewer_delete_confirm_body">File %1$s akan dihapus dari penyimpanan HP karena sudah tersimpan di Google Photos.</string>
    <string name="viewer_backup">Backup</string>
    <string name="viewer_uploading">Mengunggah...</string>
    <string name="viewer_sync_running">Backup Berjalan...</string>
    <string name="viewer_login_first">Login Dulu</string>

    <string name="settings_title">Pengaturan &amp; Akun</string>
    <string name="settings_account_title">Akun Google Pribadi (5 TB)</string>
    <string name="settings_account_connected">Terhubung: %1$s</string>
    <string name="settings_account_active_fallback">Akun aktif</string>
    <string name="settings_account_not_signed_in">Belum login (OAuth akan dibuka lewat browser non-Chrome tepercaya)</string>
    <string name="settings_browser_selected">Browser OAuth terpilih: %1$s</string>
    <string name="settings_browser_missing">Tidak ditemukan browser non-Chrome tepercaya (install Opera terlebih dahulu).</string>
    <string name="settings_btn_switch_account">Ganti / Login Ulang</string>
    <string name="settings_btn_login_browser">Login via %1$s</string>
    <string name="settings_btn_sign_out">Keluar</string>
    <string name="settings_sign_out_confirm_title">Keluar dari akun?</string>
    <string name="settings_sign_out_confirm_body">Token sesi akan dicabut dan riwayat sync serta peta album lokal akan dibersihkan dari perangkat.</string>

    <string name="settings_oauth_config_title">Konfigurasi OAuth Build-Time</string>
    <string name="settings_client_id_label">Google Android Client ID: %1$s</string>
    <string name="settings_client_id_empty">(Belum diisi di local.properties)</string>
    <string name="settings_redirect_scheme_label">Redirect scheme manifest: %1$s</string>
    <string name="settings_client_id_invalid_warning">GOOGLE_CLIENT_ID belum diisi atau formatnya tidak valid saat APK di-build. Isi di local.properties lalu rebuild APK.</string>

    <string name="settings_autobackup_title">Auto-Backup (Opsi B)</string>
    <string name="settings_autobackup_subtitle">Sinkronisasi otomatis di latar belakang via WorkManager</string>
    <string name="settings_wifi_only">Hanya via Wi-Fi</string>
    <string name="settings_charging_only">Hanya saat mengisi daya</string>
    <string name="settings_interval_label">Interval berkala</string>
    <string name="settings_interval_hours">%1$d jam</string>
    <string name="settings_run_autobackup_now">Jalankan Auto-Backup Sekarang</string>

    <string name="settings_folders_title">Folder yang Dipantau</string>
    <string name="settings_folders_all">Semua folder foto &amp; video ikut di-backup</string>
    <string name="settings_folders_selected_count">%1$d folder dipilih</string>
    <string name="settings_folders_empty">Belum ada folder terdeteksi. Berikan izin galeri di layar utama terlebih dahulu.</string>
    <string name="settings_reset_history">Reset Riwayat Sync Lokal</string>
    <string name="settings_reset_confirm_title">Reset riwayat sync?</string>
    <string name="settings_reset_confirm_body">Daftar status backup dan peta album lokal akan dihapus. File di HP dan di Google Photos tidak dihapus.</string>

    <string name="notif_channel_name">Progres Backup Foto</string>
    <string name="notif_preparing">Menyiapkan backup...</string>
    <string name="notif_auth_expired">Sesi login kedaluwarsa. Buka app untuk login ulang via Opera.</string>
    <string name="notif_finished">Selesai: %1$d berhasil, %2$d gagal</string>
</resources>
```

Update `app/src/main/AndroidManifest.xml` `<application>` attributes to include:
```xml
        android:icon="@mipmap/ic_launcher"
        android:roundIcon="@mipmap/ic_launcher_round"
```

Remove `androidx-material-icons-extended` from `gradle/libs.versions.toml` and `implementation(libs.androidx.material.icons.extended)` from `app/build.gradle.kts`.

- [ ] **Step 3: Update `Theme.kt` for Light + Dark Material 3 support**

```kotlin
package com.m3n54.photosync.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkPalette = darkColorScheme(
    primary = Color(0xFF3B82F6),
    secondary = Color(0xFF10B981),
    background = Color(0xFF0F172A),
    surface = Color(0xFF1E293B),
    error = Color(0xFFEF4444),
    onPrimary = Color.White,
    onBackground = Color(0xFFF8FAFC),
    onSurface = Color(0xFFF8FAFC)
)

private val LightPalette = lightColorScheme(
    primary = Color(0xFF2563EB),
    secondary = Color(0xFF059669),
    background = Color(0xFFF8FAFC),
    surface = Color(0xFFFFFFFF),
    error = Color(0xFFDC2626),
    onPrimary = Color.White,
    onBackground = Color(0xFF0F172A),
    onSurface = Color(0xFF0F172A)
)

@Composable
fun PhotoSyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkPalette else LightPalette,
        content = content
    )
}
```

- [ ] **Step 4: Wire bundled vector icons and `stringResource` / `context.getString` in `BackupNotificationHelper`, `GalleryScreen`, `MediaViewerScreen`, and `SettingsScreen`**

Update `app/src/main/java/com/m3n54/photosync/service/BackupNotificationHelper.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.m3n54.photosync.MainActivity
import com.m3n54.photosync.R
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.domain.SyncProgress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BackupNotificationHelper {
    const val CHANNEL_ID = "backup_progress"
    const val NOTIFICATION_ID = 1001
    private const val THROTTLE_MS = 500L

    private val channelCreated = AtomicBoolean(false)
    private val lastNotifyTimeMs = AtomicLong(0L)

    fun createChannel(context: Context) {
        if (!channelCreated.compareAndSet(false, true)) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        context.applicationContext
            .getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    fun formatProgressText(context: Context, progress: SyncProgress): String {
        return when {
            progress.isRunning && progress.currentBytesTotal > 0L -> {
                val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                    .coerceIn(0L, 100L)
                    .toInt()
                context.getString(
                    R.string.sync_progress_uploading_percent,
                    progress.currentIndex,
                    progress.totalCount,
                    pct,
                    progress.currentFileName
                )
            }
            progress.isRunning -> {
                context.getString(
                    R.string.sync_progress_uploading,
                    progress.currentIndex,
                    progress.totalCount,
                    progress.currentFileName
                )
            }
            progress.authRequired -> context.getString(R.string.notif_auth_expired)
            else -> context.getString(R.string.notif_finished, progress.completedCount, progress.failedCount)
        }
    }

    fun formatProgressText(progress: SyncProgress): String {
        return when {
            progress.isRunning && progress.currentBytesTotal > 0L -> {
                val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                    .coerceIn(0L, 100L)
                "Mengunggah ${progress.currentIndex}/${progress.totalCount} ($pct%): ${progress.currentFileName}"
            }
            progress.isRunning -> {
                "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
            }
            progress.authRequired -> "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
            else -> "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
        }
    }

    fun buildProgressNotification(
        context: Context,
        text: String,
        progress: Int,
        max: Int,
        isRunning: Boolean = true
    ): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentPendingIntent)
            .setOngoing(isRunning)
            .setAutoCancel(!isRunning)

        if (isRunning) {
            builder.setProgress(max, progress, max == 0)
        } else {
            builder.setProgress(0, 0, false)
        }
        return builder.build()
    }

    fun notifyProgressIfPermitted(context: Context, progress: SyncProgress) {
        if (!MediaPermissionsHelper.hasNotificationPermission(context)) return
        val now = System.currentTimeMillis()
        if (progress.isRunning) {
            val prev = lastNotifyTimeMs.get()
            if (now - prev < THROTTLE_MS) return
            lastNotifyTimeMs.set(now)
        } else {
            lastNotifyTimeMs.set(now)
        }
        createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildProgressNotification(
                context = context,
                text = formatProgressText(context, progress),
                progress = progress.currentIndex,
                max = progress.totalCount,
                isRunning = progress.isRunning
            )
        )
    }
}
```

Update `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt`:
```kotlin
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.m3n54.photosync.R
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
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    if (uiState.selectedIds.isNotEmpty()) {
                        TextButton(onClick = onClearSelection) {
                            Text(stringResource(R.string.action_cancel_count, uiState.selectedIds.size))
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_settings)
                        )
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
                    Text(stringResource(R.string.permission_gallery_prompt))
                    Spacer(Modifier.size(12.dp))
                    Button(onClick = onRequestPermission) {
                        Text(stringResource(R.string.permission_grant_gallery))
                    }
                    Spacer(Modifier.size(8.dp))
                    OutlinedButton(onClick = onOpenAppSettings) {
                        Text(stringResource(R.string.permission_open_app_settings))
                    }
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
                            stringResource(R.string.permission_partial_banner),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRequestPermission) {
                            Text(stringResource(R.string.action_manage))
                        }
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
                        label = { Text(stringResource(R.string.bucket_all)) }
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
                    val progressLabel = if (progress.currentBytesTotal > 0L) {
                        val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                            .coerceIn(0L, 100L)
                            .toInt()
                        stringResource(
                            R.string.sync_progress_uploading_percent,
                            progress.currentIndex,
                            progress.totalCount,
                            pct,
                            progress.currentFileName
                        )
                    } else {
                        stringResource(
                            R.string.sync_progress_uploading,
                            progress.currentIndex,
                            progress.totalCount,
                            progress.currentFileName
                        )
                    }
                    Text(progressLabel, style = MaterialTheme.typography.bodySmall)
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
                            stringResource(R.string.sync_auth_expired_banner),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Row {
                            TextButton(onClick = onDismissBackupSummary) {
                                Text(stringResource(R.string.action_close))
                            }
                            TextButton(onClick = onOpenSettings) {
                                Text(stringResource(R.string.action_relogin))
                            }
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
                            stringResource(R.string.sync_summary_done, progress.completedCount, progress.failedCount),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissBackupSummary) {
                            Text(stringResource(R.string.action_close))
                        }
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
                    Icon(
                        painterResource(R.drawable.ic_cloud_upload),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (isSignedIn) stringResource(R.string.action_backup_count, pendingIds.size)
                        else stringResource(R.string.action_login_opera_first)
                    )
                }

                OutlinedButton(
                    onClick = { showFreeUpDialog = true },
                    enabled = uiState.freeUpEligibleItems.isNotEmpty() && !progress.isRunning
                ) {
                    Icon(
                        painterResource(R.drawable.ic_delete_sweep),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_free_up_count, uiState.freeUpEligibleItems.size))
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
        val mb = String.format(Locale.US, "%.1f", uiState.freeUpBytes / (1024.0 * 1024.0))
        AlertDialog(
            onDismissRequest = { showFreeUpDialog = false },
            title = { Text(stringResource(R.string.free_up_dialog_title)) },
            text = { Text(stringResource(R.string.free_up_dialog_message, uiState.freeUpEligibleItems.size, mb)) },
            confirmButton = {
                Button(onClick = {
                    showFreeUpDialog = false
                    onFreeUpSpace(uiState.freeUpEligibleItems)
                }) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { showFreeUpDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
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
                painter = painterResource(R.drawable.ic_play_circle),
                contentDescription = stringResource(R.string.label_video),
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
                contentDescription = stringResource(R.string.status_synced),
                tint = Color(0xFF10B981),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(18.dp)
            )
            SyncStatus.FAILED -> Icon(
                painter = painterResource(R.drawable.ic_error),
                contentDescription = stringResource(R.string.status_failed),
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
```

Update `app/src/main/java/com/m3n54/photosync/ui/viewer/MediaViewerScreen.kt`:
- Replace `import androidx.compose.material.icons.filled.CloudUpload` with `import androidx.compose.ui.res.painterResource`, `import androidx.compose.ui.res.stringResource`, and `import com.m3n54.photosync.R`.
- Replace `Icon(Icons.Default.CloudUpload, ...)` with `Icon(painterResource(R.drawable.ic_cloud_upload), contentDescription = null)`.
- Replace status label helper and dialog/button literals with `stringResource(...)`:
```kotlin
@Composable
private fun localizedStatusLabel(status: SyncStatus): String = when (status) {
    SyncStatus.PENDING -> stringResource(R.string.status_pending)
    SyncStatus.UPLOADING -> stringResource(R.string.status_uploading)
    SyncStatus.SYNCED -> stringResource(R.string.status_synced)
    SyncStatus.FAILED -> stringResource(R.string.status_failed)
    SyncStatus.LOCAL_DELETED -> stringResource(R.string.status_local_deleted)
}
```
  And in `MediaViewerScreen`: use `stringResource(R.string.action_back)`, `stringResource(R.string.viewer_delete_local)`, `stringResource(R.string.viewer_uploading)`, `stringResource(R.string.viewer_sync_running)`, `stringResource(R.string.viewer_backup)`, `stringResource(R.string.viewer_login_first)`, `stringResource(R.string.viewer_delete_confirm_title)`, `stringResource(R.string.viewer_delete_confirm_body, candidate.displayName)`, `stringResource(R.string.action_delete)`, `stringResource(R.string.action_cancel)`.

Update `app/src/main/java/com/m3n54/photosync/ui/settings/SettingsScreen.kt`:
- Add `import androidx.compose.ui.res.stringResource` and `import com.m3n54.photosync.R`, replacing every visible text literal and dialog label in `SettingsScreen.kt` with `stringResource(R.string.settings_*)` and `stringResource(R.string.action_*)` matching the exact keys added in Step 2.

- [ ] **Step 5: Run tests and lint**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug --console=plain`
Expected: PASS (0 test failures, 0 lint errors, 0 `MissingApplicationIcon` warnings).

- [ ] **Step 6: Commit**

```bash
git add gradle/libs.versions.toml app/build.gradle.kts app/src/main/AndroidManifest.xml app/src/main/res/ app/src/main/java/com/m3n54/photosync/ui/ app/src/main/java/com/m3n54/photosync/service/BackupNotificationHelper.kt
git commit -m "feat(ui): add adaptive icons, Light/Dark M3 theme, strings.xml localization, and drop material-icons-extended"
```

---

### Task 13: R8 Minification, Resource Shrinking, Complete `proguard-rules.pro` & README Update

**Files:**
- Modify: `app/build.gradle.kts:42-50`
- Modify: `app/proguard-rules.pro`
- Modify: `README.md`

**Interfaces:**
- Produces: Shrunk, R8-obfuscated release APK (`app-release-unsigned.apk` or signed APK) with verified keep rules and up-to-date README documentation.

- [ ] **Step 1: Enable R8 & resource shrinking in `app/build.gradle.kts`**

```kotlin
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
```

- [ ] **Step 2: Write complete keep rules in `app/proguard-rules.pro`**

```proguard
# Personal Photos Sync R8 / ProGuard rules

# Kotlinx Serialization DTOs & Type-Safe Navigation Routes
-keepattributes *Annotation*,InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.m3n54.photosync.data.remote.**$$serializer { *; }
-keepclassmembers class com.m3n54.photosync.data.remote.** {
    *** Companion;
}
-keep class com.m3n54.photosync.GalleryRoute { *; }
-keep class com.m3n54.photosync.ViewerRoute** { *; }
-keep class com.m3n54.photosync.SettingsRoute { *; }

# WorkManager Workers instantiated via reflection / custom WorkerFactory
-keep class * extends androidx.work.ListenableWorker {
    public <init>(...);
}

# Room Database & TypeConverters
-keep class * extends androidx.room.RoomDatabase
-keep class com.m3n54.photosync.data.local.SyncConverters { *; }
-dontwarn androidx.room.paging.**

# AppAuth-Android
-keep class net.openid.appauth.** { *; }
-dontwarn net.openid.appauth.**

# AndroidX Security Crypto / Google Tink
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Media3 ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
```

- [ ] **Step 3: Update `README.md` to reflect read-only Client ID, chunked resumable upload, SHA-256 verification, and trusted browser allowlist**

Replace `README.md` lines 6–21 with:
```markdown
## Fitur Utama

- **OAuth PKCE Non-Chrome Terpercaya (`AppAuth` + `EncryptedSharedPreferences`)**
  - Menolak `com.android.chrome` (dan varian Chrome Beta/Dev/Canary) serta memprioritaskan Opera (`com.opera.browser`, `com.opera.touch`, `com.opera.gx`, `com.opera.mini.native`) lewat allowlist `NonChromeBrowserMatcher` yang dipasangkan langsung ke `AuthorizationService` agar AppAuth tidak salah membuka browser lain.
  - Token & status sesi (`AuthState`, `accountSub`) disimpan terenkripsi menggunakan Android Keystore (`EncryptedSharedPreferences`) dengan pemulihan aman jika Keystore rusak dan pencabutan token (`revoke`) saat keluar akun.
- **Galeri Lokal & Preview Layar Penuh**
  - Membaca foto dan video dari `MediaStore` dengan pengelompokan tanggal di background dispatcher, filter chip per folder, thumbnail video lewat Coil `VideoFrameDecoder`, dan dukungan akses foto parsial Android 14+.
  - Viewer layar penuh mendukung pinch-to-zoom + pan untuk gambar dan `Media3 ExoPlayer` dengan kontrol siklus hidup penuh untuk video.
- **Resumable Chunked Upload & Album Otomatis**
  - Mengunggah media secara streaming dalam chunk 8 MB (`X-Goog-Upload-Command: upload` / `query` / `finalize`) menggunakan `ContentUriRequestBody` ke `https://photoslibrary.googleapis.com/v1/uploads`.
  - Mengelompokkan item per folder menjadi album Google Photos (`AlbumResolver`) dan mengirim `mediaItems:batchCreate` secara inkremental maksimal **50 item per request**.
  - Menghindari duplikasi upload menggunakan `DuplicateChecker` (deteksi edit in-place lewat `fingerprint` + hash konten `SHA-256`).
- **Auto-Backup Terjadwal (WorkManager, Opsi B) & Monitored Folders**
  - Pengaturan auto-backup berkala (6/12/24 jam) dengan opsi **Hanya via Wi-Fi**, **Hanya saat mengisi daya**, dan pemilih **Folder yang Dipantau**.
- **Free Up Space Aman**
  - Hanya menghapus file lokal berstatus `SYNCED` yang memiliki `googleMediaItemId` valid serta lolos verifikasi ulang `MediaStore` + `SHA-256`, melalui `MediaStore.createDeleteRequest` (API 30+) atau `ContentResolver.delete` + `RecoverableSecurityException` (API 26–29), lalu menandai status `LOCAL_DELETED`.
```

- [ ] **Step 4: Build release APK to verify R8 compilation & rules**

Run: `.\gradlew.bat :app:assembleRelease --console=plain`
Expected: `BUILD SUCCESSFUL` with exit code 0.

- [ ] **Step 5: Commit**

```bash
git add app/build.gradle.kts app/proguard-rules.pro README.md
git commit -m "build(release): enable R8 minification, resource shrinking, and ProGuard keep rules"
```

---

### Task 14: Full Verification Gate & Final Audit Sign-Off

**Files:**
- Verify all files across repository; no new application edits unless a gate catches an issue.

- [ ] **Step 1: Run fresh full unit test suite**

Run: `.\gradlew.bat :app:testDebugUnitTest --rerun-tasks --console=plain`
Expected: `BUILD SUCCESSFUL`, 0 failures, 0 errors, 0 skipped across all 20+ test suites.

- [ ] **Step 2: Run Android Lint**

Run: `.\gradlew.bat :app:lintDebug --console=plain`
Expected: `BUILD SUCCESSFUL`, 0 errors (and 0 `AppLinkUrlError`, `SelectedPhotoAccess`, `DataExtractionRules`, or `MissingApplicationIcon` warnings).

- [ ] **Step 3: Build both Debug and Release APKs**

Run: `.\gradlew.bat :app:assembleDebug :app:assembleRelease --console=plain`
Expected: `BUILD SUCCESSFUL` with exit code 0.

- [ ] **Step 4: Verify clean git status and zero leftover dead code**

Run: `git status -sb`
Expected: Clean working tree on `main` (all tasks committed cleanly) and generated `app/schemas/com.m3n54.photosync.data.local.SyncDatabase/2.json` tracked in git.

---

## Ultra Review Finding Coverage Matrix

| Audit ID | Severity | Covered By |
| :--- | :--- | :--- |
| P0-1 (In-place edited file & fingerprint collision deletion) | P0 | Tasks 2, 4, 5, 6, 9, 11 |
| P0-2 (OAuth open denylist & AppAuth overwriting Opera) | P0 | Task 3 |
| P0-3 (`SyncEngine` token buffering, `UPLOADING` stranding, `CancellationException`, `isRunning` lock) | P0 | Tasks 6, 7 |
| P0-4 (`BackupForegroundService` second intent killing active backup) | P0 | Tasks 8, 10 |
| P0-5 (Sign-out / account switch DB leak & token-resurrection race) | P0 | Tasks 3, 6, 8, 11 |
| P0-6 (`Free up space` API 26–29 silent delete fail + false `LOCAL_DELETED`) | P0 | Tasks 1, 4, 9, 11 |
| P0-7 (`AppLinkUrlError` lint error & non-ASCII filename OkHttp crash) | P0 | Tasks 1, 5 |
| P1-1 (Coil `VideoFrameDecoder` never registered) | P1 | Task 7 |
| P1-2 (Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED`, `ON_RESUME`, Settings deep link) | P1 | Tasks 1, 4, 9, 11 |
| P1-3 (Single-shot upload, uncancellable OkHttp, stale `MediaStore.SIZE`, unwired byte progress) | P1 | Tasks 5, 6, 8 |
| P1-4 (HTTP 401 never tries 1× silent refresh; `handleAuthResponse` cancelled on rotation) | P1 | Tasks 3, 11 |
| P1-5 (`AutoBackupWorker` TOCTOU race, 10-min timeout, uncapped `Result.retry()`) | P1 | Task 8 |
| P1-6 (`batchCreate` index-only match & `mediaItem == null` marked `SYNCED`) | P1 | Tasks 5, 6 |
| P1-7 (`MediaViewerScreen` out-of-bounds, `ExoPlayer` leak/stale binding, blocked pager swipe) | P1 | Task 10 |
| P1-8 (SQLite >997 `IN` crash, `pendingDeleteIds` rotation loss, `SYNCED` selection re-upload) | P1 | Tasks 2, 8, 9, 11 |
| P1-9 (Leaked `OkHttpClient`/`AuthorizationService`, Main-thread Keystore/merge/grouping, missing `dataExtractionRules` & Keystore recovery) | P1 | Tasks 1, 3, 7, 9, 11 |
| P1-10 (Sticky notification, un-clearable auth banner, Android 15 `onTimeout`, unvalidated Client ID) | P1 | Tasks 3, 8, 9, 11 |
| P2-1 (Room `exportSchema = false`, missing migration & indices) | P2 | Task 2 |
| P2-2 (Missing icon/networkSecurityConfig/URL host validation, `isMinifyEnabled = false`, bloated `material-icons-extended`) | P2 | Tasks 1, 5, 12, 13 |
| P2-3 (N+1 `listAppAlbums` & 3× startup `MediaStore` scan) | P2 | Tasks 6, 7, 9, 11 |
| P2-4 (Missing `WakeLock`/`WifiLock` & notification throttling) | P2 | Task 8 |
| P2-5 (Package cycle `domain <-> data.remote` & manual coupling) | P2 | Tasks 3, 5, 7, 11 |
| P2-6 (Unbounded HTTP error bodies & `SyncPreferencesStore` race) | P2 | Tasks 2, 5 |
| P2-7 (Light theme, viewer raw enum/`errorMessage`, `strings.xml`, `"All"` sentinel, `.trim()` Client ID, `resetSyncHistory` guard) | P2 | Tasks 1, 9, 10, 11, 12 |
| P2-8 (Dead code `upsertAll`, `setMonitoredFolders`, `isSyncActive`, `androidx-junit`) | P2 | Tasks 1, 2, 6, 8, 11 |
