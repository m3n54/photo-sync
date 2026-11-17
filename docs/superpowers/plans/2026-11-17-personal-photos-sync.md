# Personal Photos Sync (Android) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the standalone **Personal Photos Sync** Android APK (Kotlin + Jetpack Compose) so a Family Link–supervised Android device can browse local photos/videos like Google Photos, authenticate a separate 5 TB Google account via Opera (excluding Chrome), upload media into folder-matched Google Photos albums, and safely free up local space.

**Architecture:** Single-module Android app (`app/`) following clean separation across `auth/`, `data/local/` (Room), `data/media/` (MediaStore + Scoped Storage delete), `data/remote/` (OkHttp streaming resumable upload + Photos Library API), `domain/` (duplicate checking, album resolution, chunked sync engine), `service/` (`BackupForegroundService`), and `ui/` (Jetpack Compose Material 3 gallery, full-screen Media3/zoom viewer, settings).

**Tech Stack:** Kotlin 2.0.21, Android Gradle Plugin 8.7.3, Jetpack Compose (BOM 2024.10.01), Material 3, AppAuth-Android 0.11.1, AndroidX Security Crypto 1.1.0-alpha06, Room 2.6.1 (KSP), OkHttp 4.12.0, Kotlinx Serialization 1.7.3, Coil 2.7.0, AndroidX Media3 ExoPlayer 1.4.1, JUnit4 + MockWebServer + Coroutines Test.

**Spec:** `docs/superpowers/specs/2026-11-17-personal-photos-sync-design.md`

## Global Constraints

- Target directory: `C:\Menza\photo-sync`, package ID: `com.m3n54.photosync`, `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, Java/Kotlin JVM target `17`.
- Never add any account to Android `AccountManager`; store `AuthState` solely in `EncryptedSharedPreferences`.
- Never open `com.android.chrome` (or Chrome Beta/Dev/Canary) during OAuth; prioritize Opera (`com.opera.browser` and variants) or other non-Chrome browsers.
- Scopes: `https://www.googleapis.com/auth/photoslibrary.appendonly`, `https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata`, `openid`, `email`, `profile`.
- Never commit secrets, personal `GOOGLE_CLIENT_ID`, or keystores to Git; inject `GOOGLE_CLIENT_ID` via `local.properties` / `BuildConfig` and optional Settings override.
- Google Photos `mediaItems:batchCreate` hard limit is **50 items per request**.
- Local deletion ("Free up space") must only target items with `SyncStatus.SYNCED` and use `MediaStore.createDeleteRequest` on API 30+ (`ContentResolver.delete` on API 29 and below).

---

### Task 1: Project Scaffolding, Gradle Configuration & Android Manifest

**Files:**
- Create: `C:\Menza\photo-sync\.gitignore`
- Create: `C:\Menza\photo-sync\gradle.properties`
- Create: `C:\Menza\photo-sync\settings.gradle.kts`
- Create: `C:\Menza\photo-sync\build.gradle.kts`
- Create: `C:\Menza\photo-sync\gradle\libs.versions.toml`
- Create: `C:\Menza\photo-sync\local.properties.example`
- Create: `C:\Menza\photo-sync\app\build.gradle.kts`
- Create: `C:\Menza\photo-sync\app\src\main\AndroidManifest.xml`
- Create: `C:\Menza\photo-sync\app\src\main\res\values\strings.xml`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\PhotoSyncApp.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\BuildConfigTest.kt`

**Interfaces:**
- Produces: Gradle project `:app` with `BuildConfig.GOOGLE_CLIENT_ID`, `BuildConfig.OAUTH_REDIRECT_SCHEME`, `PhotoSyncApp` application class, and manifest permissions/redirect placeholder.

- [ ] **Step 1: Create `.gitignore`, `gradle.properties`, `local.properties.example`, `settings.gradle.kts`, and root `build.gradle.kts`**

`.gitignore`:
```gitignore
*.iml
.gradle/
/local.properties
/.idea/
.DS_Store
/build/
/app/build/
/captures/
*.jks
*.keystore
```

`gradle.properties`:
```properties
org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
android.useAndroidX=true
kotlin.code.style=official
android.nonTransitiveRClass=true
```

`local.properties.example`:
```properties
# Copy to local.properties and fill in your local paths and Google Android OAuth Client ID
sdk.dir=C:\\Users\\YourUser\\AppData\\Local\\Android\\Sdk
GOOGLE_CLIENT_ID=YOUR_CLIENT_ID_PREFIX.apps.googleusercontent.com
```

`settings.gradle.kts`:
```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "photo-sync"
include(":app")
```

`build.gradle.kts`:
```kotlin
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}
```

- [ ] **Step 2: Create `gradle/libs.versions.toml` and `app/build.gradle.kts`**

`gradle/libs.versions.toml`:
```toml
[versions]
agp = "8.7.3"
kotlin = "2.0.21"
ksp = "2.0.21-1.0.27"
composeBom = "2024.10.01"
coreKtx = "1.13.1"
lifecycle = "2.8.7"
activityCompose = "1.9.3"
navigationCompose = "2.8.3"
appauth = "0.11.1"
securityCrypto = "1.1.0-alpha06"
room = "2.6.1"
okhttp = "4.12.0"
serializationJson = "1.7.3"
coil = "2.7.0"
media3 = "1.4.1"
coroutines = "1.9.0"
junit = "4.13.2"
androidxTestCore = "1.6.1"
androidxJunit = "1.2.1"
robolectric = "4.13"

[libraries]
androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
androidx-lifecycle-runtime-ktx = { group = "androidx.lifecycle", name = "lifecycle-runtime-ktx", version.ref = "lifecycle" }
androidx-lifecycle-viewmodel-compose = { group = "androidx.lifecycle", name = "lifecycle-viewmodel-compose", version.ref = "lifecycle" }
androidx-activity-compose = { group = "androidx.activity", name = "activity-compose", version.ref = "activityCompose" }
androidx-navigation-compose = { group = "androidx.navigation", name = "navigation-compose", version.ref = "navigationCompose" }
androidx-compose-bom = { group = "androidx.compose", name = "compose-bom", version.ref = "composeBom" }
androidx-ui = { group = "androidx.compose.ui", name = "ui" }
androidx-ui-graphics = { group = "androidx.compose.ui", name = "ui-graphics" }
androidx-ui-tooling-preview = { group = "androidx.compose.ui", name = "ui-tooling-preview" }
androidx-material3 = { group = "androidx.compose.material3", name = "material3" }
androidx-material-icons-extended = { group = "androidx.compose.material", name = "material-icons-extended" }
appauth = { group = "net.openid", name = "appauth", version.ref = "appauth" }
androidx-security-crypto = { group = "androidx.security", name = "security-crypto", version.ref = "securityCrypto" }
room-runtime = { group = "androidx.room", name = "room-runtime", version.ref = "room" }
room-ktx = { group = "androidx.room", name = "room-ktx", version.ref = "room" }
room-compiler = { group = "androidx.room", name = "room-compiler", version.ref = "room" }
room-testing = { group = "androidx.room", name = "room-testing", version.ref = "room" }
okhttp = { group = "com.squareup.okhttp3", name = "okhttp", version.ref = "okhttp" }
okhttp-mockwebserver = { group = "com.squareup.okhttp3", name = "mockwebserver", version.ref = "okhttp" }
kotlinx-serialization-json = { group = "org.jetbrains.kotlinx", name = "kotlinx-serialization-json", version.ref = "serializationJson" }
coil-compose = { group = "io.coil-kt", name = "coil-compose", version.ref = "coil" }
coil-video = { group = "io.coil-kt", name = "coil-video", version.ref = "coil" }
media3-exoplayer = { group = "androidx.media3", name = "media3-exoplayer", version.ref = "media3" }
media3-ui = { group = "androidx.media3", name = "media3-ui", version.ref = "media3" }
kotlinx-coroutines-android = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-android", version.ref = "coroutines" }
kotlinx-coroutines-test = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-test", version.ref = "coroutines" }
junit = { group = "junit", name = "junit", version.ref = "junit" }
androidx-test-core = { group = "androidx.test", name = "core-ktx", version.ref = "androidxTestCore" }
androidx-junit = { group = "androidx.test.ext", name = "junit", version.ref = "androidxJunit" }
robolectric = { group = "org.robolectric", name = "robolectric", version.ref = "robolectric" }

[plugins]
android-application = { id = "com.android.application", version.ref = "agp" }
kotlin-android = { id = "org.jetbrains.kotlin.android", version.ref = "kotlin" }
kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
kotlin-serialization = { id = "org.jetbrains.kotlin.plugin.serialization", version.ref = "kotlin" }
ksp = { id = "com.google.devtools.ksp", version.ref = "ksp" }
```

`app/build.gradle.kts`:
```kotlin
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

