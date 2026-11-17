# Personal Photos Sync (Android) — Design Specification

**Date:** 2026-11-17  
**Target Directory:** `C:\Menza\photo-sync`  
**Repository:** `https://github.com/m3n54/photo-sync`  
**Platform:** Native Android (Kotlin + Jetpack Compose)

---

## 1. Purpose & Constraints

**Personal Photos Sync** is a standalone Android application that lets the user browse local photos and videos like a gallery app, sign in to a personal 5 TB Google account, and back up media to Google Photos without adding that Google account to Android's system AccountManager (bypassing Family Link account restrictions on the device).

### Core Constraints
- **No system Google account addition:** Authentication and tokens live exclusively inside the app.
- **Non-Chrome OAuth flow:** Family Link restricts adding a second account in Google Chrome on the device, while **Opera** allows signing in. OAuth must explicitly avoid `com.android.chrome` and route through Opera (or another non-Chrome browser).
- **Google Photos API scope boundaries (post-March 2025):** The app uses `photoslibrary.appendonly` and `photoslibrary.readonly.appcreateddata`. It can upload media, create albums, and read albums/media created by this app itself, but cannot list pre-existing cloud photos uploaded outside this app.
- **Phase 1 Trigger (Option A):** Manual backup triggered by the user from the app, executed safely via a Foreground Service.
- **Phase 2 Readiness (Option B):** Sync engine is decoupled so `WorkManager` background auto-backup (Wi-Fi/charging constraints) can be added cleanly later.

---

## 2. Authentication & Google Cloud Console Setup

### 2.1 Google Cloud Console Configuration
- **OAuth Client Type:** **Android** (package name `com.m3n54.photosync` and signing certificate SHA-1).
- **Advanced Settings:** Enable **Custom URI schemes** on the Android OAuth client so AppAuth can receive `com.googleusercontent.apps.<CLIENT_ID_PREFIX>:/oauth2redirect`.
- **Scopes:**
  - `https://www.googleapis.com/auth/photoslibrary.appendonly`
  - `https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata`
  - `openid`, `email`, `profile`
- **Public Repo Hygiene:** No `client_secret` is used by Android PKCE OAuth. The `clientId` and redirect scheme are injected from `local.properties` (ignored by Git) into `BuildConfig`, with an optional Settings override for flexibility.

### 2.2 Non-Chrome OAuth Flow (AppAuth + PKCE)
1. Use **AppAuth-Android** (`net.openid:appauth`) with Authorization Code + PKCE (`S256`).
2. Implement a custom `BrowserMatcher` that rejects `com.android.chrome` (and Chrome variants) and prioritizes `com.opera.browser` / other installed non-Chrome browsers supporting Custom Tabs or standard `ACTION_VIEW` browser intents.
3. Handle the redirect in `RedirectUriReceiverActivity` via the matching `intent-filter` scheme.
4. Persist AppAuth `AuthState` (`access_token`, `refresh_token`, expiration, user email) inside `EncryptedSharedPreferences` backed by Android Keystore.
5. Before every upload batch, invoke `authState.performActionWithFreshTokens(authService)` so tokens refresh silently beyond the 1-hour access-token lifetime. If the refresh token itself expires (e.g., 7-day limit while the Cloud Console app is in *Testing* status), pause the sync queue cleanly and prompt re-authentication via Opera without losing completed progress.

---

## 3. Architecture & Modules

Single-module Android app (`app/`) organized cleanly by layer:

```text
app/src/main/java/com/m3n54/photosync/
├── auth/           # AppAuth manager, non-Chrome BrowserMatcher, EncryptedAuthStore
├── data/
│   ├── local/      # Room database, SyncItemDao, FolderAlbumDao, entities
│   ├── media/      # MediaStoreRepository, MediaItem model, Scoped Storage delete helper
│   └── remote/     # PhotosApiClient (OkHttp), UploadStreamRequestBody, DTOs
├── domain/         # SyncEngine, AlbumResolver, DuplicateChecker, RetryPolicy
├── service/        # BackupForegroundService (progress notification & wake/network safety)
└── ui/
    ├── gallery/    # Date-grouped grid, folder filter chips, selection, backup/free-up actions
    ├── viewer/     # Full-screen photo zoom viewer + Media3 ExoPlayer video player
    ├── settings/   # Account status, monitored folders, reset history, Option B placeholder
    └── theme/      # Material 3 dark/light theming
```

---

## 4. Data Model & Local Persistence (Room)

### `synced_items` Table
- `mediaStoreId: Long` (Primary Key)
- `fingerprint: String` (`"${displayName}_${size}_${dateModified}"`)
- `bucketName: String` (e.g. `Camera`, `WhatsApp Images`)
- `mimeType: String`
- `sizeBytes: Long`
- `status: SyncStatus` (`PENDING`, `UPLOADING`, `SYNCED`, `FAILED`, `LOCAL_DELETED`)
- `googleMediaItemId: String?`
- `googleAlbumId: String?`
- `errorMessage: String?`
- `updatedAt: Long`

