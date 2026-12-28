package com.stremio.mobile.player

import android.content.Context
import android.net.Uri
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Media3/ExoPlayer implementation of [NativePlayer].
 *
 * Handles HTTP range streams (`/{infoHash}/{fileIdx}` from stream-server) and HLS
 * (`*.m3u8`), plus external VTT/SRT subtitle tracks. Everything is served from the loopback
 * streaming server; no analytics or ad SDKs are involved.
 */
@UnstableApi
class ExoNativePlayer(private val context: Context) : NativePlayer, Player.Listener {

    override val engineId: String = "exo"

    private val playerView: PlayerView = PlayerView(context).apply {
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        setKeepContentOnPlayerReset(true)
        // Android TV remote usage: keep Media3's built-in control bar with the usual
        // transport buttons, seek bar, position/duration, subtitle (CC) button and the
        // settings gear (audio track / subtitle track / playback speed selection).
        // Default auto-hide is kept; pressing DOWN (or any key) shows the bar again.
        useController = true
        controllerAutoShow = true
        @Suppress("DEPRECATION")
        setControllerHideOnTouch(false)
        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        setShowSubtitleButton(true)
        setShowNextButton(false)
        setShowPreviousButton(false)
        setShowShuffleButton(false)
        setShowVrButton(false)
    }
    private val exo: ExoPlayer = ExoPlayer.Builder(context).build().also {
        it.addListener(this)
        playerView.player = it
    }

    override val view: View get() = playerView

    private var listener: NativePlayer.Listener? = null
    private var firstFrameReported = false

    override fun setListener(listener: NativePlayer.Listener?) {
        this.listener = listener
    }

    override fun load(request: PlaybackRequest) {
        firstFrameReported = false
        val builder = MediaItem.Builder().setUri(Uri.parse(request.url))
        if (request.subtitles.isNotEmpty()) {
            val configs = request.subtitles.map { track ->
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
                    .setMimeType(track.mimeType)
                    .setLanguage(track.language.ifBlank { null })
                    .setLabel(track.label.ifBlank { null })
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
            }
            builder.setSubtitleConfigurations(configs)
        }
        exo.setMediaItem(builder.build(), request.startPositionMs.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = true
        playerView.showController()
    }

    override fun play() {
        exo.playWhenReady = true
        exo.play()
    }

    override fun pause() {
        exo.playWhenReady = false
        exo.pause()
    }

    override fun stop() {
        exo.stop()
        exo.clearMediaItems()
    }

    override fun release() {
        exo.removeListener(this)
        exo.release()
    }

    override fun positionMs(): Long = exo.currentPosition.coerceAtLeast(0L)

    override fun hideControls(): Boolean {
        if (!playerView.isControllerFullyVisible) return false
        playerView.hideController()
        return true
    }

    override fun controlsVisible(): Boolean = playerView.isControllerFullyVisible

    // --- Player.Listener ------------------------------------------------------------------
    override fun onIsPlayingChanged(isPlaying: Boolean) {
        listener?.onStateChanged(isPlaying, exo.playbackState == Player.STATE_BUFFERING)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) listener?.onEnded()
        listener?.onStateChanged(exo.isPlaying, playbackState == Player.STATE_BUFFERING)
    }

    override fun onRenderedFirstFrame() {
        if (!firstFrameReported) {
            firstFrameReported = true
            listener?.onRenderedFirstFrame()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val msg = "${error.errorCodeName}: ${error.message ?: "playback error"}"
        listener?.onError(msg)
    }
}
