package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.media.Mp4SubtitleEmbedder
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import io.github.nursallahh.videofetcher.core.util.SubtitleFetcher
import io.github.nursallahh.videofetcher.core.util.SubtitleLang
import io.github.nursallahh.videofetcher.core.util.Subtitles
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 0.6: "Altyazı (und)" ×8 yerine dil seçimi; site → video içi → internet sırası; MP4'e gömme. */
class SubtitleV06Tests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)

    @Before fun setUp() { server = TestServer(Fixtures.root); work = Files.createTempDirectory("vf-v06").toFile() }
    @After fun tearDown() { server.close(); work.deleteRecursively() }

    private fun t(i: Int, extra: Int = 0) = String.format(java.util.Locale.ROOT, "00:00:%02d,%03d", i * 2 / 1 % 60, extra).let { if (i * 2 >= 60) it else it }
    private val trText = (1..12).joinToString("\n\n") { "$it\n${t(it)} --> ${t(it, 900)}\nBu bir deneme ve ben de seni çok iyi biliyorum, değil mi? Şimdi ne yapacağız $it" }
    private val enText = (1..12).joinToString("\n\n") { "$it\n${t(it)} --> ${t(it, 900)}\nI know you are right and this is what we have to do, okay $it" }
    private val thumbText = "WEBVTT\n\n" + (0 until 10).joinToString("\n\n") { "00:00:0$it.000 --> 00:00:0$it.999\nsprite.jpg#xywh=${it * 160},0,160,90" }

    private fun serve(name: String, text: String): String {
        val d = File(Fixtures.root, "subs").apply { mkdirs() }
        File(d, name).writeText(text)
        return server.url("subs/$name")
    }

    @Test fun languageNormalizationAndDetection() {
        assertEquals("tr", SubtitleLang.normalize("tur")); assertEquals("tr", SubtitleLang.normalize("Türkçe"))
        assertEquals("en", SubtitleLang.normalize("English")); assertEquals("en", SubtitleLang.normalize("eng"))
        assertEquals("und", SubtitleLang.normalize("und")); assertEquals("und", SubtitleLang.normalize("Altyazı (und)"))
        assertEquals("tr", SubtitleLang.detect(Subtitles.parse(trText).joinToString(" ") { it.text }))
        assertEquals("en", SubtitleLang.detect(Subtitles.parse(enText).joinToString(" ") { it.text }))
        assertTrue(SubtitleLang.looksLikeThumbnails(thumbText))
    }

    @Test fun eightUndTracksCollapse() {
        // Gerçek sitedeki durum: HLS altyazı segmentleri tek tek yakalanıyor + önizleme resim listesi.
        val segs = (1..6).map { SubtitleTrack("und", "Altyazı (und)", "https://cdn.x.com/subs/tr/seg_$it.vtt", "vtt") }
        val thumbs = SubtitleTrack("und", "Altyazı (und)", "https://cdn.x.com/thumbs/sprite.vtt", "vtt")
        val real = SubtitleTrack("und", "Altyazı (und)", "https://cdn.x.com/film/english.vtt", "vtt")
        val out = SubtitleLang.consolidate(segs + thumbs + real + real)
        assertEquals(listOf(real.url), out.map { it.url })
        assertEquals("en", out.single().language)
    }

    @Test fun siteTrackChosenByContentNotLabel() {
        val c = MediaCandidate("t", "https://x/v.mp4", "Film", StreamProtocol.DirectFile, subtitles = listOf(
            SubtitleTrack("und", "Altyazı (und)", serve("a.vtt", thumbText), "vtt"),
            SubtitleTrack("und", "Altyazı (und)", serve("b.srt", enText), "srt"),
            SubtitleTrack("und", "Altyazı (und)", serve("c.srt", trText), "srt"),
        ))
        val r = SubtitleResolver(SubtitleFetcher(http), null, OnlineSubtitles(http))
        val tr = r.site(c, "tr")!!; assertTrue(tr.cues.first().text.startsWith("Bu bir deneme"))
        val en = r.site(c, "en")!!; assertTrue(en.cues.first().text.startsWith("I know"))
        // Dili "tr" diye işaretlenmiş ama içi İngilizce olan altyazı Türkçe sayılmaz
        val lying = c.copy(subtitles = listOf(SubtitleTrack("tr", "Türkçe", serve("d.srt", enText), "srt")))
        assertNull(r.site(lying, "tr"))
    }

    @Test fun movieHashMatchesReference() {
        // OpenSubtitles referans karması: boyut + ilk/son 64 KB (sıfırlardan oluşan dosyada yalnız boyut kalır)
        val f = File(work, "z.bin").apply { writeBytes(ByteArray(200_000)) }
        assertEquals("%016x".format(200_000L), OnlineSubtitles.movieHash(f))
    }

    private fun probeStreams(f: File): String {
        val p = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=index,codec_type,codec_name:stream_tags=language", "-of", "compact", f.path).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    private fun checkEmbedded(src: File, label: String) {
        val cues = Subtitles.parse(trText)
        val out = File(work, "$label.out.mp4")
        assertTrue("$label: gömülemedi", Mp4SubtitleEmbedder.embed(src, out, cues, "tur", "Türkçe"))
        val streams = probeStreams(out)
        println("MP4[$label] $streams")
        assertTrue("$label: mov_text yok: $streams", streams.contains("codec_name=mov_text"))
        assertTrue("$label: dil yok: $streams", streams.contains("tag:language=tur"))
        assertTrue(streams.contains("codec_name=h264") && streams.contains("codec_name=aac"))
        // Video ve ses bozulmadan çözülebilmeli
        val dec = ProcessBuilder("ffmpeg", "-v", "error", "-i", out.path, "-map", "0:v", "-map", "0:a", "-f", "null", "-").redirectErrorStream(true).start()
        val err = dec.inputStream.bufferedReader().readText(); dec.waitFor()
        assertTrue("$label: çözme hatası: $err", err.isBlank())
        // Altyazı geri okunabilmeli
        val srt = File(work, "$label.srt")
        Ffmpeg.run("-i", out.path, "-map", "0:s:0", srt.path)
        val back = Subtitles.parse(srt.readText())
        assertEquals(cues.size, back.size)
        assertEquals(cues[3].text, back[3].text.replace(Regex("<[^>]+>"), ""))
        assertEquals(cues[3].startMs, back[3].startMs)
    }

    @Test fun embedsIntoMp4WithMoovAtEndAndAtFront() {
        assumeTrue(Ffmpeg.available)
        val sample = File(Fixtures.root, "media/sample.mp4")
        val end = File(work, "end.mp4"); Ffmpeg.run("-i", sample.path, "-c", "copy", end.path)
        val front = File(work, "front.mp4"); Ffmpeg.run("-i", sample.path, "-c", "copy", "-movflags", "+faststart", front.path)
        checkEmbedded(end, "moov-end")
        checkEmbedded(front, "moov-front")
        // Parçalı MP4 desteklenmez: dosyaya dokunmadan false
        val frag = File(work, "frag.mp4"); Ffmpeg.run("-i", sample.path, "-c", "copy", "-movflags", "frag_keyframe+empty_moov", frag.path)
        assertTrue(!Mp4SubtitleEmbedder.embed(frag, File(work, "frag.out.mp4"), Subtitles.parse(trText), "tur"))
    }

    @Test fun embedsInPlaceWithoutCopy() {
        assumeTrue(Ffmpeg.available)
        val sample = File(Fixtures.root, "media/sample.mp4")
        for ((label, flags) in listOf("end" to emptyList(), "front" to listOf("-movflags", "+faststart"))) {
            val f = File(work, "inplace-$label.mp4"); Ffmpeg.run("-i", sample.path, "-c", "copy", *flags.toTypedArray(), f.path)
            val before = f.length()
            assertTrue("$label: yerinde gömülemedi", Mp4SubtitleEmbedder.embedInPlace(f, Subtitles.parse(trText), "tur", "Türkçe"))
            assertTrue(f.length() > before)
            val streams = probeStreams(f)
            assertTrue("$label: $streams", streams.contains("codec_name=mov_text") && streams.contains("tag:language=tur") && streams.contains("codec_name=h264"))
            val dec = ProcessBuilder("ffmpeg", "-v", "error", "-i", f.path, "-map", "0:v", "-map", "0:a", "-f", "null", "-").redirectErrorStream(true).start()
            val err = dec.inputStream.bufferedReader().readText(); dec.waitFor()
            assertTrue("$label: çözme hatası: $err", err.isBlank())
            val srt = File(work, "inplace-$label.srt"); Ffmpeg.run("-i", f.path, "-map", "0:s:0", srt.path)
            assertEquals(Subtitles.parse(trText).size, Subtitles.parse(srt.readText()).size)
        }
    }

    @Test fun pageGeneratedSubtitleAsDataUrl() {
        val data = "data:text/vtt;base64," + java.util.Base64.getEncoder().encodeToString(("WEBVTT\n\n" + (1..12).joinToString("\n\n") { "00:00:%02d.000 --> 00:00:%02d.900\nBu bir deneme ve ben de seni çok iyi biliyorum, değil mi? $it".format(it * 2, it * 2) }).toByteArray())
        val c = MediaCandidate("t", "https://x/v.mp4", "Film", StreamProtocol.DirectFile, subtitles = listOf(SubtitleTrack("und", "Altyazı (oynatıcı)", data, "vtt")))
        assertEquals(1, SubtitleLang.consolidate(c.subtitles).size)
        val r = SubtitleResolver(SubtitleFetcher(http), null, OnlineSubtitles(http)).site(c, "tr")
        assertTrue(r != null && r.cues.size == 12)
    }

    @Test fun pipelinePicksTurkishFromUndTracksAndEmbeds() = runBlocking {
        assumeTrue(Ffmpeg.available)
        val c = MediaCandidate("t", server.url("media/sample.mp4"), "Örnek Film", StreamProtocol.DirectFile, subtitles = listOf(
            SubtitleTrack("und", "Altyazı (und)", serve("p1.vtt", thumbText), "vtt"),
            SubtitleTrack("und", "Altyazı (und)", serve("p2.srt", enText), "srt"),
            SubtitleTrack("und", "Altyazı (und)", serve("p3.srt", trText), "srt"),
        ))
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job"), { }, DownloadOptions(resumable = false, subtitleLang = "tr"))
        println("Pipeline notları: ${res.warnings}")
        org.junit.Assert.assertNotNull("gömülse de yan .srt kalır", res.subtitleFile)
        assertTrue(probeStreams(res.file).contains("tag:language=tur"))
        assertTrue(res.warnings.toString(), res.warnings.contains("Altyazı: Türkçe"))
        // "Yok" seçilirse altyazı aranmaz
        val none = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job2"), { }, DownloadOptions(resumable = false))
        assertNull(none.subtitleFile); assertTrue(!probeStreams(none.file).contains("mov_text"))
    }
}
