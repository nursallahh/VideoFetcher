package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import io.github.nursallahh.videofetcher.core.util.SubtitleFetcher
import io.github.nursallahh.videofetcher.core.util.SubtitleGuesser
import io.github.nursallahh.videofetcher.core.util.Subtitles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 0.11: oynatıcının yüklemediği site altyazısını tahmin, bölüm eşleme, süre denetimi, sezon paketinden doğru bölüm. */
class SubtitleV011Tests {
    private val root = File(System.getProperty("java.io.tmpdir"), "sub011-" + System.nanoTime()).apply { mkdirs() }
    private val server = TestServer(root)
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)
    @After fun close() { server.close(); root.deleteRecursively() }

    private fun t(i: Int, add: Int = 0) = "00:00:%02d,%03d".format(i * 2, add)
    private val trText = (1..12).joinToString("\n\n") { "$it\n${t(it)} --> ${t(it, 900)}\nBu bir deneme ve ben de seni çok iyi biliyorum, değil mi? Şimdi ne yapacağız $it" }
    private val enText = (1..12).joinToString("\n\n") { "$it\n${t(it)} --> ${t(it, 900)}\nI know you are right and this is what we have to do, okay $it" }

    private fun put(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    @Test fun candidates_diziyouStyle() {
        val c = SubtitleGuesser.candidates("https://storage.example.co/episodes/48213/play.m3u8?t=abc", "tr")
        assertEquals("https://storage.example.co/subtitles/48213/tr.vtt", c.first())
        assertTrue(c.contains("https://storage.example.co/episodes/48213/tr.vtt"))
        assertTrue(c.size <= SubtitleGuesser.MAX)
        // Kalite klasörü bir üst klasöre çıkar
        val q = SubtitleGuesser.candidates("https://cdn.x/video/abc/1080p/index.m3u8", "en")
        assertTrue(q.toString(), q.contains("https://cdn.x/subtitles/abc/en.vtt"))
    }

    @Test fun guesser_findsUnloadedTrack_andCheckesLanguage() {
        put("episodes/77/play.m3u8", "#EXTM3U\n")
        put("subtitles/77/tr.vtt", "WEBVTT\n\n" + trText.replace(",", "."))
        put("subtitles/77/en.vtt", "WEBVTT\n\n" + enText.replace(",", "."))
        val g = SubtitleGuesser(http)
        val tr = g.find(server.url("episodes/77/play.m3u8"), emptyMap(), "tr")
        assertNotNull(tr); assertTrue(tr!!.url.endsWith("/subtitles/77/tr.vtt"))
        val en = g.find(server.url("episodes/77/play.m3u8"), emptyMap(), "en")
        assertTrue(en!!.url.endsWith("/subtitles/77/en.vtt"))
        assertNull(g.find(server.url("episodes/99/play.m3u8"), emptyMap(), "tr"))

        // Çözücü: sitede hiç iz yokken de "Sitenin altyazısı" bulunur
        val cand = MediaCandidate("x", server.url("episodes/77/play.m3u8"), "Dizi 1. Sezon 3. Bölüm", StreamProtocol.Hls)
        val r = SubtitleResolver(SubtitleFetcher(http), null, OnlineSubtitles(http), g).site(cand, "tr")
        assertEquals(12, r!!.cues.size)
    }

    @Test fun guesser_rejectsWrongLanguageFile() {
        put("episodes/5/play.m3u8", "#EXTM3U\n")
        put("subtitles/5/tr.vtt", "WEBVTT\n\n" + enText.replace(",", ".")) // adı tr ama içi İngilizce
        assertNull(SubtitleGuesser(http).find(server.url("episodes/5/play.m3u8"), emptyMap(), "tr"))
    }

    @Test fun parse_yearAndEpisode() {
        val q = OnlineSubtitles.parse("Final Table (2026) 1. Sezon 3. Bölüm izle | diziyou")
        assertEquals("Final Table", q.title); assertEquals(1, q.season); assertEquals(3, q.episode); assertEquals(2026, q.year)
        assertEquals(2 to 7, OnlineSubtitles.seOf("Show.S02E07.1080p.WEB"))
        assertEquals(null to null, OnlineSubtitles.seOf("Movie.2019.1080p"))
    }

    @Test fun durationCheck_rejectsOtherEpisodeOrShow() {
        fun cues(endSec: Int) = listOf(Subtitles.Cue(1000, 2000, "a"), Subtitles.Cue(endSec * 1000L - 2000, endSec * 1000L, "b"))
        assertTrue(SubtitleResolver.fitsDuration(cues(2500), 2600.0))
        assertFalse("çok uzun", SubtitleResolver.fitsDuration(cues(3600), 2600.0))
        assertFalse("çok kısa", SubtitleResolver.fitsDuration(cues(900), 2600.0))
        assertTrue("süre bilinmiyor", SubtitleResolver.fitsDuration(cues(900), 0.0))
    }

    @Test fun seasonPack_picksRightEpisodeFromZip() {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            for (e in 1..4) { z.putNextEntry(ZipEntry("Show.S01E0$e.srt")); z.write(trText.replace("Şimdi ne yapacağız", "Bölüm$e Şimdi ne yapacağız").toByteArray()); z.closeEntry() }
        }
        File(root, "pack.zip").writeBytes(bos.toByteArray())
        val text = OnlineSubtitles(http).download(SubtitleTrack("tr", "SubDL · Show S01", server.url("pack.zip") + "#ep=S01E03", "online"))
        assertTrue(text.contains("Bölüm3")); assertFalse(text.contains("Bölüm1"))
    }
}
