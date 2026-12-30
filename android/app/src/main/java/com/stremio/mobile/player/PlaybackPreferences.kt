package com.stremio.mobile.player

/**
 * Pure-Kotlin playback helpers for the native player (unit-testable, no Android deps).
 *
 *  - [StreamRanker]: picks the "best" stream from a candidate list according to the user's
 *    preferences (max resolution, HDR/bitrate, audio language). Defaults aim for 2160p/4K.
 *  - [SubtitleDelay]: the subtitle delay (drift) offset, in milliseconds, applied to cues.
 */
data class PlaybackPreferences(
    /** Highest preferred resolution height (e.g. 2160 = 4K). Lower-quality streams rank lower. */
    val maxResolutionHeight: Int = 2160,
    /** Preferred audio language code ("en", "he", ...) or "" for no preference. */
    val preferredAudioLanguage: String = "",
    /** Whether HDR/DV streams are preferred at equal resolution. */
    val preferHdr: Boolean = true,
) {
    companion object {
        /** 2160p/4K default, no audio-language preference. */
        val DEFAULT = PlaybackPreferences()
    }
}

data class StreamCandidate(
    val name: String,
    val url: String,
    /** Resolution height in pixels (2160 = 4K); 0 when unknown. */
    val height: Int = 0,
    /** Whether the stream is HDR / Dolby Vision. */
    val hdr: Boolean = false,
    /** Audio languages advertised by the stream (lowercase codes like "en", "he"). */
    val audioLanguages: List<String> = emptyList(),
    /** Advertised bitrate in kbps (0 unknown). */
    val bitrateKbps: Int = 0,
    /** Provider/addon label, used for tie-breaking only. */
    val source: String = "",
)

object StreamRanker {
    private val RES_2160 = Regex("\\b(2160p?|4k|uhd)\\b")
    private val RES_1440 = Regex("\\b(1440p?|2k)\\b")
    private val RES_1080 = Regex("\\b(1080p?)\\b")
    private val RES_720 = Regex("\\b(720p?)\\b")
    private val RES_480 = Regex("\\b(480p?|sd)\\b")
    private val HDR_RE = Regex("\\b(hdr|hdr10|hdr10\\+|dv|dolby\\s*vision)\\b")
    private val BITRATE_RE = Regex("\\b(\\d{3,5})\\s*(?:kbps|kb/s|kbit)\\b")

    private val LANG_WORDS = mapOf(
        "english" to "en", "hebrew" to "he", "russian" to "ru", "spanish" to "es",
        "french" to "fr", "german" to "de", "italian" to "it", "arabic" to "ar",
        "portuguese" to "pt", "greek" to "el", "ukrainian" to "uk", "hindi" to "hi",
        "japanese" to "ja", "korean" to "ko", "chinese" to "zh",
    )
    private val LANG_CODES = listOf("en", "he", "ru", "es", "fr", "de", "ar", "pt", "multi")

    /**
     * Parses resolution / HDR / audio-language hints out of a stream name or description the
     * way stremio addons typically write them ("2160p", "4K", "HDR", "DV", "Dolby Vision",
     * "English", "Hebrew", "5.1", ...). Conservative: unknown values stay 0 / empty.
     */
    fun parseCandidate(name: String, url: String, description: String = "", source: String = ""): StreamCandidate {
        val lower = "$name $description".lowercase()
        val height = when {
            RES_2160.containsMatchIn(lower) -> 2160
            RES_1440.containsMatchIn(lower) -> 1440
            RES_1080.containsMatchIn(lower) -> 1080
            RES_720.containsMatchIn(lower) -> 720
            RES_480.containsMatchIn(lower) -> 480
            else -> 0
        }
        val hdr = HDR_RE.containsMatchIn(lower)
        val langs = ArrayList<String>()
        for ((word, code) in LANG_WORDS) {
            if (Regex("\\b$word\\b").containsMatchIn(lower) && !langs.contains(code)) langs.add(code)
        }
        for (code in LANG_CODES) {
            if (Regex("\\b$code\\b").containsMatchIn(lower) && !langs.contains(code)) langs.add(code)
        }
        val bitrate = BITRATE_RE.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return StreamCandidate(
            name = name,
            url = url,
            height = height,
            hdr = hdr,
            audioLanguages = langs,
            bitrateKbps = bitrate,
            source = source,
        )
    }

