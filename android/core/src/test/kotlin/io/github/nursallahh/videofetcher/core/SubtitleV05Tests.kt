package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.pipeline.EmbeddedSubtitleReader
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import io.github.nursallahh.videofetcher.core.util.Subtitles
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 0.5: DASH metin izleri, internetten altyazı (ayrıştırma, zip/kodlama), gömülü altyazı yedeği. */
class SubtitleV05Tests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)

    @Before fun setUp() { server = TestServer(Fixtures.root); work = Files.createTempDirectory("vf-v05").toFile() }
    @After fun tearDown() { server.close(); work.deleteRecursively() }

    @Test fun titleParsing() {
        assertEquals(OnlineSubtitles.Query("Breaking Bad", 2, 7), OnlineSubtitles.parse("Breaking Bad 2. Sezon 7. Bölüm İzle | DiziSitesi"))
        assertEquals(OnlineSubtitles.Query("Dark", 1, 3), OnlineSubtitles.parse("Dark S01E03 Türkçe Altyazılı"))
        assertEquals(OnlineSubtitles.Query("Frieren", 1, 12), OnlineSubtitles.parse("Frieren 12. Bölüm - AnimeSitesi"))
        assertEquals(OnlineSubtitles.Query("Inception", null, null), OnlineSubtitles.parse("Inception Full HD İzle"))
    }

    @Test fun turkishWindows1254IsDecoded() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nŞimdi gidiyoruz, ığdır\n"
        assertEquals(text, OnlineSubtitles.decode(text.toByteArray(charset("windows-1254")), "tr"))
        assertEquals(text, OnlineSubtitles.decode(text.toByteArray(Charsets.UTF_8), "tr"))
    }

    @Test fun zippedSubtitleIsUnpacked() {
        val srt = "1\n00:00:01,000 --> 00:00:02,500\nMerhaba dünya\n"
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z -> z.putNextEntry(ZipEntry("readme.txt")); z.write("x".toByteArray()); z.putNextEntry(ZipEntry("ep.srt")); z.write(srt.toByteArray(charset("windows-1254"))) }
        val f = File(Fixtures.root, "sub.zip").apply { writeBytes(bos.toByteArray()) }
        try {
            val text = OnlineSubtitles(http).download(SubtitleTrack("tr", "x", server.url("sub.zip"), "online"))
            assertEquals("Merhaba dünya", Subtitles.parse(text).single().text)
        } finally { f.delete() }
    }

    @Test fun dashTextAdaptationSetBecomesSubtitle() {
        val mpd = """<?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S"><Period>
              <AdaptationSet mimeType="video/mp4"><Representation id="v" bandwidth="1000" width="640" height="360"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet>
              <AdaptationSet contentType="text" mimeType="text/vtt" lang="tr"><Label>Türkçe</Label><Representation id="s"><BaseURL>tr.vtt</BaseURL></Representation></AdaptationSet>
            </Period></MPD>"""
        val m = DashParser.parse(mpd, "https://x.com/a/manifest.mpd")
        assertEquals(1, m.videoTracks.size)
        val s = m.subtitles.single()
        assertEquals("tr", s.language); assertEquals("https://x.com/a/tr.vtt", s.url); assertEquals("Türkçe", s.name)
    }

    @Test fun embeddedSubtitleUsedWhenPageHasNone() = runBlocking {
        val reader = object : EmbeddedSubtitleReader {
            override fun read(file: File) = (1..5).map { Subtitles.Cue(it * 1000L, it * 1000L + 900, "Gömülü satır $it") }
            override fun readTracks(file: File) = listOf("tur" to read(file))
        }
        val c = MediaCandidate("t", server.url("media/big.mp4"), "Örnek", StreamProtocol.DirectFile)
        val res = DownloadPipeline(http, FfmpegRemuxer(), embedded = reader).run(c, File(work, "job"), { }, DownloadOptions(resumable = false, subtitleLang = "tr"))
        assertTrue(res.subtitleFile!!.readText().contains("Gömülü satır"))
        // Yedek yoksa ve internet araması kapalıysa altyazısız kalır
        val res2 = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job2"), { }, DownloadOptions(resumable = false))
        assertNull(res2.subtitleFile)
    }
}

class NamerTests {
    private fun g(t: String?, og: String? = null, h1: String? = null, url: String? = null) = io.github.nursallahh.videofetcher.core.util.MediaNamer.guess(t, og, h1, url)

    @Test fun siteNameIsDroppedAndEpisodeFound() {
        val n = g("AnimeciX - Anime Bilgi ve Paylaşım Platformu", h1 = "One Piece 1050. Bölüm", url = "https://animecix.tv/titles/1/one-piece/season/1/episode/1050")
        assertEquals("One Piece - S01E1050", n.display())
        assertEquals("One Piece/Sezon 01", n.folder())
    }

    @Test fun turkishSeasonEpisodeTitle() {
        assertEquals("Breaking Bad - S02E07", g("Breaking Bad 2. Sezon 7. Bölüm İzle | DiziSitesi", url = "https://dizisitesi.com/x").display())
    }

    @Test fun slugUsedWhenTitlesAreGeneric() {
        assertEquals("Kurulus Osman - S01E12", g("FilmSitesi - Ana Sayfa", url = "https://filmsitesi.com/izle/kurulus-osman-12-bolum").display())
    }

    @Test fun movieWithYear() {
        val n = g("Inception (2010) Türkçe Altyazılı Full HD İzle - FilmSitesi", url = "https://filmsitesi.com/inception")
        assertEquals("Inception (2010)", n.display()); assertNull(n.folder())
    }

    @Test fun parseOwnDisplay() {
        val n = io.github.nursallahh.videofetcher.core.util.MediaNamer.parse("Dark - S01E03 - Gestern und Heute")
        assertEquals("Dark", n.title); assertEquals(3, n.episode); assertEquals("Gestern und Heute", n.episodeTitle)
    }
}
