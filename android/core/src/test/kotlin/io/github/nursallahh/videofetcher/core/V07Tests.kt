package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.download.SegmentMerger
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.util.MediaNamer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files

/** 0.7: "resim sunucusu" hilesi (segmentlerin önüne sahte resim), ad tahmini, teşhis satırı. */
class V07Tests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)

    @Before fun setUp() { server = TestServer(Fixtures.root); work = Files.createTempDirectory("vf-v07").toFile() }
    @After fun tearDown() { server.close(); work.deleteRecursively() }

    private fun png(idat: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) { o.write(ByteBuffer.allocate(4).putInt(data.size).array()); o.write(type.toByteArray()); o.write(data); o.write(ByteArray(4)) }
        chunk("IHDR", ByteArray(13))
        // Rastgele veri içinde 0x47 ve "ftyp" benzeri baytlar olabilir: yine de IEND'e kadar yürünmeli
        chunk("IDAT", ByteArray(idat).also { java.util.Random(7).nextBytes(it); for (i in it.indices step 188) it[i] = 0x47 })
        chunk("IEND", ByteArray(0))
        return o.toByteArray()
    }
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0xFF.toByte(), 0xD9.toByte())
    private val gif = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B)
    private fun bmp(): ByteArray { val b = ByteArray(70); b[0] = 'B'.code.toByte(); b[1] = 'M'.code.toByte(); ByteBuffer.wrap(b, 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(70); return b }

    private fun ts(): ByteArray = File(Fixtures.root, "hls/v/s000.ts").takeIf { it.exists() }?.readBytes()
        ?: ByteArray(188 * 20).also { for (i in it.indices step 188) it[i] = 0x47 }

    @Test fun fakeImageHeadersAreStripped() {
        val t = ts()
        for ((name, head) in listOf("png-70" to png(20), "png-60k" to png(60_000), "jpeg" to jpeg, "gif" to gif, "bmp" to bmp())) {
            val d = head + t
            val p = SegmentMerger.payload(d, d.size)
            assertEquals("$name: başlangıç", head.size, p?.first)
            assertEquals("$name: kap", SegmentMerger.Container.Ts, p?.second)
        }
        // fMP4 segmenti önünde PNG
        val frag = ByteBuffer.allocate(24).putInt(24).put("styp".toByteArray()).put("msdh".toByteArray()).putInt(0).put("msdh".toByteArray()).put("msix".toByteArray()).array()
        val d = png(5_000) + frag + ByteArray(100)
        assertEquals(SegmentMerger.Container.Fmp4, SegmentMerger.payload(d, d.size)?.second)
    }

    @Test fun disguisedHlsBecomesMp4WithVideo() = runBlocking {
        assumeTrue(Ffmpeg.available)
        val src = File(Fixtures.root, "hls/v")
        val dir = File(Fixtures.root, "hlsimg").apply { deleteRecursively(); mkdirs() }
        val heads = listOf(png(60_000), png(20), jpeg, gif, bmp())
        val segs = src.listFiles { f -> f.name.endsWith(".ts") }!!.sortedBy { it.name }
        val pl = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:0\n")
        segs.forEachIndexed { i, f ->
            File(dir, "img$i.png").writeBytes(heads[i % heads.size] + f.readBytes())
            pl.append("#EXTINF:2.0,\nimg$i.png\n")
        }
        pl.append("#EXT-X-ENDLIST\n")
        File(dir, "index.m3u8").writeText(pl.toString())
        val c = MediaCandidate("t", server.url("hlsimg/index.m3u8"), "Film", StreamProtocol.Hls)
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job"), { }, DownloadOptions(resumable = false))
        val probe = Ffmpeg.probe(res.file)
        println("HLS-resim: ${probe.streams} ${probe.duration} sn · ${res.warnings.last()}")
        assertEquals("mp4", res.extension)
        assertTrue(probe.streams.any { it.contains("video") })
        assertTrue(probe.duration > 10)
        assertTrue(res.warnings.none { it.startsWith("Ayrıntı") }) // bitenler listesi sade
    }

    @Test fun namesFromHdfilmcehennemiStyleTitles() {
        fun g(t: String?, og: String? = null, h1: String? = null, url: String? = null) = MediaNamer.guess(t, og, h1, url)
        val host = "https://www.hdfilmcehennemi.nl/inception-baslangic-izle/"
        assertEquals("Başlangıç", g("Başlangıç - Inception izle | HDFilmCehennemi", "Başlangıç izle", "Benzer Filmler", host).title)
        // h1 sitenin başka bir başlığıysa (ör. "Yorumlar") başlık + adres kazanır
        assertEquals("Esaretin Bedeli", g("Esaretin Bedeli Full HD izle - HD Film Cehennemi", null, "Yorumlar", "https://hdfilmcehennemi.nl/esaretin-bedeli-izle/").title)
        val s = g("Kızılcık Şerbeti 3. Sezon 12. Bölüm izle | HDFilmCehennemi", null, null, host)
        assertEquals("Kızılcık Şerbeti", s.title); assertEquals(3, s.season); assertEquals(12, s.episode)
        // İnternetten düzeltme yalnız benzer adlarda kabul edilir
        assertTrue(MediaNamer.similarity("Kızılcık Şerbeti", "Kizilcik Serbeti") >= 0.75)
        assertTrue(MediaNamer.similarity("Kızılcık Şerbeti", "The Sherbet Diaries") < 0.75)
    }

    @Test fun subtitleOffsetAndVtt() {
        val cues = listOf(io.github.nursallahh.videofetcher.core.util.Subtitles.Cue(300, 1_500, "Bir"), io.github.nursallahh.videofetcher.core.util.Subtitles.Cue(2_000, 3_000, "<i>İki</i>"))
        val S = io.github.nursallahh.videofetcher.core.util.Subtitles
        val later = S.offset(cues, 500)
        assertEquals(800L, later[0].startMs); assertEquals(2_500L, later[1].startMs)
        val earlier = S.offset(cues, -1_000)
        assertEquals(0L, earlier[0].startMs); assertEquals(500L, earlier[0].endMs); assertEquals(1_000L, earlier[1].startMs)
        assertEquals(1, S.offset(cues, -2_000).size) // tamamen sıfırın altına düşen satır atılır
        assertEquals("İki", S.at(cues, 2_100)); assertEquals(null, S.at(cues, 1_800))
        val vtt = S.toVtt(cues)
        assertTrue(vtt.startsWith("WEBVTT")); assertTrue(vtt.contains("00:00:00.300 --> 00:00:01.500"))
        assertEquals(cues.size, S.parse(vtt).size)
    }

    @Test fun truncatedMp4IsNotSavedFullTsKept() = runBlocking {
        assumeTrue(Ffmpeg.available)
        // Remuxer başarılı görünür ama çıktı kaynağın yalnız 10 sn'si (4 GB inip 300 MB MP4 çıkması durumu)
        val short = object : io.github.nursallahh.videofetcher.core.pipeline.Remuxer {
            override fun remux(video: File, audio: File?, output: File, audioOnly: Boolean, trim: io.github.nursallahh.videofetcher.core.model.TimeRange?, expectedSec: Double?, progress: (Double, String) -> Unit) =
                FfmpegRemuxer().remux(video, audio, output, audioOnly, trim, expectedSec).copy(durationUs = 10_000_000)
        }
        val c = MediaCandidate("t", server.url("hls/v/index.m3u8"), "Film", StreamProtocol.Hls)
        val res = DownloadPipeline(http, short).run(c, File(work, "job"), { }, DownloadOptions(resumable = false))
        println("eksik: ${res.extension} ${res.warnings.first()}")
        assertEquals("ts", res.extension)
        assertTrue(res.warnings.any { it.contains("eksik") })
        assertTrue(res.file.length() > 100_000)
    }

    /** Android'deki gibi .vfcat dizinini okuyan remuxer (testte dizini önce gerçek dosyaya çevirip ffmpeg'e verir). */
    private class IndexRemuxer : io.github.nursallahh.videofetcher.core.pipeline.Remuxer {
        var sawIndex = false
        override val supportsSegmentIndex get() = true
        override fun remux(video: File, audio: File?, output: File, audioOnly: Boolean, trim: io.github.nursallahh.videofetcher.core.model.TimeRange?, expectedSec: Double?, progress: (Double, String) -> Unit): io.github.nursallahh.videofetcher.core.pipeline.RemuxReport {
            fun real(f: File): File = if (io.github.nursallahh.videofetcher.core.download.SegmentIndex.isIndex(f)) {
                sawIndex = true
                File(f.parentFile, f.name.removeSuffix(".vfcat") + ".real").also { SegmentMerger.materialize(f, it) }
            } else f
            return FfmpegRemuxer().remux(real(video), audio?.let { real(it) }, output, audioOnly, trim, expectedSec, progress)
        }
    }

    @Test fun copylessIndexMergeGivesSameVideo() = runBlocking {
        assumeTrue(Ffmpeg.available)
        val rx = IndexRemuxer()
        val c = MediaCandidate("t", server.url("hlsimg/index.m3u8").takeIf { File(Fixtures.root, "hlsimg/index.m3u8").exists() } ?: server.url("hls/v/index.m3u8"), "Film", StreamProtocol.Hls)
        val job = File(work, "jobidx")
        val res = DownloadPipeline(http, rx).run(c, job, { }, DownloadOptions(resumable = false))
        val probe = Ffmpeg.probe(res.file)
        println("dizin: ${probe.streams} ${probe.duration} · ${res.warnings.last()}")
        assertTrue(rx.sawIndex)
        assertEquals("mp4", res.extension); assertTrue(probe.streams.any { it.contains("video") }); assertTrue(probe.duration > 10)
        assertTrue("segment klasörü silinmedi", !File(job, "video").exists())
    }
}