val googleClientId = localProps.getProperty("GOOGLE_CLIENT_ID", "")
val clientIdPrefix = googleClientId.substringBefore(".apps.googleusercontent.com", "")
val oauthRedirectScheme = if (clientIdPrefix.isNotBlank()) {
    "com.googleusercontent.apps.$clientIdPrefix"
} else {
    "com.m3n54.photosync"
}

android {
    namespace = "com.m3n54.photosync"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.m3n54.photosync"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appAuthRedirectScheme"] = oauthRedirectScheme

        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$googleClientId\"")
        buildConfigField("String", "OAUTH_REDIRECT_SCHEME", "\"$oauthRedirectScheme\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.appauth)
    implementation(libs.androidx.security.crypto)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
}
```

- [ ] **Step 3: Create `AndroidManifest.xml`, `strings.xml`, and `PhotoSyncApp.kt`**

`app/src/main/res/values/strings.xml`:
```xml
<resources>
    <string name="app_name">Personal Photos Sync</string>
</resources>
```

`app/src/main/AndroidManifest.xml`:
```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission
        android:name="android.permission.READ_EXTERNAL_STORAGE"
        android:maxSdkVersion="32" />

    <queries>
        <package android:name="com.opera.browser" />
        <package android:name="com.opera.mini.native" />
        <package android:name="com.opera.touch" />
        <package android:name="com.opera.gx" />
        <intent>
            <action android:name="android.intent.action.VIEW" />
            <category android:name="android.intent.category.BROWSABLE" />
            <data android:scheme="https" />
        </intent>
    </queries>

    <application
        android:name=".PhotoSyncApp"
        android:allowBackup="false"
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
                <data
                    android:scheme="${appAuthRedirectScheme}"
                    android:path="/oauth2redirect" />
            </intent-filter>
        </activity>

        <service
            android:name=".service.BackupForegroundService"
            android:exported="false"
            android:foregroundServiceType="dataSync" />
    </application>
</manifest>
```

`app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt`:
```kotlin
package com.m3n54.photosync

import android.app.Application

class PhotoSyncApp : Application()
```

- [ ] **Step 4: Write `BuildConfigTest.kt` and verify compilation & test pass**

`app/src/test/java/com/m3n54/photosync/BuildConfigTest.kt`:
```kotlin
package com.m3n54.photosync

import org.junit.Assert.assertTrue
import org.junit.Test

class BuildConfigTest {
    @Test
    fun oauthRedirectSchemeIsNotEmpty() {
        assertTrue(BuildConfig.OAUTH_REDIRECT_SCHEME.isNotBlank())
    }
}
```

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.BuildConfigTest"`
Expected: `PASS` (after Android SDK / Gradle wrapper initialization).

- [ ] **Step 5: Commit scaffolding**

```bash
git add .gitignore gradle.properties settings.gradle.kts build.gradle.kts gradle/libs.versions.toml local.properties.example app/build.gradle.kts app/src/main/AndroidManifest.xml app/src/main/res/values/strings.xml app/src/main/java/com/m3n54/photosync/PhotoSyncApp.kt app/src/test/java/com/m3n54/photosync/BuildConfigTest.kt
git commit -m "chore: scaffold Android Kotlin Compose project with AppAuth and Room config"
```

---

