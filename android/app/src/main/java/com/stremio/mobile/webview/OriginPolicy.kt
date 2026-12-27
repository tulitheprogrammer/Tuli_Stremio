package com.stremio.mobile.webview

import java.net.URI

/**
 * Pure (Android-free) URL admission policy for the WebView host, so it can be unit tested on
 * the JVM without Robolectric.
 *
 * Rules:
 *  - The app shell is served from a loopback-only static server (LocalAssetServer): the origin
 *    is http://127.0.0.1:<port> where <port> is passed in as `appOrigin` (default 11471).
 *  - In-page navigation inside the WebView is allowed for the app shell origin.
 *  - Any external http(s) link is opened in the system browser instead of the WebView.
 *  - Requests the WebView itself makes (XHR/fetch/img/script/media) are checked with
 *    [isAllowedSubresource]: app shell origin, loopback streaming server (127.0.0.1:11470
 *    only), and https origins needed by upstream stremio-web (Stremio API, addons, catalogs,
 *    posters, subtitles). Plain http to non-loopback is blocked.
 *  - Loopback is only ever 127.0.0.1:11470; other loopback ports are rejected.
 *  - Non-http(s) schemes (file:, content:, javascript:, intent:, data: for top-level) are
 *    rejected for navigation.
 */
object OriginPolicy {
    const val DEFAULT_APP_ASSET_ORIGIN = "http://127.0.0.1:11471"
    const val LOOPBACK_HOST = "127.0.0.1"
    const val LOOPBACK_PORT = 11470
    const val LOOPBACK_ORIGIN = "http://127.0.0.1:11470"

    fun isAppOrigin(url: String?, appOrigin: String = DEFAULT_APP_ASSET_ORIGIN): Boolean =
        originOf(url) == originOf(appOrigin)

    /** Checks whether a top-level navigation should stay inside the WebView. */
    fun isAllowedNavigation(url: String?, appOrigin: String = DEFAULT_APP_ASSET_ORIGIN): Boolean {
        val origin = originOf(appOrigin) ?: return false
        return originOf(url) == origin
    }

    /** Returns the scheme://host[:port] origin, or null for unparseable URLs. */
    fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val port = uri.port
            val defaultPort = when (scheme) { "http" -> 80; "https" -> 443; else -> -1 }
            if (defaultPort < 0) return null // only http(s) have a meaningful web origin here
            if (port == -1 || port == defaultPort) "$scheme://$host" else "$scheme://$host:$port"
        } catch (_: Exception) {
            null
        }
    }

    /** True only for the loopback streaming server origin. */
    fun isLoopbackServer(url: String?): Boolean = originOf(url) == LOOPBACK_ORIGIN

    /**
     * Subresource policy for WebViewClient.shouldInterceptRequest. Returns true when the
     * WebView may load the URL directly: the app shell origin (loopback asset server), the
     * streaming server (127.0.0.1:11470), or any https origin.
     */
    fun isAllowedSubresource(url: String?, appOrigin: String = DEFAULT_APP_ASSET_ORIGIN): Boolean {
        val origin = originOf(url) ?: return false
        if (origin == originOf(appOrigin)) return true
        if (origin == LOOPBACK_ORIGIN) return true
        return origin.startsWith("https://")
    }

    /** True when the URL should be handed to the system browser. */
    fun shouldOpenExternally(url: String?, appOrigin: String = DEFAULT_APP_ASSET_ORIGIN): Boolean {
        val origin = originOf(url) ?: return false
        if (origin == originOf(appOrigin) || origin == LOOPBACK_ORIGIN) return false
        return origin.startsWith("https://") || origin.startsWith("http://")
    }

    /**
     * Validates a playback URL handed from the web layer to the native player. Allowed:
     *  - the loopback streaming server (HTTP range or HLS), and
     *  - direct https stream URLs resolved by addons/debrid services (Comet/TorBox/RealDebrid).
     *    Those are MKV/MP4 files with tracks (E-AC3/HEVC) that Chromium/WebView cannot decode but
     *    the TV's native decoders can. Plain http is rejected so the web layer (untrusted addon
     *    content) cannot downgrade to cleartext or reach local-network origins.
     */
    fun isAllowedNativePlaybackUrl(url: String?): Boolean {
        if (isLoopbackServer(url)) return true
        val origin = originOf(url) ?: return false
        return origin.startsWith("https://")
    }
}
