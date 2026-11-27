# Personal Photos Sync (Android)

Aplikasi galeri & backup Android mandiri (Kotlin + Jetpack Compose) untuk perangkat Android yang dibatasi **Family Link**, sehingga pengguna dapat masuk ke akun Google pribadi (mis. penyimpanan 5 TB) melalui **Opera / browser non-Chrome** tanpa menambahkan akun Google ke sistem `AccountManager` Android.

## Fitur Utama

- **OAuth PKCE Non-Chrome (`AppAuth` + `EncryptedSharedPreferences`)**
  - Menolak `com.android.chrome` (dan varian Chrome Beta/Dev/Canary) lewat `NonChromeBrowserMatcher` dan memprioritaskan Opera (`com.opera.browser`, `com.opera.touch`, `com.opera.gx`, `com.opera.mini.native`).
  - Token & status sesi (`AuthState`) disimpan terenkripsi menggunakan Android Keystore (`EncryptedSharedPreferences`).
- **Galeri Lokal & Preview Layar Penuh**
  - Membaca foto dan video dari `MediaStore` dengan pengelompokan tanggal, filter chip per folder (`bucket`), serta badge status (`PENDING`, `UPLOADING`, `SYNCED`, `FAILED`, `LOCAL_DELETED`).
  - Viewer layar penuh mendukung pinch-to-zoom untuk gambar dan `Media3 ExoPlayer` untuk pemutaran video.
- **Resumable Streaming Upload & Album Otomatis**
  - Mengunggah media secara streaming dari `ContentResolver.openInputStream` (`ContentUriRequestBody`) ke `https://photoslibrary.googleapis.com/v1/uploads`.
  - Mengelompokkan item per nama folder lokal menjadi album Google Photos (`AlbumResolver` + `folder_album_map` di Room) dan mengirim `mediaItems:batchCreate` maksimal **50 item per request**.
  - Menghindari duplikasi upload menggunakan `DuplicateChecker` (`mediaStoreId` dan `fingerprint`).
- **Auto-Backup Terjadwal (WorkManager, Opsi B) & Monitored Folders**
  - Pengaturan auto-backup berkala (6/12/24 jam) dengan opsi **Hanya via Wi-Fi**, **Hanya saat mengisi daya**, serta pemilih **Folder yang Dipantau** (`Semua Folder` atau folder tertentu).
- **Free Up Space Aman**
  - Hanya menghapus file lokal berstatus `SYNCED` melalui dialog konfirmasi sistem `MediaStore.createDeleteRequest` (Android 11+ / API 30+) atau `ContentResolver.delete` (API 29 ke bawah), lalu menandai status `LOCAL_DELETED`.

## Persiapan Google Cloud Console (Wajib Sebelum Build APK)

1. Buat project di Google Cloud Console dan aktifkan **Photos Library API**.
2. Konfigurasi **OAuth consent screen** dengan scope:
   - `https://www.googleapis.com/auth/photoslibrary.appendonly`
   - `https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata`
   - `openid`, `email`, `profile`
3. Buat **OAuth 2.0 Client ID** bertipe **Android**:
   - **Package name:** `com.m3n54.photosync`
   - **SHA-1 certificate fingerprint:** ambil dari keystore debug/release Anda (`./gradlew signingReport` atau `keytool -list -v`).
   - Aktifkan **Custom URI scheme** di pengaturan lanjutan Android OAuth Client.
4. Salin `local.properties.example` menjadi `local.properties` dan isi path SDK + Client ID Anda:

```properties
sdk.dir=C:\\Users\\YourUser\\AppData\\Local\\Android\\Sdk
GOOGLE_CLIENT_ID=YOUR_CLIENT_ID_PREFIX.apps.googleusercontent.com
```

> **Catatan penting:** `app/build.gradle.kts` menyuntikkan `appAuthRedirectScheme` (`com.googleusercontent.apps.<CLIENT_ID_PREFIX>`) ke `AndroidManifest.xml` **pada saat build**. Pastikan `GOOGLE_CLIENT_ID` sudah diisi di `local.properties` sebelum mem-build APK agar redirect OAuth dari Opera dapat ditangkap kembali oleh aplikasi.

## Build & Pengujian

```powershell
# Jalankan seluruh unit test
.\gradlew.bat :app:testDebugUnitTest --console=plain

# Build APK debug
.\gradlew.bat :app:assembleDebug --console=plain
```

Output APK debug berada di `app/build/outputs/apk/debug/app-debug.apk`.
