package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.download.SegmentMerger
import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.util.FileNames
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.Relevance
import io.github.nursallahh.videofetcher.core.util.Urls
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `tests/VideoFetcher.UnitTests` içindeki C# testlerinin Kotlin karşılıkları ve Android'e özgü ekler. */
class ParserTests {
    private val noHeaders = emptyMap<String, String>()

    // C#: ParseMasterPlaylist_ShouldReturnOrderedVariants
    @Test fun masterPlaylistVariantsOrderedByBandwidth() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=3840x2160,CODECS="hvc1.1.6.L150,mp4a.40.2"
            4k/index.m3u8
        """.trimIndent()
        val r = HlsParser.parse(m3u8, "https://cdn.example.com/hls/master.m3u8", "Test", noHeaders)
        assertTrue(r.isMaster); assertFalse(r.isEncrypted)
        assertEquals(2, r.variants.size)
        assertEquals("3840x2160", r.variants[0].resolution)
        assertEquals("https://cdn.example.com/hls/4k/index.m3u8", r.variants[0].url)
        assertEquals("hvc1.1.6.L150", r.variants[0].videoCodec)
    }

    // C#: ParseMasterPlaylist_ShouldExtractSubtitlesTrack
    @Test fun masterPlaylistSubtitleTrack() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Türkçe",LANGUAGE="tr",URI="subs/tr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,SUBTITLES="subs"
            1080p/index.m3u8
        """.trimIndent()
        val r = HlsParser.parse(m3u8, "https://cdn.example.com/hls/master.m3u8", "Test", noHeaders)
        assertEquals(1, r.subtitles.size)
        assertEquals("tr", r.subtitles[0].language)
        assertEquals("https://cdn.example.com/hls/subs/tr.m3u8", r.subtitles[0].url)
    }

    // Masaüstündeki regex AVERAGE-BANDWIDTH'i BANDWIDTH sanabiliyordu.
    @Test fun averageBandwidthDoesNotShadowBandwidth() {
        val m3u8 = "#EXTM3U\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=500000,BANDWIDTH=900000,RESOLUTION=640x360\nv.m3u8\n"
        val r = HlsParser.parse(m3u8, "https://x.com/m.m3u8", "T", noHeaders)
        assertEquals(900000L, r.variants[0].bandwidthBps)
    }

    @Test fun separateAudioGroupPrefersDefault() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="en",URI="en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="tr",DEFAULT=YES,URI="tr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="a"
            v.m3u8
        """.trimIndent()
        val r = HlsParser.parse(m3u8, "https://x.com/h/m.m3u8", "T", noHeaders)
        assertEquals("https://x.com/h/tr.m3u8", r.variants[0].separateAudioUrl)
    }

    @Test fun aesAndSampleAesAreBlocked() {
        listOf("AES-128", "SAMPLE-AES").forEach { m ->
            val r = HlsParser.parse("#EXTM3U\n#EXT-X-KEY:METHOD=$m,URI=\"k\"\n#EXTINF:2,\na.ts\n", "https://x.com/i.m3u8", "T", noHeaders)
            assertTrue(m, r.isEncrypted); assertEquals(m, r.keyMethod)
        }
        val none = HlsParser.parse("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST", "https://x.com/i.m3u8", "T", noHeaders)
        assertFalse(none.isEncrypted)
    }

    @Test fun mediaPlaylistSegmentsMapAndDuration() {
        val m3u8 = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.004,\ns1.m4s\n#EXTINF:3.5,\ns2.m4s\n#EXT-X-ENDLIST\n"
        val r = HlsParser.parse(m3u8, "https://x.com/p/i.m3u8", "T", noHeaders)
        assertEquals(3, r.segments.size)
        assertEquals("https://x.com/p/init.mp4", r.segments[0].url)
        assertEquals(7.504, r.totalDurationSeconds, 1e-9)
        assertFalse(r.isLive)
    }

    @Test fun byteRangeSegmentsAreParsed() {
        val m3u8 = "#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:1000@0\nall.ts\n#EXTINF:2,\n#EXT-X-BYTERANGE:500\nall.ts\n#EXT-X-ENDLIST\n"
        val r = HlsParser.parse(m3u8, "https://x.com/i.m3u8", "T", noHeaders)
        assertEquals(0L..999L, r.segments[0].byteRange)
        assertEquals(1000L..1499L, r.segments[1].byteRange)
    }

    @Test fun liveWithoutEndlist() {
        val r = HlsParser.parse("#EXTM3U\n#EXTINF:2,\na.ts\n", "https://x.com/i.m3u8", "T", noHeaders)
        assertTrue(r.isLive)
    }

    // C#: ParseDashMpd_ShouldSeparateVideoAndAudioAndDetectDrm
    @Test fun dashSeparatesVideoAudioAndDetectsDrm() {
        val mpd = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" />
                  <Representation id="1" bandwidth="5000000" width="1920" height="1080" codecs="av01.0.08M.08"><BaseURL>video_1080p.mp4</BaseURL></Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/webm" contentType="audio">
                  <Representation id="2" bandwidth="160000" codecs="opus"><BaseURL>audio.webm</BaseURL></Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val r = DashParser.parse(mpd, "https://cdn.example.com/dash/manifest.mpd")
        assertTrue(r.isDrmProtected)
        assertEquals(1, r.videoTracks.size); assertEquals(1, r.audioTracks.size)
        assertEquals("av01.0.08M.08", r.videoTracks[0].codecs)
        assertEquals("https://cdn.example.com/dash/video_1080p.mp4", r.videoTracks[0].url)
        assertTrue(r.videoTracks[0].isSingleFile)
    }

    @Test fun dashSegmentTemplateIsNotSingleFile() {
        val mpd = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4">
            <SegmentTemplate media="v_${'$'}Number${'$'}.m4s" initialization="init.mp4"/>
            <Representation id="1" bandwidth="1" width="1" height="1"/></AdaptationSet></Period></MPD>"""
        val r = DashParser.parse(mpd, "https://x.com/m.mpd")
        assertFalse(r.videoTracks[0].isSingleFile)
    }

    @Test fun dashRejectsDoctypeEntities() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE MPD [<!ENTITY x SYSTEM "file:///etc/passwd">]><MPD><Period><BaseURL>&x;</BaseURL></Period></MPD>"""
        val thrown = runCatching { DashParser.parse(xxe, "https://x.com/m.mpd") }.exceptionOrNull()
        assertTrue("DOCTYPE reddedilmeli", thrown != null)
    }

    // C#: FindMpegTsSyncOffset_ShouldSkipFakeImageHeader
    @Test fun tsSyncOffsetSkipsFakeHeader() {
        val buf = ByteArray(600)
        buf[0] = 0x89.toByte(); buf[1] = 0x50; buf[2] = 0x4E; buf[3] = 0x47
        buf[20] = 0x47; buf[20 + 188] = 0x47; buf[20 + 376] = 0x47
        assertEquals(20, SegmentMerger.findMpegTsSyncOffset(buf, buf.size))
    }

    @Test fun classifierAndInputNormalization() {
        assertEquals(StreamProtocol.Hls, MediaClassifier.classify("https://a.com/x/master.m3u8?token=1"))
        assertEquals(StreamProtocol.Dash, MediaClassifier.classify("https://a.com/m.mpd"))
        assertEquals(StreamProtocol.DirectFile, MediaClassifier.classify("https://a.com/v.mp4"))
        assertNull(MediaClassifier.classify("https://a.com/seg1.ts"))
        assertEquals(StreamProtocol.DirectFile, MediaClassifier.classify("https://a.com/stream", "video/mp4"))
        assertTrue(MediaClassifier.isSubtitle("https://a.com/tr.vtt?x=1"))
        assertEquals("https://ornek.com/a", MediaClassifier.normalizeUserInput("  ornek.com/a "))
        assertNull(MediaClassifier.normalizeUserInput("kedi videosu"))
        assertNull(MediaClassifier.normalizeUserInput(""))
        assertTrue(MediaClassifier.isBlockedAdHost("securepubads.g.doubleclick.net"))
        assertFalse(MediaClassifier.isBlockedAdHost("cdn.example.com"))
    }

    @Test fun fileNamesKeepTurkishAndStripInvalid() {
        assertEquals("Çılgın Şöför_ Bölüm 1", FileNames.sanitize("Çılgın Şöför: Bölüm 1"))
        assertEquals("a_b_c", FileNames.sanitize("a/b\\c"))
        assertEquals("video", FileNames.sanitize("  ...  "))
        assertEquals("video", FileNames.sanitize("CON"))
        assertTrue(FileNames.sanitize("ğ".repeat(200)).toByteArray().size <= 120)
        assertEquals("Film_720p_235959.mp4", FileNames.buildOutputName("Film", "1280x720", "235959", "mp4"))
        val existing = setOf("a.mp4", "a (2).mp4")
        assertEquals("a (3).mp4", FileNames.uniqueName("a.mp4") { it in existing })
        assertEquals("b.mp4", FileNames.uniqueName("b.mp4") { it in existing })
    }

    @Test fun relevanceAndLabelsMatchDesktop() {
        assertEquals(100, Relevance.score(2400.0, 5_000_000, "https://cdn/x/1080/index.m3u8", "1920x1080"))
        assertTrue(Relevance.score(30.0, null, "https://ads.example/preroll/ad.m3u8") < 40)
        assertEquals("S01E05 Dizi Adı", Relevance.displayTitle("1. Sezon 5. Bölüm Dizi Adı izle | Site"))
        assertEquals("1080p Full HD", Relevance.qualityLabel("1920x1080", "", "Hls"))
        assertEquals("720p HD", Relevance.qualityLabel("HLS", "https://c/v/720p/index.m3u8", "Hls"))
        assertEquals("Otomatik (HLS)", Relevance.qualityLabel("HLS", "https://c/v/index.m3u8", "Hls"))
    }

    @Test fun redactionHidesQueryTokens() {
        val r = Urls.redact("https://cdn.example.com/v/master.m3u8?token=SECRET&sig=abc")
        assertFalse(r.contains("SECRET")); assertTrue(r.startsWith("https://cdn.example.com/"))
    }
}
