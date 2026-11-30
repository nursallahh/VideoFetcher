package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.HlsSegment
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.CandidateResolver
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.pipeline.HlsTrim
import io.github.nursallahh.videofetcher.core.pipeline.ResolveResult
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.BrowserStore
import io.github.nursallahh.videofetcher.core.store.DownloadQueue
import io.github.nursallahh.videofetcher.core.store.EnqueueResult
import io.github.nursallahh.videofetcher.core.util.FileNameTemplate
import io.github.nursallahh.videofetcher.core.util.Json
import io.github.nursallahh.videofetcher.core.util.LinkExtractor
import io.github.nursallahh.videofetcher.core.util.QualityPreset
import io.github.nursallahh.videofetcher.core.util.Subtitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.Collections

/** Yol haritasındaki F1–F12 özelliklerinin çekirdek (platformdan bağımsız) kısmı. */
class FeatureTests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)

    @Before fun setUp() { server = TestServer(Fixtures.root); work = Files.createTempDirectory("vf-feat").toFile() }
    @After fun tearDown() { server.close(); work.deleteRecursively() }

    private fun requireFfmpeg() = assumeTrue("ffmpeg yok", Ffmpeg.available)
    private fun cand(url: String, p: StreamProtocol = StreamProtocol.DirectFile) = MediaCandidate("t", url, "Örnek", p)

    private suspend fun streams(url: String): List<MediaCandidate> =
        (CandidateResolver(http).analyzeLink(url) as ResolveResult.Streams).candidates

    // ---------- F1 ----------
    @Test fun f1_linkExtractorFindsUrlInSharedText() {
        assertEquals("https://ornek.com/v/1.m3u8?a=1", LinkExtractor.firstUrl("Şuna bak: https://ornek.com/v/1.m3u8?a=1. Harika!"))
        assertEquals("https://tr.wikipedia.org/wiki/Film_(tür)", LinkExtractor.firstUrl("(https://tr.wikipedia.org/wiki/Film_(tür))"))
        assertEquals("https://ornek.com", LinkExtractor.firstUrl("ornek.com"))
        assertNull(LinkExtractor.firstUrl("bağlantı yok burada"))
        assertNull(LinkExtractor.firstUrl(null))
    }

    // ---------- F5: gerçek byte-range devam ----------
    @Test fun f5_parallelResumeSkipsCompletedChunks() = runBlocking {
        server.mode = TestServer.Mode.Slow; server.slowDelayMs = 4
        val src = File(Fixtures.root, "media/big.mp4")
        val dest = File(work, "o.mp4")
        val prog = java.util.concurrent.CopyOnWriteArrayList<DownloadProgress>()
        val d = async(Dispatchers.IO) { RangeDownloader(http).download(server.url("media/big.mp4"), emptyMap(), dest, { prog += it }, resume = true) }
        // Parça (2 MB) düzeyinde devam: en az iki parça tamamlanınca iptal et.
        val stateFile = File(dest.path + ".part.state")
        withTimeout(30_000) { while ((stateFile.takeIf { it.exists() }?.readText()?.substringAfter("done=")?.trim()?.split(',')?.count { it.isNotBlank() } ?: 0) < 2) delay(10) }
        d.cancel(); runCatching { d.await() }
        assertTrue("devam durumu korunmalı", stateFile.exists())
        val servedBefore = server.bytesServed.get()
        server.mode = TestServer.Mode.Range
        val out = RangeDownloader(http).download(server.url("media/big.mp4"), emptyMap(), dest, null, resume = true)
        val servedAfter = server.bytesServed.get() - servedBefore
        assertEquals(sha256(src), sha256(out))
        assertTrue("ikinci çalıştırma dosyanın tamamını yeniden indirmemeli ($servedAfter / ${src.length()})", servedAfter < src.length() * 0.75)
        assertFalse(File(dest.path + ".part.state").exists())
    }

    @Test fun f5_resumeRestartsWhenFileChangedOnServer() = runBlocking {
        val dir = File(Fixtures.root, "media").also { File(it, "changing.bin").writeBytes(File(it, "big.mp4").readBytes()) }
        server.mode = TestServer.Mode.Slow; server.slowDelayMs = 4
        val dest = File(work, "c.bin")
        val prog = java.util.concurrent.CopyOnWriteArrayList<DownloadProgress>()
        val d = async(Dispatchers.IO) { RangeDownloader(http).download(server.url("media/changing.bin"), emptyMap(), dest, { prog += it }, resume = true) }
        withTimeout(20_000) { while (prog.none { (it.fraction ?: 0.0) > 0.3 }) delay(10) }
        d.cancel(); runCatching { d.await() }
        // Sunucudaki dosya değişti (aynı boyut, farklı içerik → farklı ETag)
        val changed = File(dir, "big.mp4").readBytes().also { it[1_000_000] = (it[1_000_000] + 1).toByte(); it[8_000_000] = 7 }
        File(dir, "changing.bin").writeBytes(changed)
        server.mode = TestServer.Mode.Range
        val out = RangeDownloader(http).download(server.url("media/changing.bin"), emptyMap(), dest, null, resume = true)
        assertEquals(sha256Bytes(changed), sha256(out))
        File(dir, "changing.bin").delete()
        Unit
    }

    @Test fun f5_singleStreamResumeUsesOpenEndedRange() = runBlocking {
        requireFfmpeg()
        server.mode = TestServer.Mode.Slow; server.slowDelayMs = 15
        val src = File(Fixtures.root, "media/sample.mp4") // < 2 MB: tek akış yolu
        assertTrue(src.length() < RangeDownloader.chunkSizeFor(0))
        val dest = File(work, "s.mp4")
        val prog = java.util.concurrent.CopyOnWriteArrayList<DownloadProgress>()
        val d = async(Dispatchers.IO) { RangeDownloader(http).download(server.url("media/sample.mp4"), emptyMap(), dest, { prog += it }, resume = true) }
        withTimeout(20_000) { while (prog.none { (it.fraction ?: 0.0) > 0.4 }) delay(10) }
        d.cancel(); runCatching { d.await() }
        val before = server.bytesServed.get()
        server.mode = TestServer.Mode.Range
        val out = RangeDownloader(http).download(server.url("media/sample.mp4"), emptyMap(), dest, null, resume = true)
        assertEquals(sha256(src), sha256(out))
        assertTrue(server.bytesServed.get() - before < src.length() * 0.8)
    }

    @Test fun f5_hlsResumeDoesNotRefetchCompletedSegments() = runBlocking {
        requireFfmpeg()
        server.mode = TestServer.Mode.Slow; server.slowDelayMs = 30
        val job = File(work, "job")
        val opts = DownloadOptions(resumable = true)
        val prog = java.util.concurrent.CopyOnWriteArrayList<DownloadProgress>()
        val d = async(Dispatchers.IO) { DownloadPipeline(http, FfmpegRemuxer()).run(cand(server.url("hlsmuxed/index.m3u8"), StreamProtocol.Hls), job, { prog += it }, opts) }
        withTimeout(30_000) { while (prog.none { (it.fraction ?: 0.0) > 0.3 }) delay(10) }
        d.cancel(); runCatching { d.await() }
        assertTrue("iş klasörü korunmalı", job.exists())
        val hitsBefore = server.pathHits.filterKeys { it.endsWith(".ts") }.values.sumOf { it.get() }
        server.mode = TestServer.Mode.Range
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(cand(server.url("hlsmuxed/index.m3u8"), StreamProtocol.Hls), job, { }, opts)
        val hitsAfter = server.pathHits.filterKeys { it.endsWith(".ts") }.values.sumOf { it.get() } - hitsBefore
        val segCount = File(Fixtures.root, "hlsmuxed").listFiles()!!.count { it.extension == "ts" }
        assertTrue("ikinci çalıştırmada $hitsAfter / $segCount segment istendi", hitsAfter < segCount)
        assertTrue(Ffmpeg.probe(res.file).duration in 11.0..13.0)
    }

    // ---------- F5/F3: kalıcı kuyruk ----------
    @Test fun f5_queueOrderingPauseResumeAndPersistence() {
        val q = DownloadQueue()
        val a = (q.add(cand("https://x/a.mp4").copy(headers = mapOf("Cookie" to "gizli=1", "Referer" to "https://x/"))) as EnqueueResult.Added).id
        assertEquals(EnqueueResult.Duplicate, q.add(cand("https://x/a.mp4")))
        val b = (q.add(cand("https://x/b.mp4")) as EnqueueResult.Added).id
        val c = (q.add(cand("https://x/a.mp4").copy(audioOnly = true)) as EnqueueResult.Added).id
        assertEquals(a, q.next(onUnmeteredNetwork = true, wifiOnly = false)!!.id)
        assertTrue(q.move(b, -1))
        assertEquals(b, q.next(true, false)!!.id)
        q.pause(b)
        assertEquals(a, q.next(true, false)!!.id)
        q.update(a) { it.copy(state = JobState.Downloading, fraction = 0.4) }
        assertNull("aynı anda tek iş", q.next(true, false))
        // Uygulama kapandı/açıldı
        val restored = DownloadQueue.decode(q.encode())
        restored.restoreAfterRestart()
        val ja = restored.get(a)!!
        assertEquals(JobState.Queued, ja.state)
        assertEquals(0.4, ja.fraction!!, 1e-9)
        assertNull("çerez kalıcı sıraya yazılmamalı", ja.candidate.headers["Cookie"])
        assertEquals("https://x/", ja.candidate.headers["Referer"])
        assertEquals(JobState.Paused, restored.get(b)!!.state)
        assertTrue(restored.get(c)!!.candidate.audioOnly)
        restored.resume(b)
        assertEquals(JobState.Queued, restored.get(b)!!.state)
    }

    @Test fun f3_wifiOnlyAndNetworkRequeue() {
        val q = DownloadQueue()
        val a = (q.add(cand("https://x/a.mp4")) as EnqueueResult.Added).id
        assertNull(q.next(onUnmeteredNetwork = false, wifiOnly = true))
        assertEquals(JobState.Paused, q.get(a)!!.state)
        assertEquals("Wi-Fi bekleniyor", q.get(a)!!.message)
        assertEquals(a, q.next(onUnmeteredNetwork = true, wifiOnly = true)!!.id)
        q.update(a) { it.copy(state = JobState.Failed, errorKind = ErrorKind.Network, error = "koptu") }
        val b = (q.add(cand("https://x/b.mp4")) as EnqueueResult.Added).id
        q.update(b) { it.copy(state = JobState.Failed, errorKind = ErrorKind.NotFound) }
        assertEquals(1, q.requeueNetworkFailures())
        assertEquals(JobState.Queued, q.get(a)!!.state)
        assertEquals(JobState.Failed, q.get(b)!!.state)
    }

    // ---------- F6: segmentli DASH ----------
    @Test fun f6_templateFillAndIsoDuration() {
        assertEquals("v_00042_720.m4s", DashParser.fill("v_\$Number%05d\$_\$Bandwidth\$.m4s", "r1", 720, 42, null))
        assertEquals("r1/t1800000.m4s", DashParser.fill("\$RepresentationID\$/t\$Time\$.m4s", "r1", null, null, 1800000))
        assertEquals("a\$b", DashParser.fill("a\$\$b", "", null, null, null))
        assertEquals(3723.5, DashParser.parseIsoDuration("PT1H2M3.5S")!!, 1e-9)
        assertEquals(86400.0 + 7200, DashParser.parseIsoDuration("P1DT2H")!!, 1e-9)
    }

    @Test fun f6_timelineRepeatExpansion() {
        val mpd = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" mediaPresentationDuration="PT10S"><Period>
            <AdaptationSet mimeType="video/mp4"><SegmentTemplate timescale="1000" initialization="i_${'$'}RepresentationID${'$'}.mp4" media="s_${'$'}Time${'$'}.m4s">
            <SegmentTimeline><S t="0" d="2000" r="3"/><S d="2000" r="-1"/></SegmentTimeline></SegmentTemplate>
            <Representation id="v1" bandwidth="1" width="2" height="2"/></AdaptationSet></Period></MPD>"""
        val segs = DashParser.parse(mpd, "https://c/x/m.mpd").videoTracks[0].segments!!
        assertEquals("https://c/x/i_v1.mp4", segs[0].url)
        assertEquals(listOf("s_0.m4s", "s_2000.m4s", "s_4000.m4s", "s_6000.m4s", "s_8000.m4s"), segs.drop(1).map { it.url.substringAfterLast('/') })
    }

    private fun dashEndToEnd(dir: String) = runBlocking {
        requireFfmpeg()
        val all = streams(server.url("$dir/manifest.mpd"))
        val v = all.first { !it.audioOnly }
        assertNull(v.unsupportedReason)
        assertTrue("süre ${v.durationSeconds}", v.durationSeconds in 11.0..13.0)
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(v, File(work, "job"), { })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.any { it.startsWith("h264") } && pr.streams.any { it.startsWith("aac") })
        assertTrue("süre ${pr.duration}", pr.duration in 11.0..13.0)
    }

    @Test fun f6_segmentedDashTimeline() = dashEndToEnd("dashtl")
    @Test fun f6_segmentedDashNumber() = dashEndToEnd("dashnum")
    @Test fun f6_segmentedDashSegmentList() = dashEndToEnd("dashlist")

    // ---------- F2: yalnızca ses ----------
    @Test fun f2_audioOnlyFromSeparateGroup() = runBlocking {
        requireFfmpeg()
        val a = streams(server.url("hls/master.m3u8")).first { it.audioOnly }
        assertTrue(a.url.endsWith("/hls/a/index.m3u8"))
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(a, File(work, "job"), { })
        assertEquals("m4a", res.extension); assertEquals("audio/mp4", res.mimeType)
        val pr = Ffmpeg.probe(res.file)
        assertEquals(pr.streams.toString(), listOf("aac,audio"), pr.streams)
        assertTrue(pr.duration in 11.0..13.0)
        assertEquals("video segmentleri indirilmemeli", 0, server.pathHits.filterKeys { it.startsWith("/hls/v/") && it.endsWith(".ts") }.size)
    }

    @Test fun f2_audioOnlyFromMuxedStreamAndDash() = runBlocking {
        requireFfmpeg()
        val a = streams(server.url("hlsmuxed/index.m3u8")).first { it.audioOnly }
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(a, File(work, "job"), { })
        assertEquals(listOf("aac,audio"), Ffmpeg.probe(res.file).streams)
        val d = streams(server.url("dashtl/manifest.mpd")).first { it.audioOnly }
        val res2 = DownloadPipeline(http, FfmpegRemuxer()).run(d, File(work, "job2"), { })
        assertEquals(listOf("aac,audio"), Ffmpeg.probe(res2.file).streams)
    }

    // ---------- F9: kırpma ----------
    @Test fun f9_hlsTrimSelectsOnlyOverlappingSegments() {
        val segs = listOf(HlsSegment(0, "init", 0.0)) + (1..6).map { HlsSegment(it, "s$it", 2.0) }
        val (picked, local) = HlsTrim.select(segs, TimeRange(5.0, 7.5))
        assertEquals(listOf("init", "s3", "s4"), picked.map { it.url })
        assertEquals(1.0, local!!.startSeconds, 1e-9); assertEquals(3.5, local.endSeconds!!, 1e-9)
        try { HlsTrim.select(segs, TimeRange(100.0, null)); fail() } catch (e: DownloadException) { assertEquals(ErrorKind.InvalidInput, e.kind) }
    }

    @Test fun f9_trimHlsAndDirect() = runBlocking {
        requireFfmpeg()
        val v = streams(server.url("hlsmuxed/index.m3u8")).first { !it.audioOnly }
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(v, File(work, "job"), { }, DownloadOptions(trim = TimeRange(4.0, 8.0), resumable = false))
        val d = Ffmpeg.probe(res.file).duration
        assertTrue("kırpılmış süre $d", d in 3.5..6.5)
        val segHits = server.pathHits.filterKeys { it.startsWith("/hlsmuxed/") && it.endsWith(".ts") }.size
        assertTrue("yalnızca kesişen segmentler: $segHits", segHits in 2..4)
        val direct = DownloadPipeline(http, FfmpegRemuxer()).run(cand(server.url("media/sample.mp4")), File(work, "j2"), { }, DownloadOptions(trim = TimeRange(2.0, 6.0), resumable = false))
        assertTrue(Ffmpeg.probe(direct.file).duration in 3.5..6.5)
    }

    @Test fun f9_clockParsing() {
        assertEquals(83.0, io.github.nursallahh.videofetcher.core.util.Clock.parse("1:23")!!, 1e-9)
        assertEquals(3723.0, io.github.nursallahh.videofetcher.core.util.Clock.parse("01:02:03")!!, 1e-9)
        assertEquals(83.5, io.github.nursallahh.videofetcher.core.util.Clock.parse("1:23,5")!!, 1e-9)
        assertEquals(90.0, io.github.nursallahh.videofetcher.core.util.Clock.parse(" 90 ")!!, 1e-9)
        listOf("", "1:", "1:75", "a:b", "-3", "1:2:3:4", null).forEach { assertNull(it, io.github.nursallahh.videofetcher.core.util.Clock.parse(it)) }
    }

    // ---------- F4: altyazı ----------
    @Test fun f4_vttParsingOffsetsAndSrt() {
        val vtt = "WEBVTT\n\nNOTE yorum\n\n1\n00:01.000 --> 00:02.000 align:start\n<v Ali>Merhaba</v> &amp; hoş geldin\n\n00:00:03.000 --> 00:00:04.500\nİki\nsatır\n"
        val cues = Subtitles.parse(vtt)
        assertEquals(2, cues.size)
        assertEquals("Merhaba & hoş geldin", cues[0].text)
        val srt = Subtitles.toSrt(cues)
        assertTrue(srt.startsWith("1\n00:00:01,000 --> 00:00:02,000\nMerhaba & hoş geldin\n\n2\n00:00:03,000 --> 00:00:04,500\nİki\nsatır"))
        val shifted = Subtitles.shift(cues, TimeRange(1.5, 3.5))
        assertEquals(listOf(0L, 1500L), shifted.map { it.startMs })
        assertEquals(listOf(500L, 2000L), shifted.map { it.endMs })
        // SRT girişi de okunur
        assertEquals(2, Subtitles.parse(srt).size)
    }

    @Test fun f4_hlsSubtitleTrackSavedAsSrt() = runBlocking {
        requireFfmpeg()
        val v = streams(server.url("hls/master_subs.m3u8")).first { !it.audioOnly }
        val sub = v.subtitles.single()
        assertEquals("tr", sub.language); assertEquals("hls", sub.format)
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(v, File(work, "job"), { }, DownloadOptions(subtitle = sub, resumable = false, embedSubtitles = false))
        val srt = res.subtitleFile!!.readText()
        assertTrue(srt, srt.contains("Merhaba <b>dünya</b>") && srt.contains("Üçüncü")) // SRT <b> etiketini destekler
        // İkinci segmentin X-TIMESTAMP-MAP ofseti (+6 sn) uygulanmalı
        assertTrue(srt, srt.contains("00:00:06,500 --> 00:00:07,500"))
        assertEquals("tr", res.subtitleLanguage)
    }

    @Test fun f4_brokenSubtitleDoesNotFailDownload() = runBlocking {
        requireFfmpeg()
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(cand(server.url("media/sample.mp4")), File(work, "job"), { },
            DownloadOptions(subtitle = SubtitleTrack("tr", "x", server.url("yok.vtt"), "vtt"), resumable = false))
        assertNull(res.subtitleFile)
        assertTrue(res.warnings.any { it.startsWith("Altyazı indirilemedi") })
    }

    // ---------- F7 / F8 ----------
    @Test fun f7_presetPicksClosestAtOrBelowCap() {
        fun c(res: String, bw: Long, audio: Boolean = false, bad: String? = null) = MediaCandidate(res, "u$res$audio", "t", StreamProtocol.Hls, resolution = res, bandwidthBps = bw, audioOnly = audio, unsupportedReason = bad)
        val list = listOf(c("3840x2160", 9, bad = "x"), c("1920x1080", 5), c("1280x720", 3), c("854x480", 1), c("Ses", 0, audio = true))
        assertEquals("1920x1080", QualityPreset.pick(list, QualityPreset.Best)!!.resolution)
        assertEquals("1280x720", QualityPreset.pick(list, QualityPreset.P720)!!.resolution)
        assertEquals("Ses", QualityPreset.pick(list, QualityPreset.AudioOnly)!!.resolution)
        assertNull(QualityPreset.pick(list, QualityPreset.Ask))
        assertEquals("854x480", QualityPreset.pick(listOf(c("854x480", 1)), QualityPreset.P720)!!.resolution)
        assertEquals("1280x720", QualityPreset.pick(listOf(c("1280x720", 1)), QualityPreset.P480)!!.resolution)
    }

    @Test fun f8_fileNameTemplate() {
        val now = LocalDateTime.of(2026, 11, 29, 21, 5, 9)
        assertEquals("Çılgın Şöför_ B1_720p_2026-11-29_210509", FileNameTemplate.render(FileNameTemplate.LEGACY_DEFAULT, "Çılgın Şöför: B1", "720p", "x.com", now))
        assertEquals("Dark - S01E03 [1080p]", FileNameTemplate.render(FileNameTemplate.DEFAULT, "Dark - S01E03", "1080p", "x.com", now))
        assertEquals("x.com - Film", FileNameTemplate.render("{site} - {title}", "Film", "", "x.com", now))
        assertEquals("Film", FileNameTemplate.render("{başlık}_{bilinmeyen}", "Film", "", null, now).substringBefore("_{"))
        assertEquals("video", FileNameTemplate.render("{kalite}", "", "", null, now))
    }

    // ---------- F10 ----------
    @Test fun f10_browserStoreTabsBookmarksHistory() {
        val b = BrowserStore()
        val t1 = b.openTab("https://a.com"); val t2 = b.openTab("https://b.com")
        assertEquals(t2.id, b.active()!!.id)
        b.closeTab(t2.id); assertEquals(t1.id, b.active()!!.id)
        repeat(400) { b.recordVisit("https://a.com/$it", "Sayfa $it") }
        b.recordVisit("https://a.com/399", "aynı")
        assertEquals(BrowserStore.MAX_HISTORY, b.history().size)
        assertEquals("https://a.com/399", b.history().first().url)
        assertTrue(b.toggleBookmark("https://a.com", "A")); assertTrue(b.isBookmarked("https://a.com"))
        val r = BrowserStore.decode(b.encode())
        assertEquals(1, r.tabs().size); assertEquals(1, r.bookmarks().size); assertEquals(300, r.history().size)
        assertFalse(r.toggleBookmark("https://a.com", "A"))
        repeat(20) { r.openTab("https://t$it.com") }
        assertEquals(BrowserStore.MAX_TABS, r.tabs().size)
    }

    @Test fun settingsAndJsonRoundTrip() {
        val s = AppSettings(preset = QualityPreset.P1080, wifiOnly = true, fileNameTemplate = "{title}", saveTreeUri = "content://tree/x", adBlock = false)
        assertEquals(s, AppSettings.decode(s.encode()))
        assertEquals(AppSettings(), AppSettings.decode("bozuk{"))
        val v = mapOf("a" to listOf(1L, 2.5, true, null, "ç\"\\\n\u0001"), "b" to mapOf("x" to "y"))
        assertEquals(v, Json.decode(Json.encode(v)))
    }

    // ---------- F12 ----------
    @Test fun f12_effectUsesProcessorOrFailsClearly() = runBlocking {
        requireFfmpeg()
        val p = FfmpegProcessor()
        val res = DownloadPipeline(http, FfmpegRemuxer(), processor = p).run(cand(server.url("media/sample.mp4")), File(work, "job"), { }, DownloadOptions(effect = VideoEffect.Cinema, resumable = false))
        assertEquals(1, p.calls)
        assertTrue(Ffmpeg.probe(res.file).duration in 11.0..13.0)
        try {
            DownloadPipeline(http, FfmpegRemuxer()).run(cand(server.url("media/sample.mp4")), File(work, "j2"), { }, DownloadOptions(effect = VideoEffect.HdrToSdr, resumable = false))
            fail()
        } catch (e: DownloadException) { assertEquals(ErrorKind.Unsupported, e.kind) }
    }
}
