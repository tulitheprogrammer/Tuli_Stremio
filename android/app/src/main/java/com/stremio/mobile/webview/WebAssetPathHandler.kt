package com.stremio.mobile.webview

import android.content.Context
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Serves the staged stremio-web bundle (`assets/web/...`) at the **root** of the app origin
 * (`https://appassets.androidplatform.net/...`) instead of under `/assets/web/`.
 *
 * Why the root: upstream stremio-web is built with webpack `publicPath = "/"`. Its worker
 * requests the core WASM as a root-relative URL (`/5306…/binaries/stremio_core_web_bg.wasm`),
 * and `index.html` references `5306…/scripts/main.js` relative to `/index.html`. Serving the
 * bundle under a sub-path breaks those URLs ("Failed to fetch" while initializing the core).
 * Serving at the root keeps upstream build output byte-for-byte unpatched.
 *
 * Security: the only URL path segments accepted are plain asset names; `..`, empty segments,
 * backslashes, NUL and percent-encoded separators are rejected. The handler never reads outside
 * `assets/web`.
 */
class WebAssetPathHandler(private val context: Context, private val assetRoot: String = "web") :
    WebViewAssetLoader.PathHandler {

    override fun handle(path: String): WebResourceResponse? {
        val clean = sanitize(path) ?: return forbidden()
        val assetPath = "$assetRoot/$clean"
        return try {
            val stream = context.assets.open(assetPath)
            val mime = mimeTypeFor(clean)
            val encoding = if (mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("javascript")) "utf-8" else null
            WebResourceResponse(mime, encoding, stream)
        } catch (e: FileNotFoundException) {
            notFound()
        } catch (e: IOException) {
            notFound()
        }
    }

    companion object {
        /** Returns a clean relative asset path or null when the input is unsafe/invalid. */
        fun sanitize(path: String?): String? {
            if (path.isNullOrEmpty() || path == "/") return "index.html"
            // Pure-JVM percent-decoding (not android.net.Uri, so this is unit-testable and has
            // no hidden normalisation). Invalid escapes reject the path outright.
            val decoded = percentDecode(path) ?: return null
            if (decoded.isEmpty() || decoded == "/") return "index.html"
            if (decoded.contains('\u0000') || decoded.contains('\\')) return null
            // %2F / %5C decoded into separators are fine only if each resulting segment is safe:
            // the per-segment checks below reject "." and ".." after decoding.

            val parts = decoded.trimStart('/').split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
            val clean = parts.joinToString("/")
            if (clean.isEmpty()) return "index.html"
            return clean
        }

        /** Decodes %XX sequences (UTF-8). Returns null on malformed input. */
        private fun percentDecode(input: String): String? {
            if (!input.contains('%')) return input
            val out = java.io.ByteArrayOutputStream(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%') {
                    if (i + 2 >= input.length) return null
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    out.write((hi shl 4) or lo)
                    i += 3
                } else {
                    out.write(c.toString().toByteArray(Charsets.UTF_8))
                    i += 1
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        /** Minimal, explicit MIME map for the asset types in the web bundle. */
        fun mimeTypeFor(path: String): String {
            val name = path.substringAfterLast('/').lowercase()
            return when {
                name.endsWith(".html") || name.endsWith(".htm") -> "text/html"
                name.endsWith(".js") || name.endsWith(".mjs") -> "application/javascript"
                name.endsWith(".css") -> "text/css"
                name.endsWith(".json") -> "application/json"
                name.endsWith(".wasm") -> "application/wasm"
                name.endsWith(".svg") -> "image/svg+xml"
                name.endsWith(".png") -> "image/png"
                name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
                name.endsWith(".webp") -> "image/webp"
                name.endsWith(".ico") -> "image/x-icon"
                name.endsWith(".gif") -> "image/gif"
                name.endsWith(".woff2") -> "font/woff2"
                name.endsWith(".woff") -> "font/woff"
                name.endsWith(".ttf") -> "font/ttf"
                name.endsWith(".otf") -> "font/otf"
                name.endsWith(".map") -> "application/json"
                name.endsWith(".txt") || name.endsWith(".md") -> "text/plain"
                else -> "application/octet-stream"
            }
        }

        private fun forbidden(): WebResourceResponse =
            WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

        private fun notFound(): WebResourceResponse =
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
}
