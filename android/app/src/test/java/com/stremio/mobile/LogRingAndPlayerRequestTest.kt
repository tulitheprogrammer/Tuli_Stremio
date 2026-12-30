package com.stremio.mobile

import com.stremio.mobile.player.NativePlayerActivity
import com.stremio.mobile.player.PlaybackRequest
import com.stremio.mobile.player.SubtitleTrack
import com.stremio.mobile.server.LogRing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRingAndPlayerRequestTest {

    @Test
    fun ringBoundsCapacityAndDropsOldest() {
        val ring = LogRing(capacity = 3, maxLineLength = 64)
        repeat(10) { ring.append("line-$it") }
        assertEquals(listOf("line-7", "line-8", "line-9"), ring.snapshot())
        assertEquals(listOf("line-8", "line-9"), ring.tail(2))
        assertEquals(emptyList<String>(), ring.tail(0))
        ring.clear()
        assertTrue(ring.snapshot().isEmpty())
    }

    @Test
    fun ringSanitizesAnsiControlCharsAndLength() {
        val ring = LogRing(capacity = 5, maxLineLength = 10)
        ring.append("\u001B[31mred\u001B[0m\r\n")
        ring.append("a\u0000b\u0007c" + "x".repeat(50))
        val snap = ring.snapshot()
        assertEquals("red", snap[0])
        assertTrue(snap[1].startsWith("abc"))
        assertEquals(10 + 1, snap[1].length) // capped + ellipsis
    }

    @Test
    fun subtitleMimeGuessing() {
        assertEquals("text/vtt", SubtitleTrack.guessSubtitleMime("http://127.0.0.1:11470/sub.vtt"))
        assertEquals("application/x-subrip", SubtitleTrack.guessSubtitleMime("http://127.0.0.1:11470/sub.SRT?token=1"))
        assertEquals("text/x-ssa", SubtitleTrack.guessSubtitleMime("https://x.example/a.ass"))
        assertEquals("application/ttml+xml", SubtitleTrack.guessSubtitleMime("https://x.example/a.ttml"))
        assertEquals("application/x-subrip", SubtitleTrack.guessSubtitleMime("https://x.example/unknown"))
    }

    @Test
    fun playbackRequestDefaultsAreInert() {
        val req = PlaybackRequest(url = "http://127.0.0.1:11470/abc/0")
        assertEquals("", req.title)
        assertEquals(0L, req.startPositionMs)
        assertTrue(req.subtitles.isEmpty())
    }

    @Test
    fun subtitlesJsonRoundTrip() {
        val subs = listOf(
            SubtitleTrack("http://127.0.0.1:11470/sub.vtt", "en", "English"),
            SubtitleTrack("https://x.example/he.srt", "he", "Hebrew"),
        )
        val json = NativePlayerActivity.subtitlesToJson(subs)
        val back = NativePlayerActivity.subtitlesFromJson(json)
        assertEquals(listOf("en", "he"), back.map { it.language })
        assertEquals(listOf("http://127.0.0.1:11470/sub.vtt", "https://x.example/he.srt"), back.map { it.url })
        assertEquals(listOf("text/vtt", "application/x-subrip"), back.map { it.mimeType })
        assertTrue(NativePlayerActivity.subtitlesFromJson(null).isEmpty())
        assertTrue(NativePlayerActivity.subtitlesFromJson("not json").isEmpty())
    }
}
