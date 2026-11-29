package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.download.AdaptiveGate
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.util.Labels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LabelAndSpeedTests {
    private fun c(id: String, url: String, res: String = "", size: Long? = null, audio: Boolean = false, p: StreamProtocol = StreamProtocol.DirectFile) =
        MediaCandidate(id = id, url = url, title = "t", protocol = p, resolution = res, sizeBytes = size, audioOnly = audio)

    @Test fun qualityNamesAreHumanReadable() {
        assertEquals("1080p", Labels.quality(c("a", "https://x/v.mp4", "1920x1080")))
        assertEquals("720p", Labels.quality(c("a", "https://x/720p/index.m3u8", "HLS", p = StreamProtocol.Hls)))
        assertEquals("Ses", Labels.quality(c("a", "https://x/a.m4a", audio = true)))
        assertEquals("Video", Labels.quality(c("a", "https://x/v.mp4")))
        assertEquals("MP4", Labels.format(c("a", "https://x/v.mp4?token=1")))
        assertEquals("WEBM", Labels.format(c("a", "https://x/v.webm")))
        assertEquals("HLS → MP4", Labels.format(c("a", "https://x/i.m3u8", p = StreamProtocol.Hls)))
        Unit
    }

    @Test fun unknownResolutionsGetDistinctNamesBySize() {
        val m = Labels.qualities(listOf(c("s", "https://x/1.mp4", size = 147), c("l", "https://x/2.mp4", size = 389), c("m", "https://x/3.mp4", size = 243)))
        assertEquals("Yüksek", m["l"]); assertEquals("Orta", m["m"]); assertEquals("Düşük", m["s"])
    }

    @Test fun subtitleNames() {
        assertEquals("Türkçe", Labels.subtitle(SubtitleTrack("tr", "tr", "u", "vtt"), 0))
        assertEquals("Altyazı 2", Labels.subtitle(SubtitleTrack("und", "und", "u", "vtt"), 1))
        assertEquals("Fansub", Labels.subtitle(SubtitleTrack("", "Fansub", "u", "vtt"), 0))
    }

    @Test fun gateRampsUpEvenForSlowLargeChunks() {
        val g = AdaptiveGate(16)
        repeat(30) { g.reportSuccess(6_000) } // 8 MB parça ~6 sn: eski kural bunu "başarı" saymıyordu
        assertEquals(32, g.currentLimit)
        g.reportThrottle()
        assertEquals(16, g.currentLimit)
        val low = AdaptiveGate(1)
        assertTrue(low.currentLimit >= 4)
    }
}
