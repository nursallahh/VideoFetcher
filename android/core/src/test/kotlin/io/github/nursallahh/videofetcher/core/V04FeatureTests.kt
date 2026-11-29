package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.net.RateLimiter
import io.github.nursallahh.videofetcher.core.net.ThrottledFetcher
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.CandidateResolver
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.pipeline.ResolveResult
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.DownloadQueue
import io.github.nursallahh.videofetcher.core.store.EnqueueResult
import io.github.nursallahh.videofetcher.core.store.NextEpisodeMode
import io.github.nursallahh.videofetcher.core.util.Episodes
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 0.4: paralel iş, zamanlama, hız sınırı, bölüm bulma, altyazı yakma. */
class V04FeatureTests {
    private lateinit var server: TestServer
    private lateinit var work: File
    private val http = UrlConnectionFetcher(readTimeoutMs = 5_000)

    @Before fun setUp() { server = TestServer(Fixtures.root); work = Files.createTempDirectory("vf-v04").toFile() }
    @After fun tearDown() { server.close(); work.deleteRecursively() }

    private fun c(u: String) = MediaCandidate(u, "https://x/$u.mp4", "t", StreamProtocol.DirectFile)

    @Test fun queueRunsUpToMaxConcurrentAndRespectsSchedule() {
        val q = DownloadQueue()
        val now = 1_000_000L
        val a = (q.add(c("a")) as EnqueueResult.Added).id
        val b = (q.add(c("b"), notBeforeMs = now + 60_000) as EnqueueResult.Added).id
        val d = (q.add(c("d")) as EnqueueResult.Added).id
        assertEquals(a, q.next(true, false, maxConcurrent = 2, nowMs = now)!!.id)
        q.update(a) { it.copy(state = JobState.Downloading) }
        // b zamanlanmış: atlanır, d başlar
        assertEquals(d, q.next(true, false, maxConcurrent = 2, nowMs = now)!!.id)
        q.update(d) { it.copy(state = JobState.Downloading) }
        assertNull("iki iş çalışırken üçüncü başlamaz", q.next(true, false, maxConcurrent = 2, nowMs = now + 120_000))
        assertEquals(now + 60_000, q.nextScheduledAt(now))
        q.update(a) { it.copy(state = JobState.Done) }
        assertNull("zamanı gelmeden başlamaz", q.next(true, false, maxConcurrent = 2, nowMs = now + 1))
        assertEquals(b, q.next(true, false, maxConcurrent = 2, nowMs = now + 60_000)!!.id)
        // Kalıcılık
        val back = DownloadQueue.decode(q.encode())
        assertEquals(now + 60_000, back.get(b)!!.notBeforeMs)
    }

    @Test fun settingsRoundTripNewFields() {
        val s = AppSettings(maxConcurrent = 3, speedLimitKBps = 2048, nextEpisode = NextEpisodeMode.Auto)
        assertEquals(s, AppSettings.decode(s.encode()))
        assertEquals(1, AppSettings.decode("""{"maxConcurrent":0}""").maxConcurrent)
    }

    @Test fun rateLimiterCapsThroughput() = runBlocking {
        val limiter = RateLimiter(1024L * 1024) // 1 MB/s
        val src = File(Fixtures.root, "media/big.mp4") // ~9 MB
        val dest = File(work, "x.bin")
        val t0 = System.nanoTime()
        RangeDownloader(ThrottledFetcher(http, limiter)).download(server.url("media/big.mp4"), emptyMap(), dest, null)
        val secs = (System.nanoTime() - t0) / 1e9
        val mbps = src.length() / 1_048_576.0 / secs
        assertTrue("hız sınırı aşıldı: %.2f MB/s".format(mbps), mbps < 1.4)
        assertEquals(src.length(), dest.length())
        limiter.bytesPerSecond = 0 // sınırsız: anında
        val t1 = System.nanoTime()
        RangeDownloader(ThrottledFetcher(http, limiter)).download(server.url("media/big.mp4"), emptyMap(), File(work, "y.bin"), null)
        assertTrue((System.nanoTime() - t1) / 1e9 < secs / 2)
    }

    @Test fun episodesFoundFromLinksAndGuessed() {
        val cur = "https://site.tv/izle/dizi-adi-bolum-7"
        val links = listOf(
            "https://site.tv/izle/dizi-adi-bolum-8" to "8. Bölüm",
            "https://site.tv/izle/dizi-adi-bolum-6" to "6. Bölüm",
            "https://site.tv/izle/baska-dizi-bolum-8" to "x",
            "https://site.tv/haber/2024" to "y",
        )
        val eps = Episodes.fromLinks(cur, links)
        assertEquals(listOf(6, 7, 8), eps.map { it.number })
        assertEquals("https://site.tv/izle/dizi-adi-bolum-8", Episodes.next(cur, links)!!.url)
        assertEquals("https://site.tv/izle/dizi-adi-bolum-8", Episodes.guessNext(cur))
        assertEquals("https://x.com/watch?ep=010&s=1", Episodes.guessNext("https://x.com/watch?ep=009&s=1"))
        assertEquals("https://x.com/show/season-1/episode-12/", Episodes.guessNext("https://x.com/show/season-1/episode-11/"))
        assertNull(Episodes.guessNext("https://x.com/hakkimizda"))
        assertNotNull(Episodes.next("https://x.com/anime/s01e03", emptyList()))
    }

    @Test fun burnSubtitlesPassesCuesToProcessor() = runBlocking {
        assumeTrue("ffmpeg yok", Ffmpeg.available)
        val v = ((CandidateResolver(http).analyzeLink(server.url("hls/master_subs.m3u8")) as ResolveResult.Streams).candidates).first { !it.audioOnly }
        val p = FfmpegProcessor()
        val res = DownloadPipeline(http, FfmpegRemuxer(), processor = p)
            .run(v, File(work, "job"), { }, DownloadOptions(subtitle = v.subtitles.single(), burnSubtitles = true, resumable = false))
        assertEquals(1, p.calls)
        assertTrue(p.lastCues!!.any { it.text.contains("Merhaba") })
        assertTrue(res.file.length() > 0)
    }
}
