# Mi Camera TV - Targeted R8 / ProGuard rules

# Preserve MainActivity & RemoteHotkeyService entrypoints
-keep public class com.example.MainActivity { *; }
-keep class com.example.hotkey.RemoteHotkeyService { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keepclassmembers class com.example.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Google Tink (AeadConfig AES256_GCM + Android Keystore)
-keep class com.google.crypto.tink.aead.** { *; }
-keep class com.google.crypto.tink.integration.android.** { *; }
-dontwarn com.google.crypto.tink.shaded.protobuf.**
-dontwarn javax.annotation.**
# Tink references compile-time-only Error Prone annotations (not needed at runtime on Android)
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.InlineMe
-dontwarn com.google.errorprone.annotations.RestrictedApi

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Coroutines
-dontwarn kotlinx.coroutines.**

# Keep clean line numbers for safe debugging without exposing secrets
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
