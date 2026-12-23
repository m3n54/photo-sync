import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

fun resolveConfigProp(name: String, trimValue: Boolean = true): String {
    val raw = localProps.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: ""
    return if (trimValue) raw.trim() else raw
}

val googleClientId = resolveConfigProp("GOOGLE_CLIENT_ID")

val releaseVersionName = (findProperty("versionName") as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0.0"
val rawVersionCode = (findProperty("versionCode") as String?)?.trim()
val releaseVersionCode = if (rawVersionCode.isNullOrEmpty()) {
    1
} else {
    rawVersionCode.toIntOrNull()?.takeIf { it >= 1 }
        ?: error("Invalid -PversionCode '$rawVersionCode': must be an integer >= 1")
}
val allowUnsignedRelease = (findProperty("allowUnsignedRelease") as String?)
    ?.trim()
    ?.equals("true", ignoreCase = true) == true

val escapedGoogleClientId = googleClientId
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

val releaseKeystorePath = resolveConfigProp("RELEASE_KEYSTORE_PATH")
val releaseKeystorePassword = resolveConfigProp("RELEASE_KEYSTORE_PASSWORD", trimValue = false)
val releaseKeyAlias = resolveConfigProp("RELEASE_KEY_ALIAS", trimValue = false)
val releaseKeyPassword = resolveConfigProp("RELEASE_KEY_PASSWORD", trimValue = false)
val hasReleaseSigning = releaseKeystorePath.isNotEmpty() &&
    file(releaseKeystorePath).exists() &&
    releaseKeystorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

val googleClientIdRegex = Regex("^[0-9]+-[A-Za-z0-9_-]+\\.apps\\.googleusercontent\\.com$")
val isValidGoogleClientId = googleClientIdRegex.matches(googleClientId)
val oauthRedirectScheme = if (isValidGoogleClientId) {
    "com.googleusercontent.apps.${googleClientId.substringBefore(".apps.googleusercontent.com")}"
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
        versionCode = releaseVersionCode
        versionName = releaseVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appAuthRedirectScheme"] = oauthRedirectScheme

        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$escapedGoogleClientId\"")
        buildConfigField("String", "OAUTH_REDIRECT_SCHEME", "\"$oauthRedirectScheme\"")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            } else if (!allowUnsignedRelease) {
                gradle.taskGraph.whenReady {
                    val buildsReleaseArtifact = allTasks.any { task ->
                        task.project == project &&
                            task.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "packageReleaseBundle")
                    }
                    if (buildsReleaseArtifact) {
                        error("Release signing config is required when building release artifacts (pass -PallowUnsignedRelease=true only for local/CI R8 verification).")
                    }
                }
            }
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
    implementation(libs.androidx.work.runtime.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
}
