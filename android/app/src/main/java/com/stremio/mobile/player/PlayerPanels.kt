package com.stremio.mobile.player

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.ui.TrackSelectionDialogBuilder

/**
 * D-pad friendly panels for the native player:
 *  - [PlayerPanels.showSubtitlePanel]: subtitle track list (grouped per language) + delay stepper.
 *  - [PlayerPanels.showAudioPanel]: audio track list (language / channels / codec).
 *  - [PlayerPanels.buildAudioTrackButton]: the audio-track icon placed next to the CC button.
 */
object PlayerPanels {

    /** A selectable row in our simple list panel. */
    private data class Row(
        val label: String,
        val selected: Boolean,
        val onClick: () -> Unit,
    )

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun textStyleColor(color: Int, sizeSp: Float = 15f) = Triple(color, sizeSp, Typeface.NORMAL)

    /** Builds a focusable row button; the first row gets initial focus. */
    private fun makeRowButton(context: Context, label: String, selected: Boolean, onClick: () -> Unit): Button {
        val b = Button(context)
        b.text = if (selected) "✓  $label" else label
        b.isAllCaps = false
        b.textSize = 15f
        b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        b.setPadding(dp(context, 20), dp(context, 10), dp(context, 20), dp(context, 10))
        b.setTextColor(if (selected) Color.parseColor("#FFD54F") else Color.WHITE)
        b.background = ColorDrawable(if (selected) Color.parseColor("#33FFFFFF") else Color.TRANSPARENT)
        b.isFocusable = true
        b.setOnClickListener { onClick() }
        return b
    }

