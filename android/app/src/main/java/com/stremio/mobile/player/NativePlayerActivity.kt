package com.stremio.mobile.player

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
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
 * The web layer hands over a stream URL through `TuliNative.play(json)`; the
 * [com.stremio.mobile.MainActivity] validates it and launches this activity. Keeping the
 * native player in its own activity means it survives WebView re-layouts and integrates with
 * Android TV / leanback remote DPAD controls without touching the React UI.
 *
 * There is deliberately no on-screen control bar: the activity renders video full-screen and
 * remote keys drive playback directly (OK / media keys toggle play-pause, BACK closes).
 */
class NativePlayerActivity : AppCompatActivity(), NativePlayer.Listener {

    private lateinit var player: NativePlayer
    private lateinit var container: FrameLayout
    private lateinit var statusText: TextView
    private var progressJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var isPlaying = false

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

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(statusText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // On the native player's control bar, the CC, Audio and Settings buttons sit in a
        // row whose visual order depends on layout direction (Hebrew UI is RTL). Android's
        // default focus search then moves the wrong way (and Media3 overrides nextFocus*Id).
        // Handle LEFT/RIGHT by absolute screen x between those three buttons.
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            val focused = currentFocus
            val cc = window.decorView.findViewById<View?>(androidx.media3.ui.R.id.exo_subtitle)
            val settings = window.decorView.findViewById<View?>(androidx.media3.ui.R.id.exo_settings)
            val audio = window.decorView.findViewById<View?>(androidx.media3.ui.R.id.exo_audio_track)
            // CC is disabled (enabled=false) when there are no subtitle tracks; keep it in the
            // row so the focus chain still skips it (focus search refuses disabled views).
            val row = listOfNotNull(cc, audio, settings).filter { it.visibility == View.VISIBLE && it.isFocusable }
            if (focused != null && focused in row) {
                val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                val loc = IntArray(2); focused.getLocationOnScreen(loc)
                val curX = loc[0] + focused.width / 2
                val next = row.filter { it !== focused }.map {
                    val l = IntArray(2); it.getLocationOnScreen(l)
                    it to (l[0] + it.width / 2 - curX)
                }.filter { (_, d) -> dir * d > 0 }
                    .minByOrNull { (_, d) -> kotlin.math.abs(d) }?.first
                if (next != null) {
                    next.requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); return true }
            KeyEvent.KEYCODE_BACK -> {
                // BACK hides the control bar first; only a second BACK exits the player.
                if (player.hideControls()) return true
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun togglePlayPause() {
        if (isPlaying) {
            player.pause()
        } else {
            player.play()
        }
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
        this.isPlaying = isPlaying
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
