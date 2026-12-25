package com.stremio.mobile.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen native playback activity backed by [ExoNativePlayer] (Media3/ExoPlayer).
 *
 * The web layer hands over a loopback stream URL through `TuliNative.play(json)`; the
 * [com.stremio.mobile.MainActivity] validates it and launches this activity. Keeping the
 * native player in its own activity means it survives WebView re-layouts and integrates with
 * Android TV / leanback remote DPAD controls without touching the React UI.
 */
class NativePlayerActivity : AppCompatActivity(), NativePlayer.Listener {

    private lateinit var player: NativePlayer
    private lateinit var container: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var controls: LinearLayout
    private lateinit var playPause: Button
    private var progressJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            visibility = TextView.GONE
        }
        playPause = Button(this).apply {
            text = "Pause"
            setOnClickListener { togglePlayPause() }
        }
        val close = Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        }
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 16, 32, 16)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            addView(playPause, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(statusText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(controls, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)

        val request = parseRequest(intent) ?: run {
            showError("No playback request")
            return
        }
        player = ExoNativePlayer(this)
        player.setListener(this)
        container.addView(player.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        player.load(request)

        progressJob = scope.launch {
            while (true) {
                delay(500)
                if (player.positionMs() > 0) {
                    statusText.visibility = TextView.GONE
                }
            }
        }
    }

    private fun togglePlayPause() {
        if (playPause.text == "Pause") {
            player.pause()
            playPause.text = "Play"
        } else {
            player.play()
            playPause.text = "Pause"
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); return true }
            KeyEvent.KEYCODE_BACK -> { finish(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) player.pause()
    }

    override fun onDestroy() {
        progressJob?.cancel()
        scope.cancel()
        if (::player.isInitialized) {
            player.release()
        }
        super.onDestroy()
    }

    private fun showError(message: String) {
        statusText.text = message
        statusText.visibility = TextView.VISIBLE
    }

    // --- NativePlayer.Listener ------------------------------------------------------------
    override fun onEnded() {
        finish()
    }

    override fun onError(message: String) {
        showError("Playback error: $message")
    }

    override fun onRenderedFirstFrame() {
        statusText.visibility = TextView.GONE
    }

    override fun onStateChanged(isPlaying: Boolean, isBuffering: Boolean) {
        playPause.text = if (isPlaying) "Pause" else "Play"
        if (isBuffering) {
            statusText.text = "Buffering…"
            statusText.visibility = TextView.VISIBLE
        } else if (statusText.text == "Buffering…") {
            statusText.visibility = TextView.GONE
        }
    }

    companion object {
        private const val EXTRA_URL = "tuli.url"
        private const val EXTRA_TITLE = "tuli.title"
        private const val EXTRA_START_MS = "tuli.startMs"

        fun intent(context: Context, url: String, title: String, startPositionMs: Long): Intent =
            Intent(context, NativePlayerActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_START_MS, startPositionMs)
            }

        fun parseRequest(intent: Intent?): PlaybackRequest? {
            val url = intent?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: return null
            return PlaybackRequest(
                url = url,
                title = intent.getStringExtra(EXTRA_TITLE) ?: "",
                startPositionMs = intent.getLongExtra(EXTRA_START_MS, 0L),
            )
        }
    }
}
