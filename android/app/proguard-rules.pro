# Tuli Stremio R8 rules.
# Keep the JNI bridge class/methods: names are hard-coded in vendor/stream-server/server/src/jni.rs.
-keep class com.stremio.mobile.server.JniStreamingServerController { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Javascript bridge: every method annotated @JavascriptInterface must survive.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.stremio.mobile.MainActivity$AndroidWebViewBridge { *; }

# Media3 / ExoPlayer
-dontwarn androidx.media3.**
-keep class androidx.media3.exoplayer.** { *; }

# Keep line numbers for readable crash reports without mapping file.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Strip verbose/debug logging from release builds.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
