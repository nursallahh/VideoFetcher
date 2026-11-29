package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.CandidateResolver
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.pipeline.ResolveResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections

/**
 * Uçtan uca: gerçek HTTP (yerel sunucu) + ffmpeg ile üretilmiş gerçek medya.
 * Android'deki MediaMuxer yerine testte ffmpeg `-c copy` remuxer'ı kullanılır.
 */
class DownloadIntegrationTests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)
    private val progress = Collections.synchronizedList(mutableListOf<DownloadProgress>())

    @Before fun setUp() {
        server = TestServer(Fixtures.root)
        work = Files.createTempDirectory("vf-work").toFile()
    }

    @After fun tearDown() { server.close(); work.deleteRecursively() }

    private fun candidate(url: String, p: StreamProtocol = StreamProtocol.DirectFile) = MediaCandidate("t", url, "Örnek Video", p)

    private fun assertMonotonic() {
        val f = progress.mapNotNull { it.fraction }
        f.zipWithNext().forEach { (a, b) -> assertTrue("ilerleme geri gitti: $a → $b", b >= a - 1e-9) }
    }

    @Test fun directParallelRangeDownloadIsByteExact() = runBlocking {
        val src = File(Fixtures.root, "media/big.mp4")
        val out = RangeDownloader(http).download(server.url("media/big.mp4"), emptyMap(), File(work, "o.mp4"), { progress += it })
        assertEquals(sha256(src), sha256(out))
        assertTrue("paralel range kullanılmalı", server.rangeRequests.get() >= 4)
        assertFalse(File(out.path + ".part").exists())
        assertEquals(1.0, progress.last().fraction!!, 1e-9)
    }

    @Test fun serverThatIgnoresRangeFallsBackWithoutCorruption() = runBlocking {
        server.mode = TestServer.Mode.LyingRange
        val src = File(Fixtures.root, "media/big.mp4")
        val out = RangeDownloader(http, retryDelayMs = 10).download(server.url("media/big.mp4"), emptyMap(), File(work, "o.mp4"), null)
        assertEquals(sha256(src), sha256(out))
    }

    @Test fun noRangeServerUsesSingleStreamWithProgress() = runBlocking {
        server.mode = TestServer.Mode.NoRange
        val src = File(Fixtures.root, "media/big.mp4")
        val out = RangeDownloader(http).download(server.url("media/big.mp4"), emptyMap(), File(work, "o.mp4"), { progress += it })
        assertEquals(sha256(src), sha256(out))
        assertTrue(progress.size > 3)
        assertMonotonic()
    }

    @Test fun headRejectedStillDetectsRange() = runBlocking {
        server.headMethodAllowed = false
        val p = RangeDownloader(http).probe(server.url("media/big.mp4"), emptyMap())
        assertTrue(p.supportsRange); assertEquals(File(Fixtures.root, "media/big.mp4").length(), p.totalBytes)
    }

    @Test fun flakyConnectionRecoversByRetry() = runBlocking {
        server.mode = TestServer.Mode.Flaky
        val src = File(Fixtures.root, "media/big.mp4")
        val out = RangeDownloader(http, retryDelayMs = 10).download(server.url("media/big.mp4"), emptyMap(), File(work, "o.mp4"), { progress += it })
        assertEquals(sha256(src), sha256(out))
        assertMonotonicIgnoringRetries()
    }

    // Parça yeniden denemesinde sayaç geri alınır; ham dinleyicide geri gitme olabilir, MonotonicProgress bunu düzeltir.
    private fun assertMonotonicIgnoringRetries() { assertEquals(1.0, progress.last().fraction!!, 1e-9) }

    @Test fun notFoundFailsCleanly() = runBlocking {
        try {
            DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("media/yok.mp4")), File(work, "job"), { })
            fail("hata bekleniyordu")
        } catch (e: DownloadException) { assertEquals(ErrorKind.NotFound, e.kind) }
        assertFalse("iş klasörü temizlenmeli", File(work, "job").exists())
    }

    @Test fun insufficientStorageIsReportedBeforeDownloading() = runBlocking {
        try {
            RangeDownloader(http, freeSpace = { 1024L * 1024 }).download(server.url("media/big.mp4"), emptyMap(), File(work, "o.mp4"), null)
            fail("hata bekleniyordu")
        } catch (e: DownloadException) { assertEquals(ErrorKind.Storage, e.kind) }
        assertTrue(server.rangeRequests.get() <= 1)
        assertFalse(File(work, "o.mp4.part").exists())
    }

    @Test fun cancellationRemovesPartialFiles() = runBlocking {
        server.mode = TestServer.Mode.Slow
        val job = File(work, "job")
        val d = async(Dispatchers.IO) { DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("media/big.mp4")), job, { progress += it }) }
        withTimeout(10_000) { while (progress.none { (it.fraction ?: 0.0) > 0.02 }) delay(20) }
        d.cancel()
        try { d.await(); fail("iptal bekleniyordu") } catch (_: CancellationException) {}
        delay(300)
        assertFalse("iptalde iş klasörü silinmeli", job.exists())
    }

    @Test fun redirectIsFollowed() = runBlocking {
        val out = RangeDownloader(http).download(server.url("redirect"), emptyMap(), File(work, "r.mp4"), null)
        assertTrue(out.length() > 0)
    }

    // ---- ffmpeg gerektiren gerçek medya testleri ----

    private fun requireFfmpeg() = assumeTrue("ffmpeg yok", Ffmpeg.available)

    private fun resolveStreams(url: String): List<MediaCandidate> = runBlocking {
        when (val r = CandidateResolver(http).analyzeLink(url)) {
            is ResolveResult.Streams -> r.candidates.filter { !it.audioOnly }
            else -> error("akış bekleniyordu: $r")
        }
    }

    @Test fun hlsMasterWithSeparateAudioProducesPlayableMp4() = runBlocking {
        requireFfmpeg()
        val streams = resolveStreams(server.url("hls/master.m3u8"))
        assertEquals(1, streams.size)
        val c = streams[0]
        assertEquals("640x360", c.resolution); assertEquals(900000L, c.bandwidthBps)
        assertTrue(c.separateAudioUrl!!.endsWith("/hls/a/index.m3u8"))
        assertTrue("süre ≈ 12 sn", c.durationSeconds in 11.0..13.0)
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job"), { progress += it })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.any { it.startsWith("h264") } && pr.streams.any { it.startsWith("aac") })
        assertTrue("süre ${pr.duration}", pr.duration in 11.0..13.0)
        assertEquals(true, res.hasAudio)
        assertMonotonic()
        assertEquals(1.0, progress.last().fraction!!, 1e-9)
    }

    @Test fun hlsWithFakePngHeadersIsCleaned() = runBlocking {
        requireFfmpeg()
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("hlsfake/index.m3u8"), StreamProtocol.Hls), File(work, "job"), { })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.size == 2 && pr.duration in 11.0..13.0)
    }

    @Test fun hlsFmp4IsRemuxed() = runBlocking {
        requireFfmpeg()
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("hlsfmp4/index.m3u8"), StreamProtocol.Hls), File(work, "job"), { })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.size == 2 && pr.duration in 11.0..13.0)
    }

    @Test fun hlsByteRangeSingleFile() = runBlocking {
        requireFfmpeg()
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("hlsbyterange/index.m3u8"), StreamProtocol.Hls), File(work, "job"), { })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.size == 2 && pr.duration in 11.0..13.0)
        // Masaüstü bu listeyi her segmentte tüm dosyayı indirerek ~N kat büyük ve bozuk çıktı üretirdi.
        assertTrue(res.file.length() < File(Fixtures.root, "media/sample.mp4").length() * 1.5)
    }

    @Test fun hlsSegmentFailureMidwayRetriesAndCompletes() = runBlocking {
        requireFfmpeg()
        server.mode = TestServer.Mode.Flaky; server.flakyCutBytes = 4096
        val res = DownloadPipeline(http, FfmpegRemuxer(), hls = io.github.nursallahh.videofetcher.core.download.HlsSegmentDownloader(http, retryDelayMs = 10))
            .run(candidate(server.url("hlsmuxed/index.m3u8"), StreamProtocol.Hls), File(work, "job"), { })
        assertTrue(Ffmpeg.probe(res.file).duration in 11.0..13.0)
    }

    @Test fun encryptedHlsIsBlocked() = runBlocking {
        val r = CandidateResolver(http).analyzeLink(server.url("hlsenc/index.m3u8"))
        assertTrue(r is ResolveResult.Protected)
        try {
            DownloadPipeline(http, FfmpegRemuxer()).run(candidate(server.url("hlsenc/index.m3u8"), StreamProtocol.Hls), File(work, "j"), { })
            fail()
        } catch (e: DownloadException) { assertEquals(ErrorKind.Drm, e.kind) }
    }

    @Test fun dashSingleFileVideoAndAudioAreMuxed() = runBlocking {
        requireFfmpeg()
        val streams = resolveStreams(server.url("dash/manifest.mpd"))
        assertEquals(1, streams.size)
        assertEquals(null, streams[0].unsupportedReason)
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(streams[0], File(work, "job"), { })
        val pr = Ffmpeg.probe(res.file)
        assertTrue(pr.streams.toString(), pr.streams.size == 2 && pr.duration in 11.0..13.0)
    }

    @Test fun analyzeLinkDetectsDisguisedVideoAndWebPage() = runBlocking {
        val disguised = CandidateResolver(http).analyzeLink(server.url("media/big_disguised.php"))
        assertTrue(disguised is ResolveResult.Streams)
        assertEquals(StreamProtocol.DirectFile, (disguised as ResolveResult.Streams).candidates[0].protocol)
        assertEquals(File(Fixtures.root, "media/big.mp4").length(), disguised.candidates[0].sizeBytes)
        assertTrue(CandidateResolver(http).analyzeLink(server.url("page.html")) is ResolveResult.WebPage)
        try { CandidateResolver(http).analyzeLink("bu bir bağlantı değil"); fail() } catch (e: DownloadException) { assertEquals(ErrorKind.InvalidInput, e.kind) }
    }

    @Test fun directMp4EndToEnd() = runBlocking {
        requireFfmpeg()
        val c = resolveStreams(server.url("media/sample.mp4"))[0]
        val res = DownloadPipeline(http, FfmpegRemuxer()).run(c, File(work, "job"), { })
        assertEquals(sha256(File(Fixtures.root, "media/sample.mp4")), sha256(res.file))
        assertEquals("video/mp4", res.mimeType)
    }
}
