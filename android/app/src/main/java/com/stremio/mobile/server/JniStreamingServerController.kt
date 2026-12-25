package com.stremio.mobile.server

import android.content.Context

/**
 * JNI binding for `libstream_server.so` (stremio-native/stream-server v0.1.8).
 *
 * IMPORTANT: class name, package and native method signatures are dictated by the Rust side
 * (`vendor/stream-server/server/src/jni.rs`). They MUST match exactly:
 *
 *   Java_com_stremio_mobile_server_JniStreamingServerController_startServerNative(Context, JString, JString, jint) -> jstring
 *   Java_com_stremio_mobile_server_JniStreamingServerController_stopServerNative() -> void
 *   Java_com_stremio_mobile_server_JniStreamingServerController_getServerUrlNative() -> jstring
 *
 * Note: upstream `stremio-native/stream-server@v0.1.8` JNI takes NO Android `Context`
 * argument. Patch 0006-android-rustls-platform-verifier-init adds `Context context` as the
 * first parameter so `rustls-platform-verifier` can be initialized with the app's class
 * loader; without it the server aborts on first TLS use ("Expect rustls-platform-verifier
 * to be initialized"). Keep the signature in sync with patches/stream-server/0006-*.patch.
 */
object JniStreamingServerController {
    private const val LIBRARY = "stream_server"

    @Volatile
    private var loaded = false

    /** True when the native library was loaded successfully. */
    fun isLoaded(): Boolean = loaded

    /** Loads `libstream_server.so` from the APK's nativeLibraryDir. Safe to call repeatedly. */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary(LIBRARY)
            loaded = true
            true
        } catch (t: Throwable) {
            loaded = false
            false
        }
    }

    /**
     * Starts the embedded server bound to 127.0.0.1:[port]. Blocks until the server reports
     * ready (or the native start fails and throws a Java exception). Returns the base URL
     * ("http://127.0.0.1:<bound-port>") or null on failure.
     */
    external fun startServerNative(context: Context, configDir: String, cacheDir: String, port: Int): String?

    /** Stops the server (sends shutdown, waits for its thread). Blocks up to ~3s. */
    external fun stopServerNative()

    /** Returns the base URL of the running server, or null when stopped. */
    external fun getServerUrlNative(): String?
}
