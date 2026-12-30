# Mi Camera TV - Targeted R8 / ProGuard rules

# Preserve MainActivity entrypoint
-keep public class com.example.MainActivity { *; }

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
