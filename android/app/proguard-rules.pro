# JNA & UniFFI native Rust bridge
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Hybrid yt-dlp & FFmpeg bridge
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-dontwarn com.yausername.**
-dontwarn org.apache.commons.**
-dontwarn com.fasterxml.jackson.**

# Strip verbose/debug Android logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
