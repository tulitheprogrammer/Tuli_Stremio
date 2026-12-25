package com.stremio.mobile.server

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Locates and fingerprints the native server library packaged in the APK.
 *
 * The JNI library is shipped as `jniLibs/<abi>/libstream_server.so` and loaded by the
 * Android linker (it stays inside the APK; `android:extractNativeLibs` is handled by
 * `packaging.jniLibs.useLegacyPackaging = true` so the loader has a real file path).
 *
 * Nothing is extracted to `filesDir` as an executable: upstream v0.1.8's binary `main()`
 * is a no-op on Android (`main.rs` only compiles the desktop `app` module for
 * windows/macos/linux), so the only supported Android entry point is JNI, which requires
 * the library to live in the APK's native library directory.
 */
object ServerAssets {
    const val LIB_NAME = "libstream_server.so"

    data class NativeLibInfo(val file: File, val sha256: String, val sizeBytes: Long, val version: String)

    /** Returns the installed native library file, or null when missing for the current ABI. */
    fun nativeLibFile(context: Context): File? {
        val dir = context.applicationInfo.nativeLibraryDir ?: return null
        val f = File(dir, LIB_NAME)
        return f.takeIf { it.isFile }
    }

    /** The server version (mirrors `pins.env` SERVER_TAG without the leading "v"). */
    const val SERVER_VERSION: String = "0.1.8"

    /**
     * Files the server reads/writes. Layout under app-private storage:
     *   filesDir/stream-server/config  -> settings.json, logs/server_current.log, …
     *   cacheDir/stream-server/cache   -> downloaded torrent cache (evictable by the OS)
     */
    fun configDir(context: Context): File = File(context.filesDir, "stream-server/config").apply { mkdirs() }
    fun cacheDir(context: Context): File = File(context.cacheDir, "stream-server/cache").apply { mkdirs() }

    /**
     * One-time SHA-256 fingerprint of the packaged native library. Stored next to the
     * server config so diagnostics can show which build is running and a changed APK can
     * clear stale native state (e.g. old settings incompatible with a new server version).
     */
    suspend fun ensureFingerprint(context: Context): NativeLibInfo? = withContext(Dispatchers.IO) {
        val lib = nativeLibFile(context) ?: return@withContext null
        val sha = sha256(lib)
        val marker = File(configDir(context), "native-lib.sha256")
        val previous = if (marker.isFile) runCatching { marker.readText().trim() }.getOrNull() else null
        if (previous != sha) {
            // Library changed (app update). Clear server-generated caches for a clean start.
            runCatching {
                File(context.cacheDir, "stream-server").deleteRecursively()
                cacheDir(context)
                marker.writeText(sha)
            }
        }
        NativeLibInfo(lib, sha, lib.length(), SERVER_VERSION)
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Formats a SHA-256 message digest as lowercase hex. */
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
