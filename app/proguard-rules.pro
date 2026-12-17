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
