package com.stremio.mobile

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stremio.mobile.server.ServerAssets
import com.stremio.mobile.server.ServerSupervisor
import com.stremio.mobile.server.StreamingServerRuntime
import com.stremio.mobile.server.StreamingServerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * On-device (instrumented) tests for the streaming server lifecycle.
 *
 * Run with: ./gradlew connectedDebugAndroidTest (requires a device/emulator with the debug APK).
 * The JNI tests are skipped (assumeTrue) when the current ABI has no staged libstream_server.so,
 * so the suite stays runnable on any device.
 */
@RunWith(AndroidJUnit4::class)
class StreamingServerInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun nativeLibraryIsPackagedForThisAbi() {
        val lib = ServerAssets.nativeLibFile(context)
        assertNotNull("libstream_server.so missing from nativeLibraryDir", lib)
        assertTrue("libstream_server.so is empty", lib!!.length() > 1_000_000)
        val sha = ServerAssets.sha256(lib)
        assertEquals(64, sha.length)
        println("libstream_server.so: ${lib.absolutePath} size=${lib.length()} sha256=$sha")
    }

    @Test
    fun fingerprintFileIsWrittenOnce() {
        val a = runBlocking { ServerAssets.ensureFingerprint(context) }
        val b = runBlocking { ServerAssets.ensureFingerprint(context) }
        assertNotNull(a)
        assertEquals(a!!.sha256, b!!.sha256)
        assertTrue(File(ServerAssets.configDir(context), "native-lib.sha256").isFile)
        assertTrue(ServerAssets.configDir(context).isDirectory)
        assertTrue(ServerAssets.cacheDir(context).isDirectory)
    }

    @Test
    fun readinessProbeIsFalseWhenServerStopped() {
        // No server should be running for the target package before the service starts.
        assertEquals(-1, ServerSupervisor.probeHttp("http://127.0.0.1:11470", 150, 150))
        assertTrue(!ServerSupervisor.isReady("http://127.0.0.1:11470"))
    }

    @Test
    fun jniServerStartsBindsLoopbackAndStops() {
        // Skip when the library for this ABI was not staged at build time.
        assumeTrue("libstream_server.so not staged for this ABI", ServerAssets.nativeLibFile(context) != null)
        assumeTrue("cargo-ndk build required", com.stremio.mobile.server.JniStreamingServerController.ensureLoaded())

        val config = ServerAssets.configDir(context).absolutePath
        val cache = ServerAssets.cacheDir(context).absolutePath
        val url = com.stremio.mobile.server.JniStreamingServerController.startServerNative(context.applicationContext, config, cache, 11470)
        try {
            assertNotNull("startServerNative returned null", url)
            assertTrue("unexpected base url: $url", url!!.startsWith("http://127.0.0.1:11470"))
            val status = ServerSupervisor.probeHttp(url, 2000, 2000)
            assertTrue("GET /settings status=$status", status in 200..499)
            assertEquals(status, ServerSupervisor.probeHttp(url, 2000, 2000))
        } finally {
            com.stremio.mobile.server.JniStreamingServerController.stopServerNative()
        }
        // After stop, the port must be closed (wait briefly for the thread to exit).
        var closed = false
        for (i in 0 until 20) {
            if (!ServerSupervisor.isPortOpen(11470, 100)) { closed = true; break }
            Thread.sleep(150)
        }
        assertTrue("127.0.0.1:11470 still open after stopServerNative", closed)
    }

    @Test
    fun foregroundServiceTransitionsToReady() {
        assumeTrue("libstream_server.so not staged for this ABI", ServerAssets.nativeLibFile(context) != null)
        assumeTrue("cargo-ndk build required", com.stremio.mobile.server.JniStreamingServerController.ensureLoaded())

        StreamingServerService.start(context)
        val deadline = System.currentTimeMillis() + 15_000
        var ready = false
        while (System.currentTimeMillis() < deadline) {
            val s = StreamingServerRuntime.state.value
            if (s is ServerSupervisor.State.Ready) { ready = true; break }
            if (s is ServerSupervisor.State.Failed) {
                println("server failed transiently: ${s.message} (backoff=${s.willRetryAtMillis})")
            }
            Thread.sleep(200)
        }
        assertTrue("service never reached Ready: ${StreamingServerRuntime.state.value}", ready)
        val readyState = StreamingServerRuntime.state.value as ServerSupervisor.State.Ready
        assertTrue(readyState.baseUrl.startsWith("http://127.0.0.1:11470"))

        StreamingServerService.stop(context)
        val stopDeadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < stopDeadline && StreamingServerRuntime.state.value !is ServerSupervisor.State.Stopped) {
            Thread.sleep(150)
        }
        assertTrue(
            "service did not return to Stopped: ${StreamingServerRuntime.state.value}",
            StreamingServerRuntime.state.value is ServerSupervisor.State.Stopped,
        )
    }
}
