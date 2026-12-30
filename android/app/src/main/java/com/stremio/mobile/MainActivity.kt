package com.stremio.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewClientCompat
import com.stremio.mobile.player.NativePlayerActivity
import com.stremio.mobile.player.PlaybackRequest
import com.stremio.mobile.server.StreamingServerRuntime
import com.stremio.mobile.server.StreamingServerService
import com.stremio.mobile.server.ServerSupervisor
import com.stremio.mobile.webview.LocalAssetServer
import com.stremio.mobile.webview.OriginPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Single-activity WebView host for the bundled upstream stremio-web UI.
 *
 *  - Serves `assets/web` from a loopback-only static server (LocalAssetServer, random path
 *    token) because the stremio-core Worker's fetch() bypasses WebViewAssetLoader.
 *  - Applies a strict navigation + subresource allowlist ([OriginPolicy]).
 *  - Starts the [StreamingServerService] foreground service on launch and mirrors its
 *    readiness state into the WebView.
 *  - Exposes `window.TuliNative` (JSON-only) so the injected bridge can hand loopback stream
 *    URLs to the native Media3 player.
 *  - No analytics SDK, no remote config, no telemetry endpoint is referenced here.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var container: FrameLayout
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null
    private var assetServer: LocalAssetServer? = null
    private var appOrigin: String = ""

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Notification is best-effort on API 33+; the service still runs without it. */ }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        webView = WebView(this)
        container.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(container)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        configureWebView()
        AndroidWebViewBridge().also { webView.addJavascriptInterface(it, "TuliNative") }

        // App shell transport: a loopback-only static server (127.0.0.1, ephemeral/stable port,
        // random path token) instead of WebViewAssetLoader. Reason (verified on API 35, WebView
        // 124): the stremio-core Worker's fetch() bypasses shouldInterceptRequest, so
        // WebViewAssetLoader cannot serve the WASM binary the worker requests; the core fails
        // with "TypeError: Failed to fetch". The server serves the same assets/web tree with
        // identical traversal protection (WebAssetPathHandler.sanitize) and binds loopback only.
        val server = LocalAssetServer(this).also { it.start() }
        assetServer = server
        appOrigin = server.baseUrl
        webView.webViewClient = PolicyWebViewClient(server)
        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage): Boolean {
                Log.i(TAG, "console ${msg.messageLevel()} ${msg.sourceId()}:${msg.lineNumber()}: ${msg.message()}")
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Ask the web layer first: it knows about the QR overlay, open
                // player control focus, and in-app history. It returns "false"
                // when already at the root route, so BACK there exits.
                webView.evaluateJavascript(
                    "(typeof window.tuliHandleBack === 'function') ? window.tuliHandleBack() : null"
                ) { result ->
                    when (result) {
                        "true" -> Unit
                        "false" -> finish()
                        else -> if (webView.canGoBack()) webView.goBack() else finish()
                    }
                }
            }
        })

        // Start the loopback streaming server in the foreground service.
        StreamingServerService.start(this)
        observeServerState()

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl("${server.entryUrl}#/")
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // If the service was killed while the activity was backgrounded, bring it back.
        if (!StreamingServerRuntime.isReady && StreamingServerRuntime.state.value !is ServerSupervisor.State.Starting) {
            StreamingServerService.start(this)
        }
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        stateJob?.cancel()
        scope.cancel()
        webView.removeJavascriptInterface("TuliNative")
        webView.destroy()
        assetServer?.stop()
        assetServer = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------
    private fun configureWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            // Local app assets only: no file/content access from web content.
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // The loopback server is on http://127.0.0.1; Chromium treats loopback as a
            // potentially trustworthy origin, so MIXED_CONTENT_NEVER_ALLOW still allows fetch
            // and <video> from 127.0.0.1 while blocking all other http subresources.
            userAgentString = "$userAgentString TuliStremio/${BuildConfig.VERSION_NAME}"
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.setBackgroundColor(0xFF0B0B12.toInt())
    }

    private fun observeServerState() {
        stateJob?.cancel()
        stateJob = scope.launch {
            StreamingServerRuntime.state.collect { state ->
                if (state is ServerSupervisor.State.Ready) {
                    runOnUiThread {
                        runCatching {
                            webView.evaluateJavascript(
                                "window.dispatchEvent(new CustomEvent('tuli-server-ready',{detail:${JSONObject.quote(state.baseUrl)}}));",
                                null,
                            )
                        }
                    }
                }
            }
        }
    }

    /** Handles magnet:, stremio: and content://torrent intents by routing them into the web UI. */
    private fun handleIntent(intent: Intent?) {
        val data: Uri = intent?.data ?: return
        val route: String? = when (data.scheme?.lowercase()) {
            "magnet" -> "#/search?magnet=${Uri.encode(data.toString())}"
            "stremio" -> "#/${data.toString().removePrefix("stremio://").removePrefix("stremio:")}"
            "content", "file" -> "#/search?stream=${Uri.encode(data.toString())}"
            else -> null
        }
        if (route != null) {
            webView.evaluateJavascript(
                "window.location.hash = ${JSONObject.quote(route.removePrefix("#"))};",
                null,
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    /** Javascript bridge exposed as `window.TuliNative`. Every argument/return is a String. */
    inner class AndroidWebViewBridge {
        @JavascriptInterface
        fun play(json: String?): Boolean {
            val payload = runCatching { JSONObject(json ?: "{}") }.getOrNull() ?: return false
            val url = payload.optString("url", "")
            if (!OriginPolicy.isAllowedNativePlaybackUrl(url)) {
                Log.w(TAG, "play() rejected non-loopback URL")
                return false
            }
            val subtitles = payload.optJSONArray("subtitles")?.let { arr ->
                (0 until minOf(arr.length(), 20)).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val su = o.optString("url", "")
                    if (!OriginPolicy.isAllowedSubresource(su)) return@mapNotNull null
                    com.stremio.mobile.player.SubtitleTrack(
                        url = su,
                        language = o.optString("lang", ""),
                        label = o.optString("label", ""),
                    )
                }
            } ?: emptyList()
            val request = PlaybackRequest(
                url = url,
                title = payload.optString("title", ""),
                startPositionMs = payload.optLong("startPositionMs", 0L),
                subtitles = subtitles,
            )
            runOnUiThread {
                startActivity(
                    NativePlayerActivity.intent(
                        this@MainActivity,
                        request.url,
                        request.title,
                        request.startPositionMs,
                        request.subtitles,
                    ),
                )
            }
            return true
        }

        @JavascriptInterface
        fun stop() {
            // The native player runs in its own activity and is closed by the user/back;
            // nothing to do from the web side beyond ack.
        }

        @JavascriptInterface
        fun serverStatus(): String {
            val state = StreamingServerRuntime.state.value
            val obj = JSONObject()
            when (state) {
                is ServerSupervisor.State.Ready -> {
                    obj.put("ready", true)
                    obj.put("url", state.baseUrl + "/")
                    obj.put("httpStatus", state.httpStatus)
                }
                is ServerSupervisor.State.Starting -> {
                    obj.put("ready", false)
                    obj.put("url", BuildConfig.STREAMING_SERVER_URL)
                    obj.put("state", "starting")
                }
                is ServerSupervisor.State.Failed -> {
                    obj.put("ready", false)
                    obj.put("url", BuildConfig.STREAMING_SERVER_URL)
                    obj.put("state", "failed")
                    obj.put("error", state.message)
                }
                ServerSupervisor.State.Stopped -> {
                    obj.put("ready", false)
                    obj.put("url", BuildConfig.STREAMING_SERVER_URL)
                    obj.put("state", "stopped")
                }
            }
            return obj.toString()
        }

        @JavascriptInterface
        fun onWebReady() {
            Log.i(TAG, "web layer reported ready")
        }

        @JavascriptInterface
        fun logs(): String = StreamingServerRuntime.logs.value.takeLast(200).joinToString("\n")

        @JavascriptInterface
        fun restartServer() {
            runOnUiThread { StreamingServerService.restart(this@MainActivity) }
        }
    }

    // ---------------------------------------------------------------------------------------
    private inner class PolicyWebViewClient(private val server: LocalAssetServer) : WebViewClientCompat() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            // The app shell is served by LocalAssetServer (loopback http), so the WebView fetches
            // it like any other origin; no interception is needed. Only subresources from other
            // origins are policed here: non-allowlisted http(s) requests are blocked (an empty
            // 403), which is defense-in-depth for third-party links inside addon content.
            val url = request.url?.toString() ?: return null
            if (BuildConfig.DEBUG) Log.d(TAG, "req ${request.method} $url")
            if (OriginPolicy.isAllowedSubresource(url, appOrigin)) return null
            Log.w(TAG, "blocked subresource: $url")
            return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url?.toString()
            if (OriginPolicy.isAllowedNavigation(url, appOrigin)) return false
            if (OriginPolicy.shouldOpenExternally(url)) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { Toast.makeText(this@MainActivity, R.string.no_browser, Toast.LENGTH_SHORT).show() }
            }
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            Log.d(TAG, "page finished: $url")
        }
    }

    companion object {
        private const val TAG = "TuliMainActivity"
    }
}
