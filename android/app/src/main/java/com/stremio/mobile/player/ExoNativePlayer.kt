package com.stremio.mobile.player

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Media3/ExoPlayer implementation of [NativePlayer].
 *
 * Handles HTTP range streams (`/{infoHash}/{fileIdx}` from stream-server) and HLS
 * (`*.m3u8`), plus external VTT/SRT subtitle tracks. Everything is served from the loopback
 * streaming server; no analytics or ad SDKs are involved.
 *
 * Native-player extras (issue #7):
 *  - audio-track icon next to the CC button,
 *  - JS-substance subtitle panel with a per-session subtitle delay (via a shifted subtitle
 *    parser; changing the delay re-prepares at the current position so cues are re-parsed),
 *  - a YouTube-style title overlay shown while the controls are visible.
 */
@UnstableApi
class ExoNativePlayer(private val context: Context) : NativePlayer, Player.Listener {

    override val engineId: String = "exo"

    /** Current subtitle delay in ms; read by the wrapping subtitle parser. */
    @Volatile private var subtitleDelayMs: Long = 0L

    private val parserFactory: SubtitleParser.Factory = DelayedSubtitleParserFactory(
        DefaultSubtitleParserFactory(),
        { SubtitleDelay.offsetUs(subtitleDelayMs) },
    )

    private val mediaSourceFactory = DefaultMediaSourceFactory(context)
        .setSubtitleParserFactory(parserFactory)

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

    private val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .build().also {
            it.addListener(this)
            playerView.player = it
        }

    /** Title overlay shown on top of the video (YouTube-like) while controls are visible. */
    private val titleOverlay: TextView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 18f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
        val padH = (16 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()
        setPadding(padH, padV, padH, padV)
        visibility = View.GONE
    }

    private val rootView: FrameLayout = FrameLayout(context).apply {
        addView(playerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(titleOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP or android.view.Gravity.START))
    }

    private var audioButton: ImageButton? = null
    private var currentRequest: PlaybackRequest? = null
    private var attr = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
    }

    /** Extra click listener on our own audio button. */
    private val audioButtonClickListener = View.OnClickListener {
        PlayerPanels.showAudioPanel(context, exo)
    }

    /** Extra click listener on the CC button: open our subtitle panel with delay control. */
    private val subtitleButtonClickListener = View.OnClickListener {
        PlayerPanels.showSubtitlePanel(context, exo, subtitleDelayMs) { newDelay ->
            setSubtitleDelay(newDelay)
        }
    }

    init {
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            updateTitleOverlay(visibility == View.VISIBLE)
        })
    }

    override val view: View get() = rootView

    private var listener: NativePlayer.Listener? = null
    private var firstFrameReported = false

    override fun setListener(listener: NativePlayer.Listener?) {
        this.listener = listener
    }

    /** Adds our audio icon right next to the CC button and hooks the CC button to our panel. */
    private fun installCustomButtons() {
        val controller = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_controller) ?: return
        val ccButton = controller.findViewById<ImageButton?>(androidx.media3.ui.R.id.exo_subtitle)
        if (ccButton != null && ccButton.tag == null) {
            ccButton.tag = "tuli-cc"
            ccButton.setOnClickListener(subtitleButtonClickListener)
            // Make room for the audio button right next to the CC button.
            val parent = ccButton.parent as? LinearLayout
            if (parent != null && audioButton == null) {
                val btn = ImageButton(context)
                btn.setImageResource(androidx.media3.ui.R.drawable.exo_ic_audiotrack)
                // Mirror the CC button's look & focus highlight so the remote user can see
                // which button is focused.
                btn.background = ccButton.background?.constantState?.newDrawable()?.mutate()
                btn.imageTintList = ccButton.imageTintList
                btn.isFocusable = true
                btn.isFocusableInTouchMode = ccButton.isFocusableInTouchMode
                // exo_audio_track: Media3's PlayerControlView looks this id up for its own
                // audio-track button; using it lets the Activity find our button for RTL-safe
                // LEFT/RIGHT focus handling. Not present in exo_player_control_view, so no clash.
                btn.id = androidx.media3.ui.R.id.exo_audio_track
                btn.contentDescription = "Audio track"
                btn.setOnClickListener(audioButtonClickListener)
                val index = parent.indexOfChild(ccButton)
                parent.addView(btn, index + 1, ccButton.layoutParams)
                audioButton = btn
            }
        }
        // Gear button: use our settings panel (playback speed only) so the audio-track
        // list is not duplicated between the gear menu and the dedicated audio icon.
        val settings = controller.findViewById<View?>(androidx.media3.ui.R.id.exo_settings)
        if (settings != null && settings.tag == null) {
            settings.tag = "tuli-settings"
            settings.setOnClickListener { PlayerPanels.showSettingsPanel(context, exo) }
        }
    }

    override fun load(request: PlaybackRequest) {
        firstFrameReported = false
        currentRequest = request
        // Reset the per-title delay for a new item (per-session, not persisted across media).
        if (request.url != lastLoadedUrl) {
            subtitleDelayMs = 0L
        }
        lastLoadedUrl = request.url
        titleOverlay.text = request.title
        updateTitleOverlay(controlsVisible())
        exo.setMediaItem(buildMediaItem(request), request.startPositionMs.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = true
        playerView.showController()
        // The controller's child views may be inflated lazily; hook after layout.
        playerView.post { installCustomButtons() }
    }

    private var lastLoadedUrl: String? = null

    private fun buildMediaItem(request: PlaybackRequest): MediaItem {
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
        return builder.build()
    }

    /** Updates the subtitle delay; re-prepares at the current position so cues re-parse. */
    private fun setSubtitleDelay(newDelayMs: Long) {
        val clamped = SubtitleDelay.clamp(newDelayMs)
        if (clamped == subtitleDelayMs) return
        subtitleDelayMs = clamped
        val req = currentRequest ?: return
        val position = exo.currentPosition.coerceAtLeast(0L)
        val play = exo.playWhenReady
        // Re-prepare the same media item at the same position; cue timing is shifted by the
        // wrapping parser at parse time, so already-buffered cues must be re-parsed.
        exo.setMediaItem(buildMediaItem(req), position)
        exo.prepare()
        exo.playWhenReady = play
    }

    private fun updateTitleOverlay(controlsVisible: Boolean) {
        val hasTitle = titleOverlay.text?.isNotBlank() == true
        titleOverlay.visibility = if (hasTitle && controlsVisible) View.VISIBLE else View.GONE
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
        if (playbackState == Player.STATE_READY) installCustomButtons()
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

/**
 * Wraps a [SubtitleParser.Factory] and shifts every parsed cue's timing by the current
 * offset (microseconds) reported by [delayUsProvider]. Positive delay => subtitles later.
 */
@UnstableApi
internal class DelayedSubtitleParserFactory(
    private val delegate: SubtitleParser.Factory,
    private val delayUsProvider: () -> Long,
) : SubtitleParser.Factory {
    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)
    override fun getCueReplacementBehavior(format: Format): Int = delegate.getCueReplacementBehavior(format)
    override fun create(format: Format): SubtitleParser =
        DelayedSubtitleParser(delegate.create(format), delayUsProvider)
}

@UnstableApi
internal class DelayedSubtitleParser(
    private val delegate: SubtitleParser,
    private val delayUsProvider: () -> Long,
) : SubtitleParser {
    override fun getCueReplacementBehavior(): Int = delegate.getCueReplacementBehavior()

    override fun parse(
        input: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        val shiftUs = delayUsProvider()
        delegate.parse(input, offset, length, outputOptions) { cues ->
            output.accept(shiftCuesWithTiming(cues, shiftUs))
        }
    }

    override fun reset() = delegate.reset()
}

/** Pure helper: shift a [CuesWithTiming] by [shiftUs] (clamping negative times to 0). */
@UnstableApi
internal fun shiftCuesWithTiming(cues: CuesWithTiming, shiftUs: Long): CuesWithTiming {
    if (shiftUs == 0L) return cues
    val newStart = cues.startTimeUs + shiftUs
    var start = newStart
    var duration = cues.durationUs
    if (start < 0L) {
        duration = duration + start
        start = 0L
    }
    if (duration < 0L) duration = 0L
    return CuesWithTiming(cues.cues, start, duration)
}
