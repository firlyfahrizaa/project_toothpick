# Keep metadata needed by reflection, JNA, Jackson, and readable crash diagnostics
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions,SourceFile,LineNumberTable

# JNA & UniFFI native Rust bridge
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keep class uniffi.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# Hybrid yt-dlp, FFmpeg & common AARs (none bundle consumer proguard rules)
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**

# Apache Commons Compress & IO used by youtubedl-android to unzip libpython.zip.so & libffmpeg.zip.so
# ExtraFieldUtils instantiates ZipExtraField subclasses via reflection
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.io.** { *; }
-dontwarn org.apache.commons.**
-dontwarn org.tukaani.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.**

# Jackson Databind / Annotations used by youtubedl-android for VideoInfo & update API JSON
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry
-dontwarn javax.xml.**
-dontwarn java.beans.**

# Strip verbose/debug Android logs in release builds for lighter runtime
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