### Task 2: Non-Chrome BrowserMatcher, Encrypted Auth Store & GoogleAuthManager

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\auth\NonChromeBrowserMatcher.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\auth\EncryptedAuthStore.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\auth\GoogleAuthManager.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\auth\NonChromeBrowserMatcherTest.kt`

**Interfaces:**
- Consumes: `BuildConfig.GOOGLE_CLIENT_ID`, `BuildConfig.OAUTH_REDIRECT_SCHEME`, `net.openid.appauth.*`, `EncryptedSharedPreferences`.
- Produces:
  - `NonChromeBrowserMatcher : BrowserMatcher` with `matches(descriptor: BrowserDescriptor): Boolean` and `isPreferredOpera(packageName: String): Boolean`
  - `EncryptedAuthStore(context)` with `saveAuthState(AuthState)`, `loadAuthState(): AuthState?`, `saveUserEmail(String?)`, `loadUserEmail(): String?`, `saveCustomClientId(String?)`, `loadCustomClientId(): String?`, `clearAuth()`
  - `GoogleAuthManager(context, authStore)` with `createAuthIntent(): Intent`, `handleAuthResponse(data: Intent): Result<String?>`, `suspend fun withFreshAccessToken(block: suspend (String) -> T): T`, `isSignedIn(): Boolean`, `signOut()`
  - `class AuthExpiredException(message: String) : Exception(message)`

- [ ] **Step 1: Write the failing test `NonChromeBrowserMatcherTest.kt`**

```kotlin
package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NonChromeBrowserMatcherTest {

    private val matcher = NonChromeBrowserMatcher()

    private fun descriptor(pkg: String, customTab: Boolean = true): BrowserDescriptor {
        return BrowserDescriptor(pkg, emptySet(), "1.0", customTab)
    }

    @Test
    fun rejectsAllChromePackages() {
        assertFalse(matcher.matches(descriptor("com.android.chrome")))
        assertFalse(matcher.matches(descriptor("com.chrome.beta")))
        assertFalse(matcher.matches(descriptor("com.chrome.dev")))
        assertFalse(matcher.matches(descriptor("com.chrome.canary")))
    }

    @Test
    fun acceptsOperaAndOtherBrowsers() {
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = true)))
        assertTrue(matcher.matches(descriptor("com.opera.browser", customTab = false)))
        assertTrue(matcher.matches(descriptor("org.mozilla.firefox", customTab = true)))
    }

    @Test
    fun identifiesPreferredOperaPackages() {
        assertTrue(matcher.isPreferredOpera("com.opera.browser"))
        assertTrue(matcher.isPreferredOpera("com.opera.mini.native"))
        assertFalse(matcher.isPreferredOpera("org.mozilla.firefox"))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.auth.NonChromeBrowserMatcherTest"`
Expected: FAIL (`Unresolved reference: NonChromeBrowserMatcher`).

- [ ] **Step 3: Implement `NonChromeBrowserMatcher.kt`, `EncryptedAuthStore.kt`, and `GoogleAuthManager.kt`**

`NonChromeBrowserMatcher.kt`:
```kotlin
package com.m3n54.photosync.auth

import net.openid.appauth.browser.BrowserDescriptor
import net.openid.appauth.browser.BrowserMatcher

class NonChromeBrowserMatcher : BrowserMatcher {

    override fun matches(descriptor: BrowserDescriptor): Boolean {
        return descriptor.packageName !in CHROME_PACKAGES
    }

    fun isPreferredOpera(packageName: String): Boolean {
        return packageName in OPERA_PACKAGES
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
    }
}
```

`EncryptedAuthStore.kt`:
```kotlin
package com.m3n54.photosync.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthState

class EncryptedAuthStore(context: Context) {

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun saveAuthState(state: AuthState) {
        prefs.edit().putString(KEY_AUTH_STATE, state.jsonSerializeString()).apply()
    }

    fun loadAuthState(): AuthState? {
        val raw = prefs.getString(KEY_AUTH_STATE, null) ?: return null
        return runCatching { AuthState.jsonDeserialize(raw) }.getOrNull()
    }

    fun saveUserEmail(email: String?) {
        prefs.edit().putString(KEY_USER_EMAIL, email).apply()
    }

    fun loadUserEmail(): String? = prefs.getString(KEY_USER_EMAIL, null)

    fun saveCustomClientId(clientId: String?) {
        val trimmed = clientId?.trim().orEmpty()
        prefs.edit().apply {
            if (trimmed.isEmpty()) remove(KEY_CUSTOM_CLIENT_ID)
            else putString(KEY_CUSTOM_CLIENT_ID, trimmed)
        }.apply()
    }

    fun loadCustomClientId(): String? = prefs.getString(KEY_CUSTOM_CLIENT_ID, null)

    fun clearAuth() {
        prefs.edit()
            .remove(KEY_AUTH_STATE)
            .remove(KEY_USER_EMAIL)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "photo_sync_auth_encrypted"
        const val KEY_AUTH_STATE = "auth_state_json"
        const val KEY_USER_EMAIL = "user_email"
        const val KEY_CUSTOM_CLIENT_ID = "custom_client_id"
    }
}
```

`GoogleAuthManager.kt`:
```kotlin
package com.m3n54.photosync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.m3n54.photosync.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.browser.BrowserSelector
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class AuthExpiredException(message: String) : Exception(message)

class GoogleAuthManager(
    private val context: Context,
    private val authStore: EncryptedAuthStore
) {
    private val matcher = NonChromeBrowserMatcher()

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
        Uri.parse("https://oauth2.googleapis.com/token")
    )

    private val authService: AuthorizationService by lazy {
        val config = AppAuthConfiguration.Builder()
            .setBrowserMatcher(matcher)
            .build()
        AuthorizationService(context.applicationContext, config)
    }

    fun resolveClientId(): String {
        return authStore.loadCustomClientId()?.takeIf { it.isNotBlank() }
            ?: BuildConfig.GOOGLE_CLIENT_ID
    }

    fun resolveRedirectUri(clientId: String = resolveClientId()): Uri {
        val prefix = clientId.substringBefore(".apps.googleusercontent.com", "")
        val scheme = if (prefix.isNotBlank()) "com.googleusercontent.apps.$prefix"
        else BuildConfig.OAUTH_REDIRECT_SCHEME
        return Uri.parse("$scheme:/oauth2redirect")
    }

    fun createAuthIntent(): Intent {
        val clientId = resolveClientId()
        require(clientId.isNotBlank()) {
            "Google Android OAuth Client ID belum diisi."
        }
        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            resolveRedirectUri(clientId)
        )
            .setScopes(SCOPES)
            .setPrompt("select_account")
            .build()

        val browsers = BrowserSelector.getAllBrowsers(context)
            .filter { matcher.matches(it) }
        val operaBrowser = browsers.firstOrNull { matcher.isPreferredOpera(it.packageName) }
            ?: browsers.firstOrNull()
        requireNotNull(operaBrowser) {
            "Tidak ditemukan browser selain Chrome (install Opera terlebih dahulu)."
        }

        val customTabsIntent = authService.createCustomTabsIntentBuilder(request.toUri())
            .build()
        customTabsIntent.intent.setPackage(operaBrowser.packageName)
        return authService.getAuthorizationRequestIntent(request, customTabsIntent)
    }

    suspend fun handleAuthResponse(intent: Intent): Result<String?> = runCatching {
        val resp = AuthorizationResponse.fromIntent(intent)
        val ex = AuthorizationException.fromIntent(intent)
        if (ex != null) throw ex
        requireNotNull(resp) { "Authorization response kosong." }

        val state = AuthState(resp, null)
        val tokenResponse = suspendCancellableCoroutine { cont ->
            authService.performTokenRequest(resp.createTokenExchangeRequest()) { tokenResp, tokenEx ->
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

        val email = extractEmailFromIdToken(tokenResponse.idToken)
        authStore.saveAuthState(state)
        authStore.saveUserEmail(email)
        email
    }

    suspend fun <T> withFreshAccessToken(block: suspend (String) -> T): T {
        val state = authStore.loadAuthState()
            ?: throw AuthExpiredException("Belum login ke akun Google pribadi.")

        val accessToken = suspendCancellableCoroutine<String> { cont ->
            state.performActionWithFreshTokens(authService) { token, _, ex ->
                if (ex != null || token.isNullOrBlank()) {
                    cont.resumeWithException(
                        AuthExpiredException(ex?.errorDescription ?: "Sesi login kedaluwarsa, silakan login ulang via Opera.")
                    )
                } else {
                    authStore.saveAuthState(state)
                    cont.resume(token)
                }
            }
        }
        return block(accessToken)
    }

    fun isSignedIn(): Boolean = authStore.loadAuthState()?.isAuthorized == true

    fun currentEmail(): String? = authStore.loadUserEmail()

    fun signOut() {
        authStore.clearAuth()
    }

    private fun extractEmailFromIdToken(idToken: String?): String? {
        val payloadPart = idToken?.split(".")?.getOrNull(1) ?: return null
        return runCatching {
            val decoded = String(Base64.decode(payloadPart, Base64.URL_SAFE or Base64.NO_WRAP))
            JSONObject(decoded).optString("email").takeIf { it.isNotBlank() }
        }.getOrNull()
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

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.auth.NonChromeBrowserMatcherTest"`
Expected: `PASS`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/auth/ app/src/test/java/com/m3n54/photosync/auth/
git commit -m "feat(auth): add AppAuth PKCE manager with Opera/non-Chrome browser matcher"
```

---

### Task 3: Room Database, Sync Entities, DAOs & DuplicateChecker

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\SyncStatus.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\SyncedItemEntity.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\FolderAlbumEntity.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\SyncItemDao.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\FolderAlbumDao.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\local\SyncDatabase.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\domain\DuplicateChecker.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\domain\DuplicateCheckerTest.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\data\local\SyncDatabaseTest.kt`

**Interfaces:**
- Produces:
  - `enum class SyncStatus { PENDING, UPLOADING, SYNCED, FAILED, LOCAL_DELETED }`
  - `SyncedItemEntity`, `FolderAlbumEntity`, `SyncItemDao`, `FolderAlbumDao`, `SyncDatabase.getInstance(context)`
  - `DuplicateChecker.isAlreadySynced(mediaStoreId, fingerprint, syncedById, syncedFingerprints): Boolean`

- [ ] **Step 1: Write failing tests `DuplicateCheckerTest.kt` and `SyncDatabaseTest.kt`**

`DuplicateCheckerTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateCheckerTest {

    private fun entity(id: Long, fp: String, status: SyncStatus) = SyncedItemEntity(
        mediaStoreId = id,
        fingerprint = fp,
        bucketName = "Camera",
        mimeType = "image/jpeg",
        sizeBytes = 1000L,
        status = status,
        googleMediaItemId = "g-$id",
        googleAlbumId = "a-1",
        errorMessage = null,
        updatedAt = 1L
    )

    @Test
    fun detectsSyncedByIdOrFingerprint() {
        val synced = listOf(entity(10L, "IMG_1.jpg_1000_500", SyncStatus.SYNCED))
        val byId = synced.associateBy { it.mediaStoreId }
        val byFp = synced.map { it.fingerprint }.toSet()

        assertTrue(DuplicateChecker.isAlreadySynced(10L, "other", byId, byFp))
        assertTrue(DuplicateChecker.isAlreadySynced(99L, "IMG_1.jpg_1000_500", byId, byFp))
    }

    @Test
    fun failedOrPendingItemsAreNotSkipped() {
        val items = listOf(entity(20L, "VID_2.mp4_2000_600", SyncStatus.FAILED))
        val byId = items.associateBy { it.mediaStoreId }
        val byFp = emptySet<String>()

        assertFalse(DuplicateChecker.isAlreadySynced(20L, "VID_2.mp4_2000_600", byId, byFp))
    }
}
```

`SyncDatabaseTest.kt` (Robolectric):
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncDatabaseTest {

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
    fun insertAndQuerySyncedItemsAndAlbums() = runTest {
        val item = SyncedItemEntity(
            mediaStoreId = 1L,
            fingerprint = "IMG_001.jpg_512_100",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 512L,
            status = SyncStatus.SYNCED,
            googleMediaItemId = "g1",
            googleAlbumId = "alb1",
            errorMessage = null,
            updatedAt = 100L
        )
        db.syncItemDao().upsert(item)
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "alb1", "Camera", 100L))

        val items = db.syncItemDao().observeAll().first()
        val album = db.folderAlbumDao().getByBucket("Camera")

        assertEquals(1, items.size)
        assertEquals(SyncStatus.SYNCED, items.first().status)
        assertEquals("alb1", album?.googleAlbumId)
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.DuplicateCheckerTest" --tests "com.m3n54.photosync.data.local.SyncDatabaseTest"`
Expected: FAIL (`Unresolved reference: SyncStatus`, `SyncedItemEntity`, etc.).

- [ ] **Step 3: Implement Room entities, DAOs, database, and `DuplicateChecker`**

`SyncStatus.kt`:
```kotlin
package com.m3n54.photosync.data.local

enum class SyncStatus {
    PENDING,
    UPLOADING,
    SYNCED,
    FAILED,
    LOCAL_DELETED
}
```

`SyncedItemEntity.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "synced_items")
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
    val updatedAt: Long
)
```

`FolderAlbumEntity.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "folder_album_map")
data class FolderAlbumEntity(
    @PrimaryKey val bucketName: String,
    val googleAlbumId: String,
    val albumTitle: String,
    val createdAt: Long
)
```

`SyncItemDao.kt`:
```kotlin
package com.m3n54.photosync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {
    @Query("SELECT * FROM synced_items")
    fun observeAll(): Flow<List<SyncedItemEntity>>

    @Query("SELECT * FROM synced_items")
    suspend fun getAll(): List<SyncedItemEntity>

    @Query("SELECT * FROM synced_items WHERE status = :status")
    suspend fun getByStatus(status: SyncStatus): List<SyncedItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SyncedItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SyncedItemEntity>)

    @Query("UPDATE synced_items SET status = :status, updatedAt = :updatedAt WHERE mediaStoreId IN (:ids)")
    suspend fun updateStatusForIds(ids: List<Long>, status: SyncStatus, updatedAt: Long)

    @Query("DELETE FROM synced_items")
    suspend fun clearAll()
}
```

`FolderAlbumDao.kt`:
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

    @Query("DELETE FROM folder_album_map")
    suspend fun clearAll()
}
```

`SyncDatabase.kt`:
```kotlin
package com.m3n54.photosync.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

