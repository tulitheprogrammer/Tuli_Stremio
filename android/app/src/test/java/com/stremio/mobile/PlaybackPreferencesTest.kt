package com.stremio.mobile

import com.stremio.mobile.player.PlaybackPreferences
import com.stremio.mobile.player.StreamCandidate
import com.stremio.mobile.player.StreamRanker
import com.stremio.mobile.player.SubtitleDelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPreferencesTest {

    @Test
    fun parsesResolutionHdrLanguageAndBitrate() {
        val c = StreamRanker.parseCandidate(
            name = "Comet 2160p HDR",
            url = "https://x.example/a.mkv",
            description = "English DTS 1200 kbps",
        )
        assertEquals(2160, c.height)
        assertTrue(c.hdr)
        assertEquals(listOf("en"), c.audioLanguages)
        assertEquals(1200, c.bitrateKbps)
    }

    @Test
    fun parses4kUhdAndHebrew() {
        val c = StreamRanker.parseCandidate("UHD 4K", "https://x/y", "Hebrew · Multi")
        assertEquals(2160, c.height)
        assertTrue(c.audioLanguages.contains("he"))
        assertTrue(c.audioLanguages.contains("multi"))
    }

    @Test
    fun unknownHintsStayZero() {
        val c = StreamRanker.parseCandidate("Some stream", "https://x/z", "")
        assertEquals(0, c.height)
        assertTrue(c.audioLanguages.isEmpty())
        assertEquals(0, c.bitrateKbps)
    }

    @Test
    fun ranks2160Over1080ByDefault() {
        val a = StreamCandidate("1080p", "u1", height = 1080)
        val b = StreamCandidate("2160p", "u2", height = 2160)
        val c = StreamCandidate("720p", "u3", height = 720)
        assertEquals(listOf("u2", "u1", "u3"), StreamRanker.rank(listOf(a, b, c)).map { it.url })
    }

    @Test
    fun doesNotPickAbovePreferenceWhenInRangeExists() {
        val a = StreamCandidate("4k", "u1", height = 2160)
        val b = StreamCandidate("8k", "u2", height = 4320)
        val ranked = StreamRanker.rank(listOf(b, a), PlaybackPreferences(maxResolutionHeight = 2160))
        assertEquals("u1", ranked.first().url)
    }

    @Test
    fun prefersAudioLanguageMatchFirst() {
        val he = StreamCandidate("2160p", "he", height = 2160, audioLanguages = listOf("he"))
        val en = StreamCandidate("2160p HDR", "en", height = 2160, hdr = true, audioLanguages = listOf("en"))
        val ranked = StreamRanker.rank(listOf(en, he), PlaybackPreferences(preferredAudioLanguage = "he"))
        assertEquals("he", ranked.first().url)
    }

    @Test
    fun prefersHdrThenBitrateOnTies() {
        val plain = StreamCandidate("2160p", "plain", height = 2160)
        val hdr = StreamCandidate("2160p HDR", "hdr", height = 2160, hdr = true)
        val hdrHigh = StreamCandidate("2160p HDR", "hdrHigh", height = 2160, hdr = true, bitrateKbps = 2000)
        assertEquals("hdrHigh", StreamRanker.best(listOf(plain, hdr, hdrHigh))!!.url)
    }

    @Test
    fun stableOnFullTies() {
        val a = StreamCandidate("a", "u1", height = 1080)
        val b = StreamCandidate("b", "u2", height = 1080)
        assertEquals(listOf("u1", "u2"), StreamRanker.rank(listOf(a, b)).map { it.url })
        assertNull(StreamRanker.best(emptyList()))
    }

    @Test
    fun subtitleDelayClampsRoundsAndShifts() {
        assertEquals(0L, SubtitleDelay.clamp(0))
        assertEquals(100L, SubtitleDelay.clamp(120))
        assertEquals(-100L, SubtitleDelay.clamp(-120))
        assertEquals(SubtitleDelay.MAX_MS, SubtitleDelay.clamp(99_999))
        assertEquals(SubtitleDelay.MIN_MS, SubtitleDelay.clamp(-99_999))
        assertEquals(300L, SubtitleDelay.step(200, 1))
        assertEquals(0L, SubtitleDelay.step(100, -1))
        assertEquals(100_000L, SubtitleDelay.offsetUs(100))
        assertEquals(1_500_000L, SubtitleDelay.shiftedPresentationTimeUs(1_000_000, 500))
        assertEquals("+0.3s", SubtitleDelay.label(300))
        assertEquals("-1.2s", SubtitleDelay.label(-1200))
    }

    @Test
    fun shiftCuesWithTimingMovesStartAndClampsAtZero() {
        val cues = com.google.common.collect.ImmutableList.of(
            androidx.media3.common.text.Cue.Builder().setText("hi").build(),
        )
        val base = androidx.media3.extractor.text.CuesWithTiming(cues, 1_000_000L, 2_000_000L)
        val later = com.stremio.mobile.player.shiftCuesWithTiming(base, 500_000L)
        assertEquals(1_500_000L, later.startTimeUs)
        assertEquals(2_000_000L, later.durationUs)
        val same = com.stremio.mobile.player.shiftCuesWithTiming(base, 0L)
        assertEquals(1_000_000L, same.startTimeUs)
        val early = com.stremio.mobile.player.shiftCuesWithTiming(base, -1_500_000L)
        assertEquals(0L, early.startTimeUs)
        assertEquals(1_500_000L, early.durationUs)
        val pastEnd = com.stremio.mobile.player.shiftCuesWithTiming(base, -5_000_000L)
        assertEquals(0L, pastEnd.startTimeUs)
        assertEquals(0L, pastEnd.durationUs)
    }
}

class SubtitleListOrderTest {
    @Test
    fun displayNamesMapCodesAndFallBackToUpperCase() {
        assertEquals("English", com.stremio.mobile.player.LanguageNames.displayName("en"))
        assertEquals("Hebrew", com.stremio.mobile.player.LanguageNames.displayName("he"))
        assertEquals("Hebrew", com.stremio.mobile.player.LanguageNames.displayName("iw"))
        assertEquals("Undetermined", com.stremio.mobile.player.LanguageNames.displayName(""))
        assertEquals("XX", com.stremio.mobile.player.LanguageNames.displayName("xx"))
    }

    @Test
    fun sortsByLanguageThenSourceThenOriginalOrder() {
        fun e(lang: String, label: String, order: Int) =
            com.stremio.mobile.player.SubtitleEntry(lang, label, "", false, order)
        val sorted = com.stremio.mobile.player.SubtitleListOrder.sort(
            listOf(
                e("he", "Hebrew", 0),
                e("en", "OpenSubtitles", 1),
                e("en", "English", 2),
                e("und", "", 3),
                e("fr", "French", 4),
            ),
        )
        assertEquals(listOf("en:English", "en:OpenSubtitles", "fr:French", "he:Hebrew", "und:"), sorted.map { "${it.lang}:${it.label}" })
    }
}
