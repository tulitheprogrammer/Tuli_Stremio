package com.stremio.mobile.server

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the embedded streaming server's lifecycle inside the process:
 *  - one-time native library fingerprint (SHA-256) and cache cleanup on version change
 *  - JNI start/stop with mutual exclusion (the Rust side keeps a single global handle)
 *  - loopback readiness probe on 127.0.0.1:11470 before reporting Ready
 *  - log tailing from `configDir/logs/server_current.log` into [LogRing]
 *  - crash backoff: if the server stops unexpectedly while it should be running, restart
 *    with exponential backoff (1s, 2s, 4s, 8s, capped at 30s, max 5 attempts per 5 minutes)
 *
 * This class does not know about Android Services; [StreamingServerService] drives it.
 */
class ServerSupervisor(private val context: Context) {

    sealed interface State {
        data object Stopped : State
        data class Starting(val attempt: Int = 0) : State
        data class Ready(val baseUrl: String, val httpStatus: Int) : State
        data class Failed(val message: String, val willRetryAtMillis: Long? = null, val attempt: Int = 0) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()
    val logs = LogRing(capacity = 400)

    @Volatile
    private var shouldRun = false
    private var superviseJob: Job? = null
    private var logTailJob: Job? = null
    private var nativeRunning = false

    private val maxBackoffMs = 30_000L
    private var currentBackoffMs = 1_000L
    private var recentFailures = ArrayDeque<Long>()

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 11470
        const val HEALTH_PATH = "/settings"
        const val TAG = "TuliServer"

        /** Loopback readiness probe: GET /settings, any HTTP status < 500 means the server answered. */
        fun probeHttp(baseUrl: String, connectTimeoutMs: Int = 400, readTimeoutMs: Int = 400): Int {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(baseUrl.trimEnd('/') + HEALTH_PATH).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    instanceFollowRedirects = false
                }
                conn.responseCode
            } catch (_: Throwable) {
                -1
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

        /** True when something is listening on 127.0.0.1:port (TCP connect check). */
        fun isPortOpen(port: Int = DEFAULT_PORT, timeoutMs: Int = 200): Boolean = try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), port), timeoutMs)
                true
            }
        } catch (_: Throwable) {
            false
        }

        fun isReady(baseUrl: String): Boolean {
            val code = probeHttp(baseUrl)
            return code in 200..499
        }
    }

    /** Starts the server if not already running/starting; idempotent. */
    @Synchronized
    fun start() {
        if (shouldRun && (superviseJob?.isActive == true)) return
        shouldRun = true
        currentBackoffMs = 1_000L
        recentFailures.clear()
        _state.value = State.Starting(0)
        superviseJob = scope.launch { superviseLoop() }
    }

    /** Stops the server and prevents further restarts until [start] is called again. */
    @Synchronized
    fun stop() {
        shouldRun = false
        superviseJob?.cancel()
        superviseJob = null
        logTailJob?.cancel()
        logTailJob = null
        scope.launch {
            stopNativeBlocking()
            _state.value = State.Stopped
        }
    }

    /** Fully releases the coroutine scope (service onDestroy). */
    fun shutdown() {
        stop()
        scope.cancel()
    }

    private suspend fun superviseLoop() {
        var attempt = 0
        while (shouldRun && scope.isActive) {
            attempt += 1
            _state.value = State.Starting(attempt)
            val result = runCatching { startNativeOnce() }
            val baseUrl = result.getOrNull()
            if (baseUrl != null && isReady(baseUrl)) {
                _state.value = State.Ready(baseUrl, probeHttp(baseUrl))
                startLogTailer()
                // Stay here until asked to stop; native code is synchronous and owns its own
                // threads. We periodically verify the server still answers.
                while (shouldRun && scope.isActive) {
                    delay(2_000)
                    if (!isReady(baseUrl)) {
                        logs.append("[tuli] readiness check failed, restarting server")
                        stopNativeBlocking()
                        break
                    }
                }
                if (!shouldRun) {
                    stopNativeBlocking()
                    _state.value = State.Stopped
                    return
                }
                // Unexpected loss: continue into the backoff path below.
            } else {
                val message = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                    ?: "server did not become ready on $LOOPBACK_HOST:$DEFAULT_PORT"
                logs.append("[tuli] start failed: $message")
                stopNativeBlocking()
                if (!shouldRun) {
                    _state.value = State.Stopped
                    return
                }
            }

            // Crash/backoff accounting: max 5 failures per 5 minutes.
            val now = System.currentTimeMillis()
            recentFailures.addLast(now)
            while (recentFailures.isNotEmpty() && now - recentFailures.first() > 5 * 60_000L) {
                recentFailures.removeFirst()
            }
            if (recentFailures.size > 5) {
                _state.value = State.Failed(
                    "streaming server crashed repeatedly; giving up until the service is restarted",
                    willRetryAtMillis = null,
                    attempt = attempt,
                )
                shouldRun = false
                return
            }
            val wait = currentBackoffMs
            _state.value = State.Failed(
                if (result.isSuccess) "server stopped answering readiness probes" else (result.exceptionOrNull()?.message ?: "server failed to start"),
                willRetryAtMillis = now + wait,
                attempt = attempt,
            )
            currentBackoffMs = (currentBackoffMs * 2).coerceAtMost(maxBackoffMs)
            delay(wait)
        }
    }

    private suspend fun startNativeOnce(): String? = withContext(Dispatchers.IO) {
        val info = ServerAssets.ensureFingerprint(context)
            ?: return@withContext null.also { logs.append("[tuli] native library missing from nativeLibraryDir") }
        logs.append("[tuli] native lib ${info.file.absolutePath} sha256=${info.sha256.take(16)}… size=${info.sizeBytes}")
        if (!JniStreamingServerController.ensureLoaded()) {
            throw IllegalStateException("failed to load libstream_server.so (ABI mismatch or corrupted APK)")
        }
        // JNI function blocks until the server reports ready.
        val url = JniStreamingServerController.startServerNative(
            context.applicationContext,
            ServerAssets.configDir(context).absolutePath,
            ServerAssets.cacheDir(context).absolutePath,
            DEFAULT_PORT,
        )
        if (url.isNullOrBlank()) throw IllegalStateException("startServerNative returned null")
        nativeRunning = true
        url.trimEnd('/')
    }

    private fun stopNativeBlocking() {
        if (!nativeRunning) return
        runCatching { JniStreamingServerController.stopServerNative() }
            .onFailure { logs.append("[tuli] stopServerNative threw: ${it.message}") }
        nativeRunning = false
    }

    private fun startLogTailer() {
        logTailJob?.cancel()
        val logFile = File(ServerAssets.configDir(context), "logs/server_current.log")
        logTailJob = scope.launch {
            var lastSize = 0L
            try {
                while (isActive) {
                    if (logFile.isFile) {
                        val size = logFile.length()
                        if (size < lastSize) lastSize = 0L
                        if (size > lastSize) {
                            runCatching {
                                java.io.RandomAccessFile(logFile, "r").use { raf ->
                                    raf.seek(lastSize)
                                    val n = (size - lastSize).coerceAtMost(64 * 1024).toInt()
                                    val buf = ByteArray(n)
                                    val read = raf.read(buf)
                                    if (read > 0) {
                                        String(buf, 0, read, Charsets.UTF_8).split('\n').forEach { line ->
                                            if (line.isNotBlank()) logs.append(line)
                                        }
                                    }
                                }
                            }
                            lastSize = size
                        }
                    }
                    delay(750)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // normal
            }
        }
    }
}
