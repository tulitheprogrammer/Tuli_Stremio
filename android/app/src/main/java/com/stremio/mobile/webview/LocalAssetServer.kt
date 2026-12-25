package com.stremio.mobile.webview

import android.content.Context
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny loopback-only static file server for the bundled stremio-web assets.
 *
 * Why this exists (recorded in docs/phase-4-notes.md): the upstream stremio-web core runs in a
 * dedicated Web Worker whose `fetch()` of the WASM binary is NOT routed through
 * `WebViewClient.shouldInterceptRequest` on Android WebView (verified on API 35, WebView
 * 124.0.6367.219). `WebViewAssetLoader` therefore cannot serve `stremio_core_web_bg.wasm` to the
 * worker ("TypeError: Failed to fetch" while initializing the core). Serving the same assets
 * from an in-process HTTP server on 127.0.0.1 is the only reliable way to keep upstream's
 * webpack build unpatched.
 *
 * Security properties:
 *  - binds 127.0.0.1 only, ephemeral port (no LAN exposure)
 *  - every request path must start with a random per-process token (`/<token>/...`), so other
 *    apps on the device cannot guess the URL
 *  - path sanitisation is delegated to [WebAssetPathHandler.sanitize] (no `..`, no traversal)
 *  - only GET and HEAD are answered; request headers are read (bounded) and discarded
 *  - assets are read from the APK's `assets/web` only; nothing is written to disk
 */
class LocalAssetServer(
    private val context: Context,
    private val assetRoot: String = "web",
    private val preferredPort: Int = DEFAULT_PORT,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val acceptThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tuli-asset-accept").apply { isDaemon = true }
    }
    private val workerPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "tuli-asset-io").apply { isDaemon = true }
    }

    /**
     * Random 128-bit path prefix; makes the URL unguessable to other apps on the device. It is
     * persisted so the origin (scheme://host:port) — and therefore localStorage — is stable
     * across launches, while the path prefix stays secret.
     */
    val token: String = run {
        val prefs = context.getSharedPreferences("tuli_assets", Context.MODE_PRIVATE)
        val existing = prefs.getString("token", null)
        if (existing != null && existing.matches(Regex("[0-9a-f]{32}"))) {
            existing
        } else {
            val fresh = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("token", fresh).apply()
            fresh
        }
    }

    val port: Int get() = serverSocket?.localPort ?: -1

    /** Base URL without trailing slash, e.g. http://127.0.0.1:41234/ab12... */
    val baseUrl: String get() = "http://127.0.0.1:$port/$token"

    /** URL loaded into the WebView. */
    val entryUrl: String get() = "$baseUrl/index.html"

    val origin: String get() = "http://127.0.0.1:$port"

    @Synchronized
    fun start() {
        if (running.get()) return
        // A stable port keeps the WebView origin (and its localStorage profile/addons) stable
        // across launches. If the preferred port is taken (another app or a second instance),
        // fall back to an ephemeral one — the origin changes, but the app still works.
        val socket = try {
            ServerSocket(preferredPort, 16, InetAddress.getByName("127.0.0.1"))
        } catch (_: IOException) {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }
        serverSocket = socket
        running.set(true)
        acceptThread.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    workerPool.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 11471
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(client: Socket) {
        client.use { s ->
            try {
                s.soTimeout = 5_000
                val input = s.getInputStream()
                val header = readHeader(input) ?: return
                val lines = header.split("\r\n")
                val parts = lines.firstOrNull()?.split(" ") ?: return
                if (parts.size < 2) return writeSimple(s, 400, "Bad Request")

                val method = parts[0].uppercase()
                val target = parts[1]
                val response = route(method, target)
                val out = BufferedOutputStream(s.getOutputStream())
                out.write(response.header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD" && response.body != null) out.write(response.body)
                out.flush()
            } catch (_: IOException) {
                // client went away; nothing to do
            }
        }
    }

    /** Maps a request target to `(status, headers, body)`; exposed for unit tests. */
    internal fun route(method: String, target: String): Response {
        if (method != "GET" && method != "HEAD") return Response.simple(405, "Method Not Allowed")
        val rawPath = target.substringBefore('?').substringBefore('#')
        val prefix = "/$token/"
        val path = when {
            rawPath == "/$token" -> ""
            rawPath.startsWith(prefix) -> rawPath.removePrefix(prefix)
            else -> return Response.simple(404, "Not Found")
        }
        val clean = WebAssetPathHandler.sanitize(path) ?: return Response.simple(403, "Forbidden")
        val bytes = readAsset(clean) ?: return Response.simple(404, "Not Found")
        val mime = WebAssetPathHandler.mimeTypeFor(clean)
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        return Response(head, bytes)
    }

    private fun readAsset(cleanPath: String): ByteArray? = try {
        context.assets.open("$assetRoot/$cleanPath").use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private fun readHeader(input: InputStream): String? {
        val buf = ByteArrayOutputStream(1024)
        var state = 0
        while (buf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toString("US-ASCII")
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun writeSimple(socket: Socket, code: Int, text: String) {
        val r = Response.simple(code, text)
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(r.header.toByteArray(Charsets.US_ASCII))
        out.write(r.body ?: ByteArray(0))
        out.flush()
    }

    internal data class Response(val header: String, val body: ByteArray?) {
        companion object {
            fun simple(code: Int, text: String): Response {
                val body = text.toByteArray(Charsets.UTF_8)
                val reason = when (code) {
                    403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 400 -> "Bad Request"; else -> "Error"
                }
                return Response(
                    "HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n",
                    body,
                )
            }
        }
    }
}