    /**
     * Subtitle panel: one row per text track (label includes language + track label),
     * an "Off" row, and a delay stepper (−0.1s / delay value / +0.1s).
     * Changing the delay calls [onDelayChanged] (the player re-renders cues with the new offset).
     */
    fun showSubtitlePanel(
        context: Context,
        player: Player,
        delayMs: Long,
        onDelayChanged: (Long) -> Unit,
    ): AlertDialog {
        var currentDelay = SubtitleDelay.clamp(delayMs)
        val dialogHolder = arrayOfNulls<AlertDialog>(1)

        // Builds and shows the panel. [focusDelayStep] re-focuses the stepper button the user
        // was on when stepping the delay (0 = minus, 1 = plus, null = first row).
        fun open(focusDelayStep: Int? = null) {
            val scroll = ScrollView(context)
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
            }
            fun dismiss() { dialogHolder[0]?.dismiss() }

            // Text track groups (embedded + sideloaded subtitle configurations).
            val textGroups: List<Tracks.Group> = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

            var firstButton: Button? = null
            val trackButtons = ArrayList<Button>()

            fun addRow(label: String, selected: Boolean, onClick: () -> Unit) {
                val b = makeRowButton(context, label, selected, onClick)
                b.id = View.generateViewId()
                if (firstButton == null) firstButton = b
                trackButtons.add(b)
                list.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            addRow("Off", textDisabled) {
                val p = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
                player.trackSelectionParameters = p
                dismiss()
            }

            // Collect the actually-available text tracks, then order by language (display
            // name), then by source label, then original order (SubtitleListOrder).
            data class TrackRef(val group: Tracks.Group, val index: Int, val entry: SubtitleEntry)
            val refs = ArrayList<TrackRef>()
            var ord = 0
            for (group in textGroups) {
                if (!group.isSupported) continue
                for (i in 0 until group.length) {
                    val format = group.getTrackFormat(i)
                    val lang = format.language?.takeIf { it.isNotBlank() } ?: "und"
                    val label = format.label?.takeIf { it.isNotBlank() } ?: ""
                    val codecs = format.codecs?.takeIf { it.isNotBlank() } ?: ""
                    val selected = !textDisabled && group.isTrackSelected(i)
                    refs.add(TrackRef(group, i, SubtitleEntry(lang, label, codecs, selected, ord++)))
                }
            }
            val sorted = refs.sortedWith(
                compareBy<TrackRef> { LanguageNames.sortKey(it.entry.lang) }
                    .thenBy { it.entry.label.lowercase() }
                    .thenBy { it.entry.order },
            )
            var selectedButton: Button? = null
            for (ref in sorted) {
                val e = ref.entry
                val langName = LanguageNames.displayName(e.lang)
                // The upstream label often repeats the language name ("English"); only
                // show it as the source when it adds information (e.g. "OpenSubtitles",
                // "English SDH", a release group...).
                val labelNorm = e.label.trim().lowercase()
                val labelIsLang = labelNorm.isEmpty() || labelNorm == e.lang.lowercase() ||
                    labelNorm == langName.lowercase()
                val source = listOfNotNull(
                    e.label.takeIf { !labelIsLang },
                    e.codecs.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                val labelText = if (source.isNotEmpty()) "$langName · $source" else langName
                val before = trackButtons.size
                addRow(labelText, e.selected) {
                    val p = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.index))
                        .build()
                    player.trackSelectionParameters = p
                    dismiss()
                }
                if (e.selected && trackButtons.size > before) selectedButton = trackButtons.last()
            }

            // Delay stepper row.
            val delayRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 14), 0, dp(context, 4))
            }
            val minus = Button(context).apply {
                id = View.generateViewId()
                text = "−0.1s"
                isAllCaps = false
                textSize = 15f
                setOnClickListener {
                    currentDelay = SubtitleDelay.step(currentDelay, -1)
                    onDelayChanged(currentDelay)
                    dismiss(); open(focusDelayStep = 0)
                }
            }
            val delayLabel = TextView(context).apply {
                text = "Subtitle delay  ${SubtitleDelay.label(currentDelay)}"
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(context, 14), 0, dp(context, 14), 0)
            }
            val plus = Button(context).apply {
                id = View.generateViewId()
                text = "+0.1s"
                isAllCaps = false
                textSize = 15f
                setOnClickListener {
                    currentDelay = SubtitleDelay.step(currentDelay, 1)
                    onDelayChanged(currentDelay)
                    dismiss(); open(focusDelayStep = 1)
                }
            }
            // Explicit UP/DOWN chain across the full-width rows and the stepper (the default
            // TV focus search cannot move between full-width list buttons on the TV).
            for ((idx, b) in trackButtons.withIndex()) {
                b.nextFocusUpId = trackButtons[(idx - 1).coerceAtLeast(0)].id
                b.nextFocusDownId = if (idx + 1 < trackButtons.size)
                    trackButtons[idx + 1].id
                else
                    minus.id
            }
            minus.nextFocusUpId = trackButtons.lastOrNull()?.id ?: minus.id
            plus.nextFocusUpId = trackButtons.lastOrNull()?.id ?: plus.id
            minus.nextFocusRightId = plus.id
            minus.nextFocusLeftId = plus.id
            plus.nextFocusLeftId = minus.id
            plus.nextFocusRightId = minus.id
            delayRow.addView(minus)
            delayRow.addView(delayLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            delayRow.addView(plus)
            list.addView(delayRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            scroll.addView(list)
            val dialog = AlertDialog.Builder(context)
                .setTitle("Subtitles")
                .setView(scroll)
                .setNegativeButton("Close", null)
                .create()
            dialogHolder[0] = dialog
            dialog.setOnShowListener {
                // Allow OK to activate focused buttons; focus the selected track when
                // opening, otherwise the first row (or the stepper button after a step).
                when (focusDelayStep) {
                    0 -> minus.requestFocus()
                    1 -> plus.requestFocus()
                    else -> (selectedButton ?: firstButton)?.requestFocus()
                }
            }
            dialog.show()
        }

        open()
        return dialogHolder[0]!!
    }

    /** Audio track panel: language / channels / codec for each audio track. */
    fun showAudioPanel(context: Context, player: Player): AlertDialog {
        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        }
        var firstButton: Button? = null
        val audioButtons = ArrayList<Button>()
        val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)
        val dialogHolder = arrayOfNulls<AlertDialog>(1)
        fun dismiss() { dialogHolder[0]?.dismiss() }

        if (audioGroups.isEmpty()) {
            val tv = TextView(context).apply {
                text = "No selectable audio tracks"
                setTextColor(Color.WHITE)
                setPadding(dp(context, 20), dp(context, 16), dp(context, 20), dp(context, 16))
            }
            list.addView(tv)
        }
        for (group in audioGroups) {
            if (!group.isSupported) continue
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                val parts = ArrayList<String>()
                parts.add(f.language?.takeIf { it.isNotBlank() } ?: "und")
                f.label?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
                if (f.channelCount > 0) parts.add(f.channelCount.toString() + "ch")
                f.codecs?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
                val selected = !disabled && group.isTrackSelected(i)
                val b = makeRowButton(context, parts.joinToString(" · "), selected) {
                    val p = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .addOverride(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                    player.trackSelectionParameters = p
                    dismiss()
                }
                b.id = View.generateViewId()
                if (firstButton == null) firstButton = b
                audioButtons.add(b)
                list.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        // Explicit UP/DOWN chain across the full-width rows (same TV focus-search trap).
        for ((idx, b) in audioButtons.withIndex()) {
            b.nextFocusUpId = audioButtons[(idx - 1).coerceAtLeast(0)].id
            b.nextFocusDownId = audioButtons[(idx + 1).coerceAtMost(audioButtons.size - 1)].id
        }
        scroll.addView(list)
        val dialog = AlertDialog.Builder(context)
            .setTitle("Audio track")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .create()
        dialogHolder[0] = dialog
        dialog.setOnShowListener { firstButton?.requestFocus() }
        dialog.show()
        return dialog
    }

    /**
     * Settings panel (gear). Media3's built-in settings menu lists "Audio track" as well as
     * "Playback speed", which duplicates our dedicated audio-track icon; this panel only
     * exposes playback speed so the soundtrack has a single place in the control bar.
     */
    fun showSettingsPanel(context: Context, player: Player): AlertDialog {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val current = player.playbackParameters.speed
        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        }
        val buttons = ArrayList<Button>()
        val dialogHolder = arrayOfNulls<AlertDialog>(1)
        fun dismiss() { dialogHolder[0]?.dismiss() }

        val header = TextView(context).apply {
            text = "Playback speed"
            textSize = 14f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setPadding(dp(context, 20), dp(context, 4), dp(context, 20), dp(context, 8))
        }
        list.addView(header)

        fun speedLabel(s: Float): String = when (s) {
            0.5f -> "0.5×"
            0.75f -> "0.75×"
            1.0f -> "Normal (1×)"
            1.25f -> "1.25×"
            1.5f -> "1.5×"
            1.75f -> "1.75×"
            2.0f -> "2×"
            else -> "${s}×"
        }
        var selectedButton: Button? = null
        for (s in speeds) {
            val b = makeRowButton(context, speedLabel(s), kotlin.math.abs(s - current) < 0.01f) {
                player.setPlaybackSpeed(s)
                dismiss()
            }
            b.id = View.generateViewId()
            buttons.add(b)
            if (kotlin.math.abs(s - current) < 0.01f) selectedButton = b
            list.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        for ((idx, b) in buttons.withIndex()) {
            b.nextFocusUpId = buttons[(idx - 1).coerceAtLeast(0)].id
            b.nextFocusDownId = buttons[(idx + 1).coerceAtMost(buttons.size - 1)].id
        }
        scroll.addView(list)
        val dialog = AlertDialog.Builder(context)
            .setTitle("Settings")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .create()
        dialogHolder[0] = dialog
        dialog.setOnShowListener { (selectedButton ?: buttons.firstOrNull())?.requestFocus() }
        dialog.show()
        return dialog
    }

    /**
     * Fallback audio-track dialog via Media3's own [TrackSelectionDialogBuilder] (used when
     * the custom list has no entries to show).
     */
    fun showMedia3AudioDialog(context: Context, player: Player) {
        TrackSelectionDialogBuilder(context, "Audio track", player, C.TRACK_TYPE_AUDIO)
            .setShowDisableOption(false)
            .build()
            .show()
    }
}