    /**
     * Ranks [candidates] best-first. Ordering is deterministic:
     *  1. audio-language match with the preference (matched > unknown > mismatch),
     *  2. resolution (closest to, and not above, maxResolutionHeight preferred),
     *  3. HDR preference (if enabled),
     *  4. higher bitrate,
     *  5. original order (stable sort keeps the addon's own ranking on full ties).
     */
    fun rank(candidates: List<StreamCandidate>, prefs: PlaybackPreferences = PlaybackPreferences.DEFAULT): List<StreamCandidate> {
        val preferred = prefs.preferredAudioLanguage.lowercase().trim()
        fun audioScore(c: StreamCandidate): Int = when {
            preferred.isEmpty() -> 0
            c.audioLanguages.any { it == preferred } -> 2
            c.audioLanguages.isEmpty() -> 1
            else -> 0
        }
        fun resScore(c: StreamCandidate): Int = when {
            c.height <= 0 -> 0
            c.height <= prefs.maxResolutionHeight -> c.height
            // Above the preference: penalise so that in-range streams win.
            else -> prefs.maxResolutionHeight - (c.height - prefs.maxResolutionHeight) * 10
        }
        return candidates.sortedWith(
            compareByDescending<StreamCandidate> { audioScore(it) }
                .thenByDescending { resScore(it) }
                .thenByDescending { if (prefs.preferHdr) it.hdr else false }
                .thenByDescending { it.bitrateKbps },
        )
    }

    /** Convenience: the best candidate, or null when the list is empty. */
    fun best(candidates: List<StreamCandidate>, prefs: PlaybackPreferences = PlaybackPreferences.DEFAULT): StreamCandidate? =
        rank(candidates, prefs).firstOrNull()
}

/**
 * Subtitle delay (drift) in milliseconds: positive shifts subtitles later, negative earlier.
 * Cue presentation timestamps are in microseconds, hence the unit helper.
 */
object SubtitleDelay {
    const val STEP_MS = 100L
    const val MIN_MS = -10_000L
    const val MAX_MS = 10_000L

    /** Clamp a delay to the supported range and round it to a multiple of [STEP_MS]. */
    fun clamp(ms: Long): Long {
        val rounded = Math.round(ms.toDouble() / STEP_MS) * STEP_MS
        return rounded.coerceIn(MIN_MS, MAX_MS)
    }

    fun step(currentMs: Long, deltaSteps: Int): Long = clamp(currentMs + deltaSteps * STEP_MS)

    /** Offset in microseconds to apply to a cue's presentation time. */
    fun offsetUs(ms: Long): Long = clamp(ms) * 1000L

    /** A cue presented at [presentationTimeUs] with [delayMs] should be shown at this time. */
    fun shiftedPresentationTimeUs(presentationTimeUs: Long, delayMs: Long): Long =
        presentationTimeUs + offsetUs(delayMs)

    /** Human label like "+0.3s" / "-1.2s". */
    fun label(ms: Long): String {
        val v = clamp(ms)
        val sign = if (v >= 0) "+" else "-"
        val abs = Math.abs(v)
        return sign + (abs / 1000) + "." + ((abs % 1000) / 100) + "s"
    }
}

/**
 * Display names for subtitle/audio language codes, and the ordering used by the
 * native player's subtitle list ("sorted by language, then by source").
 */
object LanguageNames {
    private val NAMES = mapOf(
        "en" to "English", "he" to "Hebrew", "iw" to "Hebrew", "ar" to "Arabic",
        "ru" to "Russian", "es" to "Spanish", "fr" to "French", "de" to "German",
        "it" to "Italian", "pt" to "Portuguese", "el" to "Greek", "tr" to "Turkish",
        "pl" to "Polish", "uk" to "Ukrainian", "nl" to "Dutch", "cs" to "Czech",
        "sv" to "Swedish", "no" to "Norwegian", "nb" to "Norwegian", "da" to "Danish",
        "fi" to "Finnish", "ro" to "Romanian", "hu" to "Hungarian", "bg" to "Bulgarian",
        "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese", "hi" to "Hindi",
        "th" to "Thai", "vi" to "Vietnamese", "id" to "Indonesian", "fa" to "Persian",
        "multi" to "Multi", "und" to "Undetermined",
    )

    /** Full English name for a language code; unknown codes fall back to the upper-cased code. */
    fun displayName(code: String?): String {
        val c = (code ?: "").trim().lowercase().substringBefore('-')
        if (c.isEmpty()) return NAMES["und"]!!
        return NAMES[c] ?: c.uppercase()
    }

    /** Sort key: alphabetically by display name, with "Undetermined"/unknown languages last. */
    fun sortKey(code: String?): String {
        val c = (code ?: "").trim().lowercase()
        return if (c.isEmpty() || c == "und") "\uFFFF" else displayName(c).lowercase()
    }
}

/** A subtitle row before Android track selection is attached (pure, unit-testable). */
data class SubtitleEntry(
    val lang: String,
    val label: String,
    val codecs: String,
    val selected: Boolean,
    val order: Int,
)

/** Orders subtitle entries: by language display name, then by source label, then original order. */
object SubtitleListOrder {
    fun sort(entries: List<SubtitleEntry>): List<SubtitleEntry> =
        entries.sortedWith(
            compareBy<SubtitleEntry> { LanguageNames.sortKey(it.lang) }
                .thenBy { it.label.lowercase() }
                .thenBy { it.order },
        )
}
