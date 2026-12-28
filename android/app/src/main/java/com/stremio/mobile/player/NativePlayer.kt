package com.stremio.mobile.player

import android.view.View

/**
 * Backend-neutral native playback interface (Media3/ExoPlayer now, libVLC or MPV swappable
 * behind the same contract later). Implementations own an Android View that the host
 * attaches to its player container.
 *
 * All methods must be called on the main thread.
 */
interface NativePlayer {
    /** Human-readable engine id, e.g. "exo". */
    val engineId: String

    /** The view rendering video + controls. */
    val view: View

    /** Loads a stream URL (HTTP range or HLS manifest) and starts playback. */
    fun load(request: PlaybackRequest)

    fun play()
    fun pause()
    fun stop()
    fun release()

    /** Current position in ms, or 0 when nothing is loaded. */
    fun positionMs(): Long

    /**
     * Hides the on-screen control bar if it is currently visible.
     * Returns true when controls were visible and have been hidden, false otherwise
     * (used by BACK: first press hides controls, second press exits the player).
     */
    fun hideControls(): Boolean

    /** True while the on-screen control bar is showing. */
    fun controlsVisible(): Boolean

    /** Notified on player errors; the host can show a message while keeping the WebView alive. */
    fun setListener(listener: Listener?)

    interface Listener {
        fun onEnded()
        fun onError(message: String)
        fun onRenderedFirstFrame()
        fun onStateChanged(isPlaying: Boolean, isBuffering: Boolean)
    }
}

/**
 * Everything the web layer can hand to the native player. URLs are restricted by the host
 * (see MainActivity) to the loopback streaming server and http(s) origins; subtitles may be
 * loopback VTT/SRT endpoints or external http(s) tracks discovered by upstream stremio-web.
 */
data class PlaybackRequest(
    val url: String,
    val title: String = "",
    val startPositionMs: Long = 0L,
    val subtitles: List<SubtitleTrack> = emptyList(),
)

data class SubtitleTrack(
    val url: String,
    val language: String = "",
    val label: String = "",
    val mimeType: String = guessSubtitleMime(url),
) {
    companion object {
        /** Media3 MIME types for the subtitle formats the streaming server / addons emit. */
        fun guessSubtitleMime(url: String): String {
            // Pure-JVM path extraction (no android.net.Uri) so this is unit-testable.
            val path = url.substringBefore('#').substringBefore('?').substringAfterLast('/').lowercase()
            return when {
                path.endsWith(".vtt") -> "text/vtt"
                path.endsWith(".srt") -> "application/x-subrip"
                path.endsWith(".ssa") || path.endsWith(".ass") -> "text/x-ssa"
                path.endsWith(".ttml") || path.endsWith(".xml") -> "application/ttml+xml"
                else -> "application/x-subrip"
            }
        }
    }
}