### `folder_album_map` Table
- `bucketName: String` (Primary Key)
- `googleAlbumId: String`
- `albumTitle: String`
- `createdAt: Long`

### Duplicate Detection Rule
When `MediaStoreRepository` scans local media, each item is matched against `synced_items` by `mediaStoreId` (and fallback `fingerprint`). Items already in `SYNCED` status are marked *Tersimpan* and skipped automatically unless the user explicitly resets sync history.

---

## 5. Core Feature Flows

### 5.1 Gallery & Full-Screen Preview
- **Gallery Grid:** Loads photos and videos via `MediaStore` sorted by `DATE_TAKEN` / `DATE_MODIFIED` descending, grouped into date headers, with folder filter chips (`All`, `Camera`, `WhatsApp Images`, etc.). Thumbnails load via **Coil** (`coil-compose` + `coil-video`).
- **Status Badges:** Each tile clearly indicates whether it is unsynced, currently uploading, synced, or failed.
- **Full-Screen Viewer:** Tapping a tile opens a full-screen pager supporting pinch-to-zoom for images and **AndroidX Media3 (`ExoPlayer`)** for video playback with play/pause/seek controls, showing backup status and single-item actions (Backup / Delete local copy).

### 5.2 Streaming Upload & Foreground Service
1. Tapping **Backup Sekarang** queues selected items (or all pending items in monitored folders) and starts `BackupForegroundService` (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`) with a live notification showing `X / N` items and byte progress.
2. Each file is streamed directly from `ContentResolver.openInputStream(contentUri)` using a custom OkHttp `RequestBody` (constant low memory footprint even for multi-gigabyte videos).
3. Uploads target `https://photoslibrary.googleapis.com/v1/uploads` using `X-Goog-Upload-Protocol: resumable` (start session -> upload chunks -> obtain `uploadToken`), with exponential backoff retries for transient failures (`429`, `5xx`, socket timeouts).

### 5.3 Per-Folder Album Grouping & `batchCreate`
1. Group successfully uploaded `(item, uploadToken)` pairs by `bucketName`.
2. For each `bucketName`:
   - Look up `googleAlbumId` in `folder_album_map`.
   - If absent locally, query `GET https://photoslibrary.googleapis.com/v1/albums` (with pagination) to see if an app-created album with matching `title` already exists.
   - If not found, create it via `POST https://photoslibrary.googleapis.com/v1/albums` and cache the `albumId` in `folder_album_map`.
3. Split items per album into chunks of **at most 50 items** (Google Photos API limit) and call `POST https://photoslibrary.googleapis.com/v1/mediaItems:batchCreate` with `albumId`.
4. Parse `newMediaItemResults` per index: mark `SYNCED` (saving `googleMediaItemId`) on success, or `FAILED` (saving `errorMessage`) without aborting other items.

### 5.4 "Free up space" (Safe Local Deletion)
1. Query `synced_items` where `status == SYNCED` and confirm the `contentUri` still exists in `MediaStore`.
2. Present a confirmation sheet showing the count of eligible files and total storage (MB/GB) to be freed, optionally filtered by folder.
3. On Android 11+ (API 30+), build a `PendingIntent` using `MediaStore.createDeleteRequest(contentResolver, uris)` and launch it via `ActivityResultLauncher` so Android shows the native system deletion confirmation dialog. (On API 29 and below, delete via `ContentResolver.delete` after in-app confirmation).
4. Mark successfully deleted rows as `LOCAL_DELETED` in `synced_items`.

---

## 6. Permissions & Error Handling

### Android Permissions
- **Android 13+ (API 33+):** `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `POST_NOTIFICATIONS`
- **Android 10–12 (API 29–32):** `READ_EXTERNAL_STORAGE`
- **Network & Foreground Service:** `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`

### Error Handling Rules
- Transient network/rate-limit errors (`429`, `500–504`, `IOException`): up to 3 retries with exponential backoff; individual failure marks item `FAILED` while continuing the queue.
- Authentication errors (`401`): trigger silent token refresh once; if refresh fails, pause queue, notify user, and offer one-tap Opera re-login.
- Permission denial: explain why media/notification permission is needed with a deep-link button to App Settings.

---

## 7. Testing & Verification Plan

1. **JVM Unit Tests:**
   - `DuplicateChecker` fingerprint matching & skip behavior.
   - `SyncEngine` per-album batch chunking (<= 50 items per `batchCreate`).
   - `RetryPolicy` & API error response parsing (`newMediaItemResults` partial failures).
   - Non-Chrome `BrowserMatcher` logic (rejects `com.android.chrome`, prefers `com.opera.browser`).
2. **Database / DAO Tests:**
   - Room CRUD operations for `synced_items` and `folder_album_map`.
3. **On-Device Manual Verification:**
   - Confirm OAuth opens Opera (never Chrome) and persists session across app restarts without adding an Android system account.
   - Confirm photo + large video upload lands in the matching folder-named album in Google Photos.
   - Confirm "Free up space" only targets `SYNCED` items and triggers the Android deletion confirmation dialog.