class SyncConverters {
    @TypeConverter
    fun fromStatus(status: SyncStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): SyncStatus = SyncStatus.valueOf(value)
}

@Database(
    entities = [SyncedItemEntity::class, FolderAlbumEntity::class],
    version = 1,
    exportSchema = false
)
@TypeConverters(SyncConverters::class)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncItemDao(): SyncItemDao
    abstract fun folderAlbumDao(): FolderAlbumDao

    companion object {
        @Volatile
        private var INSTANCE: SyncDatabase? = null

        fun getInstance(context: Context): SyncDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncDatabase::class.java,
                    "photo_sync.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
```

`DuplicateChecker.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity

object DuplicateChecker {
    fun isAlreadySynced(
        mediaStoreId: Long,
        fingerprint: String,
        recordsById: Map<Long, SyncedItemEntity>,
        syncedFingerprints: Set<String>
    ): Boolean {
        val byId = recordsById[mediaStoreId]
        if (byId?.status == SyncStatus.SYNCED || byId?.status == SyncStatus.LOCAL_DELETED) {
            return true
        }
        return fingerprint in syncedFingerprints
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.DuplicateCheckerTest" --tests "com.m3n54.photosync.data.local.SyncDatabaseTest"`
Expected: `PASS`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/local/ app/src/main/java/com/m3n54/photosync/domain/DuplicateChecker.kt app/src/test/java/com/m3n54/photosync/domain/DuplicateCheckerTest.kt app/src/test/java/com/m3n54/photosync/data/local/SyncDatabaseTest.kt
git commit -m "feat(data): add Room sync database, album mapping DAO, and duplicate checker"
```

---

### Task 4: MediaStore Repository & Safe Scoped-Storage Delete Helper

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\media\LocalMediaItem.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\media\MediaStoreRepository.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\media\MediaDeleteHelper.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\data\media\LocalMediaItemTest.kt`

**Interfaces:**
- Produces:
  - `LocalMediaItem(mediaStoreId, contentUri, displayName, bucketName, mimeType, sizeBytes, dateTakenMillis, dateModifiedSec, isVideo)` with `fingerprint` property
  - `MediaStoreRepository(contentResolver)` with `suspend fun loadAllMedia(): List<LocalMediaItem>` and `fun extractBuckets(items: List<LocalMediaItem>): List<String>`
  - `MediaDeleteHelper` with `fun createDeleteIntentSender(contentResolver, uris): IntentSender?` (API 30+) and `fun deleteLegacy(contentResolver, uris): Int` (API <= 29)

- [ ] **Step 1: Write failing test `LocalMediaItemTest.kt`**

```kotlin
package com.m3n54.photosync.data.media

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalMediaItemTest {

    @Test
    fun buildsDeterministicFingerprintAndExtractsSortedBuckets() {
        val a = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/external/images/media/1"),
            displayName = "IMG_01.jpg",
            bucketName = "WhatsApp Images",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
        val b = a.copy(mediaStoreId = 2L, bucketName = "Camera")

        assertEquals("IMG_01.jpg_2048_1700000000", a.fingerprint)
        assertEquals(listOf("Camera", "WhatsApp Images"), MediaStoreRepository.extractBuckets(listOf(a, b)))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.media.LocalMediaItemTest"`
Expected: FAIL (`Unresolved reference: LocalMediaItem`).

- [ ] **Step 3: Implement `LocalMediaItem.kt`, `MediaStoreRepository.kt`, and `MediaDeleteHelper.kt`**

`LocalMediaItem.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.net.Uri

data class LocalMediaItem(
    val mediaStoreId: Long,
    val contentUri: Uri,
    val displayName: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMillis: Long,
    val dateModifiedSec: Long,
    val isVideo: Boolean
) {
    val fingerprint: String
        get() = "${displayName}_${sizeBytes}_${dateModifiedSec}"
}
```

`MediaStoreRepository.kt`:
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
        val images = queryCollection(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            isVideo = false,
            defaultMime = "image/jpeg"
        )
        val videos = queryCollection(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            isVideo = true,
            defaultMime = "video/mp4"
        )
        (images + videos).sortedByDescending { it.dateTakenMillis }
    }

    private fun queryCollection(
        collection: Uri,
        isVideo: Boolean,
        defaultMime: String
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
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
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
                        displayName = cursor.getString(nameCol) ?: "media_$id",
                        bucketName = cursor.getString(bucketCol)?.takeIf { it.isNotBlank() } ?: "Other",
                        mimeType = cursor.getString(mimeCol) ?: defaultMime,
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

`MediaDeleteHelper.kt`:
```kotlin
package com.m3n54.photosync.data.media

import android.content.ContentResolver
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi

object MediaDeleteHelper {

    fun requiresSystemDeleteConfirmation(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    fun createDeleteIntentSender(contentResolver: ContentResolver, uris: List<Uri>): IntentSender {
        return MediaStore.createDeleteRequest(contentResolver, uris).intentSender
    }

    fun deleteLegacy(contentResolver: ContentResolver, uris: List<Uri>): Int {
        var deleted = 0
        for (uri in uris) {
            if (runCatching { contentResolver.delete(uri, null, null) }.getOrDefault(0) > 0) {
                deleted++
            }
        }
        return deleted
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.media.LocalMediaItemTest"`
Expected: `PASS`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/media/ app/src/test/java/com/m3n54/photosync/data/media/
git commit -m "feat(media): add MediaStore gallery reader and Scoped Storage delete helper"
```

---

### Task 5: Google Photos API Client (Streaming Resumable Upload, Albums, `batchCreate`, Retry)

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\remote\PhotosApiModels.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\remote\ContentUriRequestBody.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\data\remote\PhotosApiClient.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\domain\RetryPolicy.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\domain\RetryPolicyTest.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\data\remote\PhotosApiClientTest.kt`

**Interfaces:**
- Consumes: `AuthExpiredException` from Task 2.
- Produces:
  - `RetryPolicy(maxAttempts = 3, baseDelayMs = 1000L)` with `suspend fun <T> execute(block: suspend () -> T): T` and `TransientApiException(code: Int, message: String)`
  - `PhotosApiClient(httpClient, contentResolver, baseUrl = "https://photoslibrary.googleapis.com")` with:
    - `suspend fun uploadResumable(accessToken, contentUri, fileName, mimeType, sizeBytes, onProgress): String`
    - `suspend fun listAppAlbums(accessToken): List<RemoteAlbum>`
    - `suspend fun createAlbum(accessToken, title): RemoteAlbum`
    - `suspend fun batchCreateMediaItems(accessToken, albumId, items: List<BatchUploadItem>): List<BatchCreateResultItem>`

- [ ] **Step 1: Write failing tests `RetryPolicyTest.kt` and `PhotosApiClientTest.kt`**

`RetryPolicyTest.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.auth.AuthExpiredException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RetryPolicyTest {

    @Test
    fun retriesTransientErrorsAndSucceeds() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        var attempts = 0
        val result = policy.execute {
            attempts++
            if (attempts < 3) throw TransientApiException(503, "Unavailable")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test(expected = AuthExpiredException::class)
    fun doesNotRetryAuthErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute {
            throw AuthExpiredException("401")
        }
    }
}
```

`PhotosApiClientTest.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhotosApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PhotosApiClient

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        client = PhotosApiClient(
            httpClient = OkHttpClient(),
            contentResolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver,
            baseUrl = server.url("/").toString().trimEnd('/')
        )
    }

    @After
    fun teardown() {
        server.shutdown()
    }

    @Test
    fun createsAlbumAndBatchesMediaItems() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"album-123","title":"Camera"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"newMediaItemResults":[{"uploadToken":"tok-1","status":{"message":"Success"},"mediaItem":{"id":"media-1"}}]}"""
                )
        )

        val album = client.createAlbum("access-tok", "Camera")
        assertEquals("album-123", album.id)

        val results = client.batchCreateMediaItems(
            accessToken = "access-tok",
            albumId = album.id,
            items = listOf(BatchUploadItem("IMG_1.jpg", "tok-1"))
        )
        assertEquals(1, results.size)
        assertEquals("media-1", results.first().mediaItem?.id)
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.RetryPolicyTest" --tests "com.m3n54.photosync.data.remote.PhotosApiClientTest"`
Expected: FAIL (`Unresolved reference: RetryPolicy`, `PhotosApiClient`, etc.).

- [ ] **Step 3: Implement `RetryPolicy.kt`, `PhotosApiModels.kt`, `ContentUriRequestBody.kt`, and `PhotosApiClient.kt`**

`RetryPolicy.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.auth.AuthExpiredException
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
            } catch (ex: AuthExpiredException) {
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

`PhotosApiModels.kt`:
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

data class BatchUploadItem(
    val fileName: String,
    val uploadToken: String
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
    fun isSuccess(): Boolean = (code == null || code == 0) &&
        (message == null || message.equals("Success", ignoreCase = true) || message.equals("OK", ignoreCase = true))
}

@Serializable
data class CreatedMediaItem(
    val id: String
)
```

`ContentUriRequestBody.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink

class ContentUriRequestBody(
    private val contentResolver: ContentResolver,
    private val uri: Uri,
    private val mimeType: String,
    private val sizeBytes: Long,
    private val onProgress: (bytesWritten: Long, totalBytes: Long) -> Unit = { _, _ -> }
) : RequestBody() {

    override fun contentType(): MediaType? = mimeType.toMediaTypeOrNull()

    override fun contentLength(): Long = sizeBytes

    override fun writeTo(sink: BufferedSink) {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka stream file: $uri")
        stream.use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var totalWritten = 0L
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                sink.write(buffer, 0, read)
                totalWritten += read
                onProgress(totalWritten, sizeBytes)
            }
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}
```

`PhotosApiClient.kt`:
```kotlin
package com.m3n54.photosync.data.remote

import android.content.ContentResolver
import android.net.Uri
import com.m3n54.photosync.auth.AuthExpiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class PhotosApiClient(
    private val httpClient: OkHttpClient,
    private val contentResolver: ContentResolver,
    private val baseUrl: String = "https://photoslibrary.googleapis.com"
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun uploadResumable(
        accessToken: String,
        contentUri: Uri,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): String = withContext(Dispatchers.IO) {
        val startRequest = Request.Builder()
            .url("$baseUrl/v1/uploads")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Length", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Content-Type", mimeType)
            .header("X-Goog-Upload-File-Name", fileName)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Raw-Size", sizeBytes.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()

        val uploadUrl = httpClient.newCall(startRequest).execute().use { resp ->
            ensureSuccess(resp, "Start resumable upload")
            resp.header("X-Goog-Upload-URL")
                ?: throw IllegalStateException("Header X-Goog-Upload-URL tidak ditemukan")
        }

        val body = ContentUriRequestBody(
            contentResolver = contentResolver,
            uri = contentUri,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            onProgress = onProgress
        )
        val uploadRequest = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .header("X-Goog-Upload-Offset", "0")
            .post(body)
            .build()

        httpClient.newCall(uploadRequest).execute().use { resp ->
            ensureSuccess(resp, "Upload bytes")
            resp.body?.string()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Upload token kosong")
        }
    }

    suspend fun listAppAlbums(accessToken: String): List<RemoteAlbum> = withContext(Dispatchers.IO) {
        val all = mutableListOf<RemoteAlbum>()
        var pageToken: String? = null

        do {
            val urlBuilder = StringBuilder("$baseUrl/v1/albums?pageSize=50")
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.append("&pageToken=").append(Uri.encode(pageToken))
            }
            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val parsed = httpClient.newCall(request).execute().use { resp ->
                ensureSuccess(resp, "List albums")
                val raw = resp.body?.string().orEmpty()
                json.decodeFromString<ListAlbumsResponse>(raw)
            }
            all.addAll(parsed.albums)
            pageToken = parsed.nextPageToken
        } while (!pageToken.isNullOrBlank())

        all
    }

    suspend fun createAlbum(accessToken: String, title: String): RemoteAlbum = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(CreateAlbumRequest(NewAlbumPayload(title)))
        val request = Request.Builder()
            .url("$baseUrl/v1/albums")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            ensureSuccess(resp, "Create album")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<RemoteAlbum>(raw)
        }
    }

    suspend fun batchCreateMediaItems(
        accessToken: String,
        albumId: String?,
        items: List<BatchUploadItem>
    ): List<BatchCreateResultItem> = withContext(Dispatchers.IO) {
        require(items.size <= 50) { "Maksimal 50 item per batchCreate" }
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

        httpClient.newCall(request).execute().use { resp ->
            ensureSuccess(resp, "batchCreate")
            val raw = resp.body?.string().orEmpty()
            json.decodeFromString<BatchCreateResponse>(raw).newMediaItemResults
        }
    }

    private fun ensureSuccess(resp: Response, operation: String) {
        if (resp.isSuccessful) return
        val code = resp.code
        val errBody = resp.body?.string().orEmpty()
        if (code == 401) throw AuthExpiredException("$operation: HTTP 401 Unauthorized")
        if (code == 429 || code in 500..599) {
            throw com.m3n54.photosync.domain.TransientApiException(code, "$operation: HTTP $code $errBody")
        }
        throw IllegalStateException("$operation gagal (HTTP $code): $errBody")
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.RetryPolicyTest" --tests "com.m3n54.photosync.data.remote.PhotosApiClientTest"`
Expected: `PASS`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/remote/ app/src/main/java/com/m3n54/photosync/domain/RetryPolicy.kt app/src/test/java/com/m3n54/photosync/domain/RetryPolicyTest.kt app/src/test/java/com/m3n54/photosync/data/remote/PhotosApiClientTest.kt
git commit -m "feat(remote): add streaming resumable upload, album API, batchCreate, and retry policy"
```

---

### Task 6: AlbumResolver, SyncEngine & BackupForegroundService

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\domain\AlbumResolver.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\domain\SyncEngine.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\service\BackupForegroundService.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\domain\SyncEngineTest.kt`

**Interfaces:**
- Consumes: `GoogleAuthManager`, `SyncItemDao`, `FolderAlbumDao`, `PhotosApiClient`, `RetryPolicy`, `LocalMediaItem`.
- Produces:
  - `AlbumResolver(folderAlbumDao, apiClient)` with `suspend fun resolveOrCreateAlbumId(accessToken: String, bucketName: String): String`
  - `SyncProgress(isRunning, currentIndex, totalCount, currentFileName, completedCount, failedCount, authRequired)`
  - `SyncEngine(authTokenProvider, syncItemDao, albumResolver, apiClient, retryPolicy)` with `suspend fun syncItems(items: List<LocalMediaItem>, onProgress: (SyncProgress) -> Unit)`
  - `BackupForegroundService` with `BackupProgressBus.progress: StateFlow<SyncProgress>` and `BackupForegroundService.startBackup(context, mediaIds: LongArray)`

- [ ] **Step 1: Write failing test `SyncEngineTest.kt`**

```kotlin
package com.m3n54.photosync.domain

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.remote.PhotosApiClient
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncEngineTest {

    private lateinit var db: SyncDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SyncDatabase::class.java
        ).allowMainThreadQueries().build()
        server = MockWebServer()
        server.start()
    }

    @After
    fun teardown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun chunksBatchCreateByMax50ItemsAndRecordsSyncedStatus() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tempFile = java.io.File(context.cacheDir, "sample.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val items = (1L..52L).map { idx ->
            LocalMediaItem(
                mediaStoreId = idx,
                contentUri = Uri.fromFile(tempFile),
                displayName = "IMG_$idx.jpg",
                bucketName = "Camera",
                mimeType = "image/jpeg",
                sizeBytes = 4L,
                dateTakenMillis = 1700000000000L + idx,
                dateModifiedSec = 1700000000L,
                isVideo = false
            )
        }

        val base = server.url("/").toString().trimEnd('/')
        // 52 resumable uploads (start + finalize each)
        repeat(52) { idx ->
            server.enqueue(MockResponse().setResponseCode(200).addHeader("X-Goog-Upload-URL", "$base/up/$idx"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("tok-$idx"))
        }
        // Album lookup + create
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"albums":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"alb-cam","title":"Camera"}"""))
        // Batch 1 (50 items) + Batch 2 (2 items)
        val batch1Results = (0 until 50).joinToString(",") {
            """{"uploadToken":"tok-$it","status":{"message":"Success"},"mediaItem":{"id":"m-$it"}}"""
        }
        val batch2Results = (50 until 52).joinToString(",") {
            """{"uploadToken":"tok-$it","status":{"message":"Success"},"mediaItem":{"id":"m-$it"}}"""
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"newMediaItemResults":[$batch1Results]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"newMediaItemResults":[$batch2Results]}"""))

        val apiClient = PhotosApiClient(OkHttpClient(), context.contentResolver, base)
        val resolver = AlbumResolver(db.folderAlbumDao(), apiClient)
        val engine = SyncEngine(
            tokenProvider = { block -> block("fake-access-token") },
            syncItemDao = db.syncItemDao(),
            albumResolver = resolver,
            apiClient = apiClient,
            retryPolicy = RetryPolicy(maxAttempts = 1, baseDelayMs = 1L)
        )

        var lastProgress = SyncProgress()
        engine.syncItems(items) { lastProgress = it }

        assertEquals(52, lastProgress.completedCount)
        assertEquals(0, lastProgress.failedCount)
        assertEquals(52, db.syncItemDao().getByStatus(SyncStatus.SYNCED).size)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.SyncEngineTest"`
Expected: FAIL (`Unresolved reference: AlbumResolver`, `SyncEngine`, `SyncProgress`).

- [ ] **Step 3: Implement `AlbumResolver.kt`, `SyncEngine.kt`, and `BackupForegroundService.kt`**

`AlbumResolver.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.data.local.FolderAlbumDao
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.remote.PhotosApiClient

class AlbumResolver(
    private val folderAlbumDao: FolderAlbumDao,
    private val apiClient: PhotosApiClient
) {
    suspend fun resolveOrCreateAlbumId(accessToken: String, bucketName: String): String {
        val cached = folderAlbumDao.getByBucket(bucketName)
        if (cached != null) return cached.googleAlbumId

        val existing = apiClient.listAppAlbums(accessToken)
            .firstOrNull { it.title.equals(bucketName, ignoreCase = false) }
        val target = existing ?: apiClient.createAlbum(accessToken, bucketName)

        folderAlbumDao.upsert(
            FolderAlbumEntity(
                bucketName = bucketName,
                googleAlbumId = target.id,
                albumTitle = target.title ?: bucketName,
                createdAt = System.currentTimeMillis()
            )
        )
        return target.id
    }
}
```

`SyncEngine.kt`:
```kotlin
package com.m3n54.photosync.domain

import com.m3n54.photosync.auth.AuthExpiredException
import com.m3n54.photosync.data.local.SyncItemDao
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.remote.BatchUploadItem
import com.m3n54.photosync.data.remote.PhotosApiClient

data class SyncProgress(
    val isRunning: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentFileName: String = "",
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val authRequired: Boolean = false
)

class SyncEngine(
    private val tokenProvider: suspend (suspend (String) -> Unit) -> Unit,
    private val syncItemDao: SyncItemDao,
    private val albumResolver: AlbumResolver,
    private val apiClient: PhotosApiClient,
    private val retryPolicy: RetryPolicy = RetryPolicy()
) {
    private data class UploadedEntry(val item: LocalMediaItem, val uploadToken: String)

    suspend fun syncItems(
        items: List<LocalMediaItem>,
        onProgress: (SyncProgress) -> Unit
    ) {
        if (items.isEmpty()) return

        var completed = 0
        var failed = 0
        val uploaded = mutableListOf<UploadedEntry>()

        try {
            items.forEachIndexed { index, item ->
                onProgress(
                    SyncProgress(
                        isRunning = true,
                        currentIndex = index + 1,
                        totalCount = items.size,
                        currentFileName = item.displayName,
                        completedCount = completed,
                        failedCount = failed
                    )
                )
                upsertStatus(item, SyncStatus.UPLOADING, null, null, null)

                try {
                    var uploadToken = ""
                    retryPolicy.execute {
                        tokenProvider { token ->
                            uploadToken = apiClient.uploadResumable(
                                accessToken = token,
                                contentUri = item.contentUri,
                                fileName = item.displayName,
                                mimeType = item.mimeType,
                                sizeBytes = item.sizeBytes
                            )
                        }
                    }
                    uploaded.add(UploadedEntry(item, uploadToken))
                } catch (authEx: AuthExpiredException) {
                    upsertStatus(item, SyncStatus.PENDING, null, null, authEx.message)
                    throw authEx
                } catch (err: Exception) {
                    failed++
                    upsertStatus(item, SyncStatus.FAILED, null, null, err.message ?: "Upload gagal")
                }
            }

            val byBucket = uploaded.groupBy { it.item.bucketName }
            for ((bucketName, entries) in byBucket) {
                var albumId = ""
                retryPolicy.execute {
                    tokenProvider { token ->
                        albumId = albumResolver.resolveOrCreateAlbumId(token, bucketName)
                    }
                }

                for (chunk in entries.chunked(50)) {
                    try {
                        var results = emptyList<com.m3n54.photosync.data.remote.BatchCreateResultItem>()
                        retryPolicy.execute {
                            tokenProvider { token ->
                                results = apiClient.batchCreateMediaItems(
                                    accessToken = token,
                                    albumId = albumId,
                                    items = chunk.map { BatchUploadItem(it.item.displayName, it.uploadToken) }
                                )
                            }
                        }

                        chunk.forEachIndexed { idx, entry ->
                            val res = results.getOrNull(idx)
                            val ok = res?.status?.isSuccess() == true
                            if (ok) {
                                completed++
                                upsertStatus(
                                    entry.item,
                                    SyncStatus.SYNCED,
                                    res?.mediaItem?.id,
                                    albumId,
                                    null
                                )
                            } else {
                                failed++
                                upsertStatus(
                                    entry.item,
                                    SyncStatus.FAILED,
                                    null,
                                    albumId,
                                    res?.status?.message ?: "batchCreate ditolak"
                                )
                            }
                        }
                    } catch (authEx: AuthExpiredException) {
                        chunk.forEach { upsertStatus(it.item, SyncStatus.PENDING, null, null, authEx.message) }
                        throw authEx
                    } catch (err: Exception) {
                        chunk.forEach {
                            failed++
                            upsertStatus(it.item, SyncStatus.FAILED, null, albumId, err.message)
                        }
                    }
                }
            }

            onProgress(
                SyncProgress(
                    isRunning = false,
                    currentIndex = items.size,
                    totalCount = items.size,
                    currentFileName = "",
                    completedCount = completed,
                    failedCount = failed,
                    authRequired = false
                )
            )
        } catch (_: AuthExpiredException) {
            onProgress(
                SyncProgress(
                    isRunning = false,
                    currentIndex = completed + failed,
                    totalCount = items.size,
                    currentFileName = "",
                    completedCount = completed,
                    failedCount = failed,
                    authRequired = true
                )
            )
        }
    }

    private suspend fun upsertStatus(
        item: LocalMediaItem,
        status: SyncStatus,
        googleMediaId: String?,
        googleAlbumId: String?,
        error: String?
    ) {
        syncItemDao.upsert(
            SyncedItemEntity(
                mediaStoreId = item.mediaStoreId,
                fingerprint = item.fingerprint,
                bucketName = item.bucketName,
                mimeType = item.mimeType,
                sizeBytes = item.sizeBytes,
                status = status,
                googleMediaItemId = googleMediaId,
                googleAlbumId = googleAlbumId,
                errorMessage = error,
                updatedAt = System.currentTimeMillis()
            )
        )
    }
}
```

`BackupForegroundService.kt`:
```kotlin
package com.m3n54.photosync.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.PhotosApiClient
import com.m3n54.photosync.domain.AlbumResolver
import com.m3n54.photosync.domain.SyncEngine
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object BackupProgressBus {
    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    fun update(value: SyncProgress) {
        _progress.value = value
    }
}

class BackupForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targetIds = intent?.getLongArrayExtra(EXTRA_MEDIA_IDS)?.toSet().orEmpty()
        if (targetIds.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val initialNotification = buildNotification("Menyiapkan backup...", 0, targetIds.size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        scope.launch {
            val db = SyncDatabase.getInstance(applicationContext)
            val authManager = GoogleAuthManager(applicationContext, EncryptedAuthStore(applicationContext))
            val okHttp = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
            val apiClient = PhotosApiClient(okHttp, contentResolver)
            val resolver = AlbumResolver(db.folderAlbumDao(), apiClient)
            val engine = SyncEngine(
                tokenProvider = { block -> authManager.withFreshAccessToken(block) },
                syncItemDao = db.syncItemDao(),
                albumResolver = resolver,
                apiClient = apiClient
            )
            val allMedia = MediaStoreRepository(contentResolver).loadAllMedia()
            val queue = allMedia.filter { it.mediaStoreId in targetIds }

            engine.syncItems(queue) { progress ->
                BackupProgressBus.update(progress)
                val manager = getSystemService(NotificationManager::class.java)
                val text = if (progress.isRunning) {
                    "Mengunggah ${progress.currentIndex}/${progress.totalCount}: ${progress.currentFileName}"
                } else if (progress.authRequired) {
                    "Sesi login kedaluwarsa. Buka app untuk login ulang via Opera."
                } else {
                    "Selesai: ${progress.completedCount} berhasil, ${progress.failedCount} gagal"
                }
                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification(text, progress.currentIndex, progress.totalCount)
                )
            }
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Photo Backup Progress",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, progress: Int, max: Int) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Personal Photos Sync")
            .setContentText(text)
            .setProgress(max, progress, max == 0)
            .setOngoing(progress < max)
            .build()

    companion object {
        private const val CHANNEL_ID = "backup_progress"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_MEDIA_IDS = "extra_media_ids"

        fun startBackup(context: Context, mediaIds: LongArray) {
            val intent = Intent(context, BackupForegroundService::class.java)
                .putExtra(EXTRA_MEDIA_IDS, mediaIds)
            context.startForegroundService(intent)
        }
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.domain.SyncEngineTest"`
Expected: `PASS`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/domain/AlbumResolver.kt app/src/main/java/com/m3n54/photosync/domain/SyncEngine.kt app/src/main/java/com/m3n54/photosync/service/BackupForegroundService.kt app/src/test/java/com/m3n54/photosync/domain/SyncEngineTest.kt
git commit -m "feat(sync): add AlbumResolver, chunked SyncEngine, and BackupForegroundService"
```

---

### Task 7: Jetpack Compose UI (Theme, Gallery, Full-Screen Viewer, Settings, MainActivity)

**Files:**
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\theme\Theme.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\gallery\GalleryViewModel.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\gallery\GalleryScreen.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\viewer\MediaViewerScreen.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\settings\SettingsViewModel.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\ui\settings\SettingsScreen.kt`
- Create: `C:\Menza\photo-sync\app\src\main\java\com\m3n54\photosync\MainActivity.kt`
- Test: `C:\Menza\photo-sync\app\src\test\java\com\m3n54\photosync\ui\gallery\GalleryViewModelTest.kt`

**Interfaces:**
- Consumes: `GoogleAuthManager`, `SyncDatabase`, `MediaStoreRepository`, `MediaDeleteHelper`, `BackupForegroundService`, `BackupProgressBus`, `DuplicateChecker`.
- Produces: Complete end-to-end Android UI (`GalleryScreen`, `MediaViewerScreen`, `SettingsScreen`) and `MainActivity` wiring runtime permissions, Opera OAuth `ActivityResultLauncher`, and `MediaStore.createDeleteRequest` `IntentSenderRequest`.

- [ ] **Step 1: Write failing test `GalleryViewModelTest.kt`**

```kotlin
package com.m3n54.photosync.ui.gallery

import android.net.Uri
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GalleryViewModelTest {

    @Test
    fun mergesMediaItemsWithSyncRecordsAndComputesFreeUpSpaceStats() {
        val item1 = LocalMediaItem(
            mediaStoreId = 1L,
            contentUri = Uri.parse("content://media/1"),
            displayName = "a.jpg",
            bucketName = "Camera",
            mimeType = "image/jpeg",
            sizeBytes = 1024L,
            dateTakenMillis = 1700000000000L,
            dateModifiedSec = 1700000000L,
            isVideo = false
        )
        val item2 = item1.copy(mediaStoreId = 2L, displayName = "b.mp4", bucketName = "WhatsApp", sizeBytes = 2048L, isVideo = true)
        val synced = listOf(
            SyncedItemEntity(1L, item1.fingerprint, "Camera", "image/jpeg", 1024L, SyncStatus.SYNCED, "g1", "a1", null, 1L)
        )

        val merged = GalleryStateMapper.merge(listOf(item1, item2), synced, selectedBucket = "All")
        assertEquals(2, merged.items.size)
        assertEquals(SyncStatus.SYNCED, merged.items[0].status)
        assertEquals(SyncStatus.PENDING, merged.items[1].status)
        assertEquals(1, merged.freeUpEligibleItems.size)
        assertEquals(1024L, merged.freeUpBytes)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.GalleryViewModelTest"`
Expected: FAIL (`Unresolved reference: GalleryStateMapper`).

- [ ] **Step 3: Implement `Theme.kt`, `GalleryViewModel.kt`, `GalleryScreen.kt`, `MediaViewerScreen.kt`, `SettingsViewModel.kt`, `SettingsScreen.kt`, and `MainActivity.kt`**

`Theme.kt`:
```kotlin
package com.m3n54.photosync.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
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

@Composable
fun PhotoSyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkPalette,
        content = content
    )
}
```

`GalleryViewModel.kt`:
```kotlin
package com.m3n54.photosync.ui.gallery

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.DuplicateChecker
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MediaItemWithStatus(
    val media: LocalMediaItem,
    val status: SyncStatus,
    val errorMessage: String? = null
)

data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val buckets: List<String> = listOf("All"),
    val selectedBucket: String = "All",
    val selectedIds: Set<Long> = emptySet(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncProgress: SyncProgress = SyncProgress()
)

object GalleryStateMapper {
    fun merge(
        media: List<LocalMediaItem>,
        records: List<SyncedItemEntity>,
        selectedBucket: String
    ): GalleryUiState {
        val byId = records.associateBy { it.mediaStoreId }
        val syncedFps = records
            .filter { it.status == SyncStatus.SYNCED || it.status == SyncStatus.LOCAL_DELETED }
            .map { it.fingerprint }
            .toSet()

        val allMerged = media.map { item ->
            val record = byId[item.mediaStoreId]
            val status = when {
                DuplicateChecker.isAlreadySynced(item.mediaStoreId, item.fingerprint, byId, syncedFps) -> SyncStatus.SYNCED
                record != null -> record.status
                else -> SyncStatus.PENDING
            }
            MediaItemWithStatus(item, status, record?.errorMessage)
        }

        val filtered = if (selectedBucket == "All") {
            allMerged
        } else {
            allMerged.filter { it.media.bucketName == selectedBucket }
        }

        val freeUpTargets = filtered.filter { it.status == SyncStatus.SYNCED }.map { it.media }
        return GalleryUiState(
            items = filtered,
            buckets = listOf("All") + MediaStoreRepository.extractBuckets(media),
            selectedBucket = selectedBucket,
            freeUpEligibleItems = freeUpTargets,
            freeUpBytes = freeUpTargets.sumOf { it.sizeBytes }
        )
    }
}

class GalleryViewModel(application: Application) : AndroidViewModel(application) {
    private val db = SyncDatabase.getInstance(application)
    private val mediaRepo = MediaStoreRepository(application.contentResolver)

    private val localMedia = MutableStateFlow<List<LocalMediaItem>>(emptyList())
    private val selectedBucket = MutableStateFlow("All")
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())

    val uiState: StateFlow<GalleryUiState> = combine(
        localMedia,
        db.syncItemDao().observeAll(),
        selectedBucket,
        selectedIds,
        BackupProgressBus.progress
    ) { media, records, bucket, selection, progress ->
        GalleryStateMapper.merge(media, records, bucket).copy(
            selectedIds = selection,
            syncProgress = progress
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryUiState())

    fun refreshGallery() {
        viewModelScope.launch {
            localMedia.value = mediaRepo.loadAllMedia()
        }
    }

    fun selectBucket(bucket: String) {
        selectedBucket.value = bucket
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

    fun markLocalDeleted(ids: List<Long>) {
        viewModelScope.launch {
            db.syncItemDao().updateStatusForIds(ids, SyncStatus.LOCAL_DELETED, System.currentTimeMillis())
            refreshGallery()
        }
    }
}
```

`GalleryScreen.kt`:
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(
    uiState: GalleryUiState,
    isSignedIn: Boolean,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onSelectBucket: (String) -> Unit,
    onToggleSelect: (Long) -> Unit,
    onClearSelection: () -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onStartBackup: (List<Long>) -> Unit,
    onFreeUpSpace: (List<LocalMediaItem>) -> Unit,
    onOpenSettings: () -> Unit
) {
    var showFreeUpDialog by remember { mutableStateOf(false) }
    val dateFormat = remember { SimpleDateFormat("dd MMM yyyy", Locale("id", "ID")) }
    val grouped = remember(uiState.items) {
        uiState.items.groupBy { dateFormat.format(Date(it.media.dateTakenMillis)) }
    }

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
                }
                return@Scaffold
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(uiState.buckets) { bucket ->
                    FilterChip(
                        selected = uiState.selectedBucket == bucket,
                        onClick = { onSelectBucket(bucket) },
                        label = { Text(bucket) }
                    )
                }
            }

            if (uiState.syncProgress.isRunning) {
                val p = uiState.syncProgress
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(
                        "Mengunggah ${p.currentIndex}/${p.totalCount}: ${p.currentFileName}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    LinearProgressIndicator(
                        progress = { if (p.totalCount > 0) p.currentIndex.toFloat() / p.totalCount else 0f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                }
            }

            val pendingIds = if (uiState.selectedIds.isNotEmpty()) {
                uiState.selectedIds.toList()
            } else {
                uiState.items.filter { it.status == SyncStatus.PENDING || it.status == SyncStatus.FAILED }
                    .map { it.media.mediaStoreId }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        if (isSignedIn) onStartBackup(pendingIds) else onOpenSettings()
                    },
                    enabled = !uiState.syncProgress.isRunning && (pendingIds.isNotEmpty() || !isSignedIn),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isSignedIn) "Backup (${pendingIds.size})" else "Login Opera Dulu")
                }

                OutlinedButton(
                    onClick = { showFreeUpDialog = true },
                    enabled = uiState.freeUpEligibleItems.isNotEmpty() && !uiState.syncProgress.isRunning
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
                grouped.forEach { (dateLabel, groupItems) ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = dateLabel,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                        )
                    }
                    items(groupItems, key = { it.media.mediaStoreId }) { entry ->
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
    val request = remember(entry.media.contentUri) {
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

`MediaViewerScreen.kt`:
```kotlin
package com.m3n54.photosync.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
    onBack: () -> Unit,
    onBackupSingle: (Long) -> Unit,
    onDeleteSingle: (LocalMediaItem) -> Unit
) {
    val startIndex = items.indexOfFirst { it.media.mediaStoreId == initialMediaId }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { items.size })
    val current = items.getOrNull(pagerState.currentPage)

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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${current.media.bucketName} • ${current.status.name}",
                        color = Color.LightGray
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (current.status != SyncStatus.SYNCED) {
                            Button(onClick = { onBackupSingle(current.media.mediaStoreId) }) {
                                Icon(Icons.Default.CloudUpload, contentDescription = null)
                                Text(" Backup")
                            }
                        } else {
                            OutlinedButton(onClick = { onDeleteSingle(current.media) }) {
                                Icon(Icons.Default.Delete, contentDescription = null)
                                Text(" Hapus Lokal")
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().padding(padding)
        ) { page ->
            val entry = items[page]
            if (entry.media.isVideo) {
                VideoPlayerBox(entry.media.contentUri.toString())
            } else {
                ZoomableImageBox(entry.media)
            }
        }
    }
}

@Composable
private fun ZoomableImageBox(item: LocalMediaItem) {
    var scale by remember(item.mediaStoreId) { mutableFloatStateOf(1f) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.mediaStoreId) {
                detectTransformGestures { _, _, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 4f)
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
                .graphicsLayer(scaleX = scale, scaleY = scale)
        )
    }
}

@Composable
private fun VideoPlayerBox(uriString: String) {
    val context = LocalContext.current
    val player = remember(uriString) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uriString))
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
        modifier = Modifier.fillMaxSize()
    )
}
```

`SettingsViewModel.kt`:
```kotlin
package com.m3n54.photosync.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = "",
    val statusMessage: String? = null
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val authStore = EncryptedAuthStore(application)
    val authManager = GoogleAuthManager(application, authStore)
    private val db = SyncDatabase.getInstance(application)

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            isSignedIn = authManager.isSignedIn(),
            email = authManager.currentEmail(),
            clientId = authManager.resolveClientId()
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    fun refreshAuthState(message: String? = null) {
        _uiState.value = _uiState.value.copy(
            isSignedIn = authManager.isSignedIn(),
            email = authManager.currentEmail(),
            clientId = authManager.resolveClientId(),
            statusMessage = message
        )
    }

    fun updateClientId(value: String) {
        authStore.saveCustomClientId(value)
        refreshAuthState("Client ID tersimpan.")
    }

    fun signOut() {
        authManager.signOut()
        refreshAuthState("Akun terputus dari aplikasi.")
    }

    fun resetSyncHistory() {
        viewModelScope.launch {
            db.syncItemDao().clearAll()
            db.folderAlbumDao().clearAll()
            refreshAuthState("Riwayat sync dan peta album direset.")
        }
    }
}
```

`SettingsScreen.kt`:
```kotlin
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
```

`MainActivity.kt`:
```kotlin
package com.m3n54.photosync

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.ui.gallery.GalleryScreen
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
import com.m3n54.photosync.ui.theme.PhotoSyncTheme
import com.m3n54.photosync.ui.viewer.MediaViewerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            PhotoSyncTheme {
                val navController = rememberNavController()
                val galleryVm: GalleryViewModel = viewModel()
                val settingsVm: SettingsViewModel = viewModel()
                val galleryState by galleryVm.uiState.collectAsState()
                val settingsState by settingsVm.uiState.collectAsState()
                val scope = rememberCoroutineScope()

                var hasMediaPermission by remember { mutableStateOf(checkMediaPermissions()) }
                var pendingDeleteIds by remember { mutableStateOf<List<Long>>(emptyList()) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasMediaPermission = checkMediaPermissions()
                    if (hasMediaPermission) galleryVm.refreshGallery()
                }

                val authLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data ?: return@rememberLauncherForActivityResult
                    scope.launch {
                        settingsVm.authManager.handleAuthResponse(data)
                            .onSuccess { email ->
                                settingsVm.refreshAuthState("Login berhasil: ${email ?: "Terhubung"}")
                            }
                            .onFailure { err ->
                                settingsVm.refreshAuthState("Login gagal: ${err.message}")
                            }
                    }
                }

                val deleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK && pendingDeleteIds.isNotEmpty()) {
                        galleryVm.markLocalDeleted(pendingDeleteIds)
                        Toast.makeText(this, "File lokal berhasil dihapus.", Toast.LENGTH_SHORT).show()
                    }
                    pendingDeleteIds = emptyList()
                }

                val triggerFreeUp: (List<LocalMediaItem>) -> Unit = { items ->
                    val uris = items.map { it.contentUri }
                    val ids = items.map { it.mediaStoreId }
                    if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                        pendingDeleteIds = ids
                        val sender = MediaDeleteHelper.createDeleteIntentSender(contentResolver, uris)
                        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    } else {
                        MediaDeleteHelper.deleteLegacy(contentResolver, uris)
                        galleryVm.markLocalDeleted(ids)
                    }
                }

                LaunchedEffect(hasMediaPermission) {
                    if (hasMediaPermission) galleryVm.refreshGallery()
                }

                NavHost(navController = navController, startDestination = "gallery") {
                    composable("gallery") {
                        GalleryScreen(
                            uiState = galleryState,
                            isSignedIn = settingsState.isSignedIn,
                            hasPermission = hasMediaPermission,
                            onRequestPermission = { permissionLauncher.launch(requiredPermissions()) },
                            onSelectBucket = galleryVm::selectBucket,
                            onToggleSelect = galleryVm::toggleSelection,
                            onClearSelection = galleryVm::clearSelection,
                            onOpenViewer = { item -> navController.navigate("viewer/${item.mediaStoreId}") },
                            onStartBackup = { ids ->
                                BackupForegroundService.startBackup(this@MainActivity, ids.toLongArray())
                                galleryVm.clearSelection()
                            },
                            onFreeUpSpace = triggerFreeUp,
                            onOpenSettings = { navController.navigate("settings") }
                        )
                    }
                    composable("viewer/{mediaId}") { entry ->
                        val mediaId = entry.arguments?.getString("mediaId")?.toLongOrNull() ?: 0L
                        MediaViewerScreen(
                            items = galleryState.items,
                            initialMediaId = mediaId,
                            onBack = { navController.popBackStack() },
                            onBackupSingle = { id ->
                                BackupForegroundService.startBackup(this@MainActivity, longArrayOf(id))
                            },
                            onDeleteSingle = { item -> triggerFreeUp(listOf(item)) }
                        )
                    }
                    composable("settings") {
                        SettingsScreen(
                            uiState = settingsState,
                            onBack = { navController.popBackStack() },
                            onLoginViaOpera = {
                                runCatching { settingsVm.authManager.createAuthIntent() }
                                    .onSuccess { authLauncher.launch(it) }
                                    .onFailure { Toast.makeText(this@MainActivity, it.message, Toast.LENGTH_LONG).show() }
                            },
                            onSignOut = settingsVm::signOut,
                            onSaveClientId = settingsVm::updateClientId,
                            onResetHistory = settingsVm::resetSyncHistory
                        )
                    }
                }
            }
        }
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    private fun checkMediaPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }
}
```

- [ ] **Step 4: Run test & build APK to verify everything compiles and passes**

Run: `./gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
Expected: `PASS` and `app/build/outputs/apk/debug/app-debug.apk` produced.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/ app/src/main/java/com/m3n54/photosync/MainActivity.kt app/src/test/java/com/m3n54/photosync/ui/
git commit -m "feat(ui): add Jetpack Compose gallery, full-screen Media3 viewer, settings, and MainActivity"
```

---

## Self-Review Checklist

1. **Spec Coverage:**
   - Non-Chrome / Opera OAuth PKCE + EncryptedSharedPreferences -> Task 2
   - MediaStore gallery scan + date grouping + folder chips -> Task 4 & Task 7
   - Streaming resumable upload + Foreground Service -> Task 5 & Task 6
   - Per-folder album creation/reuse (`photoslibrary.readonly.appcreateddata`) + max 50 batchCreate -> Task 5 & Task 6
   - Full-screen image zoom + Media3 video preview -> Task 7
   - Free up space (`MediaStore.createDeleteRequest` on API 30+, legacy fallback) -> Task 4 & Task 7
   - Phase 2 (Option B) readiness & UI placeholder -> Task 6 (`SyncEngine` decoupled) & Task 7 (`SettingsScreen`)
2. **Placeholders:** None. Every file path, class, method signature, test, and command is explicit.
3. **Type Consistency:** `SyncStatus`, `SyncedItemEntity`, `FolderAlbumEntity`, `LocalMediaItem`, `MediaItemWithStatus`, `SyncProgress`, `PhotosApiClient`, `AlbumResolver`, and `SyncEngine` match across all tasks.
