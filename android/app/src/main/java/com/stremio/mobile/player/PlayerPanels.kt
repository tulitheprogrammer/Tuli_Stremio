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

        fun rebuildDialog(): AlertDialog {
            val scroll = ScrollView(context)
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
            }
            val dialogHolder = arrayOfNulls<AlertDialog>(1)

            fun dismiss() { dialogHolder[0]?.dismiss() }

            // Text track groups (embedded + sideloaded subtitle configurations).
            val textGroups: List<Tracks.Group> = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

            var firstButton: Button? = null

            fun addRow(label: String, selected: Boolean, onClick: () -> Unit) {
                val b = makeRowButton(context, label, selected, onClick)
                if (firstButton == null) firstButton = b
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

            for (group in textGroups) {
                if (!group.isSupported) continue
                for (i in 0 until group.length) {
                    val format = group.getTrackFormat(i)
                    val lang = format.language?.takeIf { it.isNotBlank() } ?: "und"
                    val labelText = listOfNotNull(
                        lang,
                        format.label?.takeIf { it.isNotBlank() },
                        format.codecs?.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    val selected = !textDisabled && group.isTrackSelected(i)
                    addRow(labelText, selected) {
                        val p = player.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .addOverride(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        player.trackSelectionParameters = p
                        dismiss()
                    }
                }
            }

            // Delay stepper row.
            val delayRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 14), 0, dp(context, 4))
            }
            val minus = Button(context).apply {
                text = "−0.1s"
                isAllCaps = false
                textSize = 15f
                setOnClickListener {
                    currentDelay = SubtitleDelay.step(currentDelay, -1)
                    onDelayChanged(currentDelay)
                    dismiss(); dialogHolder[0] = rebuildDialog()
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
                text = "+0.1s"
                isAllCaps = false
                textSize = 15f
                setOnClickListener {
                    currentDelay = SubtitleDelay.step(currentDelay, 1)
                    onDelayChanged(currentDelay)
                    dismiss(); dialogHolder[0] = rebuildDialog()
                }
            }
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
                // Allow OK to activate focused buttons and give first row initial focus.
                firstButton?.requestFocus()
            }
            return dialog
        }

        val dialog = rebuildDialog()
        dialog.show()
        return dialog
    }

    /** Audio track panel: language / channels / codec for each audio track. */
    fun showAudioPanel(context: Context, player: Player): AlertDialog {
        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        }
        var firstButton: Button? = null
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
                if (firstButton == null) firstButton = b
                list.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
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
