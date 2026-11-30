package io.github.nursallahh.videofetcher.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Gerçek CDN davranışlarını taklit eden sunucu ile uzun indirme denemeleri:
 * bağlantı başına hız sınırı, eşzamanlı bağlantı sınırı (aşanlara 429/403/503 ya da kopma),
 * rastgele yarıda kesilen yanıtlar, yük altında Range'i yok sayıp 200 dönme, her istekte farklı ETag (farklı uç sunucu).
 * Her denemede: dosya bayt bayt doğru mu, ilerleme hiç geri gitti mi, sunucudan fazladan ne kadar veri çekildi, hız.
 */
class CdnSimTests {
    class Cdn(val size: Int, seed: Int = 7) : AutoCloseable {
        val data = Random(seed).nextBytes(size)
        @Volatile var perConnBytesPerSec = 2L * 1024 * 1024
        @Volatile var maxConcurrent = 1000
        /** Sınır aşılınca: "429", "403", "503", "reset". */
        @Volatile var overLimit = "429"
        @Volatile var cutProbability = 0.0
        /** Akış ortasında bağlantı kapanmadan sonsuza dek susar (mobil ağda "takılan" bağlantı). */
        @Volatile var stallProbability = 0.0
        /** Bağlantının süresi doldu: bundan sonra her GET 403. */
        @Volatile var expired = false
        /** Bu bayt konumundan başlayan istekler [badCount] kez 503 alır (tek "bozuk kanal"). */
        @Volatile var badStart = -1
        val badCount = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var ignoreRangeUnderLoadProbability = 0.0
        @Volatile var rotatingEtag = false
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val served = AtomicLong(0)
        val requests = AtomicInteger(0)
        private val rnd = java.util.concurrent.ThreadLocalRandom.current()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 512)
        private val pool = Executors.newFixedThreadPool(300) { r -> Thread(r, "cdn").apply { isDaemon = true } }
        val url: String get() = "http://127.0.0.1:${server.address.port}/video.mp4"

        init {
            server.executor = pool
            server.createContext("/") { ex -> try { handle(ex) } catch (_: Exception) { runCatching { ex.close() } } }
            server.start()
        }

        private fun handle(ex: HttpExchange) {
            requests.incrementAndGet()
            val etag = if (rotatingEtag) "\"edge-${java.util.concurrent.ThreadLocalRandom.current().nextInt(3)}\"" else "\"stable\""
            ex.responseHeaders.add("Accept-Ranges", "bytes"); ex.responseHeaders.add("ETag", etag); ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") { ex.responseHeaders.add("Content-Length", "$size"); ex.sendResponseHeaders(200, -1); ex.close(); return }
            val now = active.incrementAndGet()
            try {
                peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                if (expired) { ex.sendResponseHeaders(403, -1); ex.close(); return }
                if (now > maxConcurrent) {
                    when (overLimit) {
                        "reset" -> { ex.close(); return }
                        else -> { ex.sendResponseHeaders(overLimit.toInt(), -1); ex.close(); return }
                    }
                }
                val r = ex.requestHeaders.getFirst("Range")
                var start = 0; var end = size - 1; var status = 200
                val ignore = r != null && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < ignoreRangeUnderLoadProbability
                if (r != null && !ignore) {
                    val m = Regex("""bytes=(\d+)-(\d*)""").find(r)!!
                    start = m.groupValues[1].toInt(); end = m.groupValues[2].toIntOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                    status = 206; ex.responseHeaders.add("Content-Range", "bytes $start-$end/$size")
                }
                if (start == badStart && badCount.getAndDecrement() > 0) { ex.close(); return } // bağlantı kesilir (ağ hatası)
                val len = end - start + 1
                ex.sendResponseHeaders(status, len.toLong())
                val cutAt = if (java.util.concurrent.ThreadLocalRandom.current().nextDouble() < cutProbability) start + java.util.concurrent.ThreadLocalRandom.current().nextInt(len) else Int.MAX_VALUE
                val stallAt = if (java.util.concurrent.ThreadLocalRandom.current().nextDouble() < stallProbability) start + java.util.concurrent.ThreadLocalRandom.current().nextInt(len) else Int.MAX_VALUE
                ex.responseBody.use { os ->
                    var off = start
                    val step = 32 * 1024
                    val t0 = System.nanoTime()
                    var sent = 0L
                    while (off <= end) {
                        val n = minOf(step, end - off + 1)
                        if (off + n > stallAt) { os.write(data, off, maxOf(0, stallAt - off)); os.flush(); Thread.sleep(120_000); throw java.io.IOException("takıldı") }
                        if (off + n > cutAt) { os.write(data, off, maxOf(0, cutAt - off)); os.flush(); throw java.io.IOException("kesildi") }
                        os.write(data, off, n); off += n; sent += n; served.addAndGet(n.toLong())
                        // Bağlantı başına hız sınırı
                        val should = sent * 1_000_000_000L / perConnBytesPerSec
                        val el = System.nanoTime() - t0
                        if (should > el) Thread.sleep((should - el) / 1_000_000, ((should - el) % 1_000_000).toInt())
                    }
                }
            } finally { active.decrementAndGet() }
        }

        override fun close() { server.stop(0); pool.shutdownNow() }
    }

    private lateinit var work: File
    @Before fun setUp() { work = Files.createTempDirectory("vf-cdn").toFile() }
    @After fun tearDown() { work.deleteRecursively() }

    private data class Run(val secs: Double, val mbps: Double, val overfetch: Double, val monotonic: Boolean, val peak: Int)

    private fun run(cdn: Cdn, label: String, resume: Boolean = true, readTimeoutMs: Int = 10_000, stallMs: Long = 8_000, raw: Boolean = false): Run = runBlocking {
        val http = if (raw) SocketFetcher(readTimeoutMs) else UrlConnectionFetcher(readTimeoutMs = readTimeoutMs)
        val dest = File(work, "$label.mp4")
        val prog = CopyOnWriteArrayList<DownloadProgress>()
        val t0 = System.nanoTime()
        RangeDownloader(http, retryDelayMs = 50, stallMs = stallMs).download(cdn.url, emptyMap(), dest, { prog += it }, resume = resume)
        val secs = (System.nanoTime() - t0) / 1e9
        assertEquals("$label: içerik bozuk", sha256Bytes(cdn.data), sha256(dest))
        val bytes = prog.map { it.downloadedBytes }
        val monotonic = bytes.zipWithNext().all { (a, b) -> b >= a }
        val r = Run(secs, cdn.size / 1_048_576.0 / secs, cdn.served.get().toDouble() / cdn.size, monotonic, cdn.peak.get())
        println("CDN[$label] %.1f sn · %.1f MB/s · fazladan çekilen ×%.2f · ilerleme geri gitmedi=%s · en çok %d bağlantı · %d istek"
            .format(r.secs, r.mbps, r.overfetch, r.monotonic, r.peak, cdn.requests.get()))
        dest.delete()
        r
    }

    @Test fun perConnectionCapScalesWithChannels() {
        // 2 MB/s/bağlantı, 48 MB: tek bağlantı ~24 sn sürerdi.
        Cdn(48 * 1024 * 1024).use { cdn ->
            val r = run(cdn, "hız-sınırlı")
            assertTrue("paralel indirme ölçeklenmedi: ${r.mbps} MB/s", r.mbps > 20)
            assertTrue(r.monotonic)
            assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.1)
        }
    }

    @Test fun connectionLimitWith429DoesNotFailOrRestart() {
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.maxConcurrent = 8; cdn.overLimit = "429"; cdn.perConnBytesPerSec = 4L * 1024 * 1024
            val r = run(cdn, "8-bağlantı-429")
            assertTrue(r.monotonic); assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.15)
        }
    }

    @Test fun connectionLimitWith403IsTreatedAsThrottle() {
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.maxConcurrent = 6; cdn.overLimit = "403"; cdn.perConnBytesPerSec = 4L * 1024 * 1024
            val r = run(cdn, "6-bağlantı-403")
            assertTrue(r.monotonic); assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.15)
        }
    }

    @Test fun connectionResetsAndCutsRecover() {
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.maxConcurrent = 12; cdn.overLimit = "reset"; cdn.cutProbability = 0.15; cdn.perConnBytesPerSec = 4L * 1024 * 1024
            val r = run(cdn, "kopmalar", readTimeoutMs = 60_000, stallMs = 1_500, raw = true)
            assertTrue(r.monotonic); assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.4)
            assertTrue("kopmalarda yavaş: ${r.mbps} MB/s", r.mbps > 3)
        }
    }

    @Test fun stalledConnectionsAreCutAndResumed() {
        // Bağlantıların %10'u akış ortasında kapanmadan susar. Okuma zaman aşımı 60 sn: bekçi olmasa indirme dakikalarca 0'da kalırdı.
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.stallProbability = 0.10; cdn.perConnBytesPerSec = 4L * 1024 * 1024
            val r = run(cdn, "takılmalar", readTimeoutMs = 60_000, stallMs = 1_500, raw = true)
            assertTrue(r.monotonic); assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.1)
            assertTrue("takılan bağlantı beklendi: ${r.secs} sn", r.secs < 15)
        }
    }

    @Test fun expiredLinkFailsClearlyAndKeepsPartial() = runBlocking {
        // Gerçek red (süresi dolan bağlantı) sonsuza dek denenmez; inen kısım korunur ki yeni bağlantıyla devam edilebilsin.
        Cdn(96 * 1024 * 1024).use { cdn ->
            cdn.perConnBytesPerSec = 1L * 1024 * 1024
            val dest = File(work, "exp.mp4")
            val prog = CopyOnWriteArrayList<DownloadProgress>()
            val d = async(Dispatchers.IO) { runCatching { RangeDownloader(UrlConnectionFetcher(), retryDelayMs = 50).download(cdn.url, emptyMap(), dest, { prog += it }, resume = true) } }
            while (prog.none { (it.fraction ?: 0.0) > 0.05 }) delay(20)
            val t0 = System.nanoTime(); cdn.expired = true
            val res = d.await()
            val secs = (System.nanoTime() - t0) / 1e9
            println("CDN[süresi-dolan] %.1f sn'de durdu: %s".format(secs, res.exceptionOrNull()?.message))
            assertTrue(res.isFailure)
            assertEquals(403, (res.exceptionOrNull() as io.github.nursallahh.videofetcher.core.model.DownloadException).httpCode)
            assertTrue("çok uzun denedi: $secs sn", secs < 60)
            assertTrue("inen kısım silindi", File(work, "exp.mp4.part").exists())
        }
    }

    private fun runHls(cdn: Cdn, label: String, segSize: Int, raw: Boolean = true): Run = runBlocking {
        val http = if (raw) SocketFetcher(60_000) else UrlConnectionFetcher(readTimeoutMs = 10_000)
        val segs = (0 until cdn.size / segSize).map { io.github.nursallahh.videofetcher.core.model.HlsSegment(it, cdn.url, 4.0, it.toLong() * segSize until (it + 1).toLong() * segSize) }
        val dir = File(work, label).apply { mkdirs() }
        val prog = CopyOnWriteArrayList<DownloadProgress>()
        val t0 = System.nanoTime()
        val files = io.github.nursallahh.videofetcher.core.download.HlsSegmentDownloader(http, retryDelayMs = 50, stallMs = 1_500).download(segs, emptyMap(), dir, { prog += it })
        val secs = (System.nanoTime() - t0) / 1e9
        val joined = java.io.ByteArrayOutputStream().also { o -> files.forEach { o.write(it.readBytes()) } }.toByteArray()
        assertTrue("$label: içerik bozuk", joined.contentEquals(cdn.data))
        val monotonic = prog.map { it.downloadedBytes }.zipWithNext().all { (a, b) -> b >= a }
        val r = Run(secs, cdn.size / 1_048_576.0 / secs, cdn.served.get().toDouble() / cdn.size, monotonic, cdn.peak.get())
        println("HLS[$label] %.1f sn · %.1f MB/s · fazladan ×%.2f · geri gitmedi=%s · en çok %d bağlantı · %d istek"
            .format(r.secs, r.mbps, r.overfetch, r.monotonic, r.peak, cdn.requests.get()))
        r
    }

    @Test fun hlsScalesAndSurvivesLimitsCutsAndStalls() {
        // 128 segment × 256 KB; 256 KB/s/bağlantı → tek bağlantıyla ~128 sn.
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.perConnBytesPerSec = 256L * 1024
            val r = runHls(cdn, "hls-hızlı", 256 * 1024)
            assertTrue(r.monotonic); assertTrue("HLS kanal: ${r.peak}", r.peak >= 48); assertTrue("HLS yavaş: ${r.mbps}", r.mbps > 8)
        }
        Cdn(16 * 1024 * 1024).use { cdn ->
            cdn.maxConcurrent = 10; cdn.overLimit = "403"; cdn.cutProbability = 0.1; cdn.stallProbability = 0.05; cdn.perConnBytesPerSec = 2L * 1024 * 1024
            val r = runHls(cdn, "hls-zor", 256 * 1024)
            assertTrue(r.monotonic); assertTrue("HLS çok uzun: ${r.secs}", r.secs < 30)
        }
    }

    @Test fun oneBadSegmentDoesNotStopOthersAndOrderIsKept() {
        // Bir segment 30 kez üst üste bağlantı kesilmesi alır (deneme sınırı 12'yi aşar): diğerleri iner, o segment sonraki turda iner, sıra doğru.
        Cdn(16 * 1024 * 1024).use { cdn ->
            cdn.perConnBytesPerSec = 4L * 1024 * 1024
            cdn.badStart = 37 * 128 * 1024; cdn.badCount.set(30)
            val r = runHls(cdn, "hls-bozuk-kanal", 128 * 1024)
            assertTrue(r.monotonic)
        }
        // Doğrudan dosyada da: bir parça 30 kez kesilir, indirme yine tamamlanır ve dosya birebir aynıdır.
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.perConnBytesPerSec = 4L * 1024 * 1024
            cdn.badStart = 5 * 1024 * 1024; cdn.badCount.set(30)
            val r = run(cdn, "bozuk-kanal")
            assertTrue(r.monotonic)
        }
    }

    @Test fun sourceRacePicksFastestMirror() = runBlocking {
        Cdn(8 * 1024 * 1024).use { slow -> Cdn(8 * 1024 * 1024).use { fast ->
            slow.perConnBytesPerSec = 300L * 1024; fast.perConnBytesPerSec = 3L * 1024 * 1024
            val a = io.github.nursallahh.videofetcher.core.model.MediaCandidate("yavaş", slow.url, "Film", io.github.nursallahh.videofetcher.core.model.StreamProtocol.DirectFile)
            val b = io.github.nursallahh.videofetcher.core.model.MediaCandidate("hızlı", fast.url, "Film", io.github.nursallahh.videofetcher.core.model.StreamProtocol.DirectFile)
            val t0 = System.nanoTime()
            val r = io.github.nursallahh.videofetcher.core.util.SourceRace(UrlConnectionFetcher()).rank(listOf(a, b))
            println("yarış: ${r.map { it.candidateId + " " + it.bytesPerSec / 1024 + " KB/s" }} · ${(System.nanoTime() - t0) / 1_000_000} ms")
            assertEquals("hızlı", r.first().candidateId)
        } }
    }

    @Test fun manyChannelsOnFastCdn() {
        // Bağlantı başına 512 KB/s, sınırsız eşzamanlılık, 160 MB: hız ancak 100+ kanalla elde edilir.
        Cdn(160 * 1024 * 1024).use { cdn ->
            cdn.perConnBytesPerSec = 512L * 1024
            val r = run(cdn, "100+kanal")
            assertTrue("yeterince kanal açılmadı: ${r.peak}", r.peak >= 96)
            assertTrue(r.monotonic); assertTrue("fazladan veri: ${r.overfetch}", r.overfetch < 1.05)
            assertTrue("yavaş: ${r.mbps} MB/s", r.mbps > 25)
        }
    }

    @Test fun rangeIgnoredUnderLoadDoesNotRestartFromZero() {
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.ignoreRangeUnderLoadProbability = 0.05; cdn.perConnBytesPerSec = 8L * 1024 * 1024
            val r = run(cdn, "yükte-200")
            assertTrue(r.monotonic)
            assertTrue("baştan başladı: fazladan ×${r.overfetch}", r.overfetch < 3.0)
        }
    }

    @Test fun rotatingEtagStillResumes() = runBlocking {
        Cdn(32 * 1024 * 1024).use { cdn ->
            cdn.rotatingEtag = true; cdn.perConnBytesPerSec = 1L * 1024 * 1024
            val http = UrlConnectionFetcher(readTimeoutMs = 10_000)
            val dest = File(work, "etag.mp4")
            val prog = CopyOnWriteArrayList<DownloadProgress>()
            val d = async(Dispatchers.IO) { RangeDownloader(http, retryDelayMs = 50).download(cdn.url, emptyMap(), dest, { prog += it }, resume = true) }
            while (prog.none { (it.fraction ?: 0.0) > 0.4 }) delay(20)
            d.cancel(); runCatching { d.await() }
            val before = cdn.served.get()
            cdn.perConnBytesPerSec = 16L * 1024 * 1024
            RangeDownloader(http, retryDelayMs = 50).download(cdn.url, emptyMap(), dest, null, resume = true)
            assertEquals(sha256Bytes(cdn.data), sha256(dest))
            val again = (cdn.served.get() - before).toDouble() / cdn.size
            println("CDN[etag-dönen] devamda yeniden çekilen ×%.2f".format(again))
            assertTrue("farklı ETag yüzünden baştan indirdi: ×$again", again < 0.8)
        }
    }
}

/**
 * Testler için ham soketli HTTP/1.1 istemcisi. HttpURLConnection.disconnect() başka iş parçacığındaki takılı okumayı
 * uyandırmadığı için (JDK kilidi) bekçinin gerçek davranışı — uygulamadaki OkHttp `call.cancel()` gibi — soket kapatılarak sınanır.
 */
internal class SocketFetcher(private val readTimeoutMs: Int) : io.github.nursallahh.videofetcher.core.net.HttpFetcher {
    override fun open(url: String, headers: Map<String, String>, method: String, range: LongRange?): io.github.nursallahh.videofetcher.core.net.HttpResponse {
        val u = java.net.URI(url)
        val sock = java.net.Socket()
        try {
            sock.connect(java.net.InetSocketAddress(u.host, u.port), 5_000); sock.soTimeout = readTimeoutMs
            val req = StringBuilder("$method ${u.rawPath ?: "/"} HTTP/1.1\r\nHost: ${u.host}:${u.port}\r\nConnection: close\r\n")
            headers.forEach { (k, v) -> req.append("$k: $v\r\n") }
            if (range != null) req.append("Range: bytes=${range.first}-${range.last}\r\n")
            sock.getOutputStream().write(req.append("\r\n").toString().toByteArray()); sock.getOutputStream().flush()
            val inp = java.io.BufferedInputStream(sock.getInputStream(), 64 * 1024)
            fun line(): String { val b = StringBuilder(); while (true) { val c = inp.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.append(c.toChar()) }; return b.toString() }
            val status = line()
            if (status.isEmpty()) throw io.github.nursallahh.videofetcher.core.model.DownloadException(io.github.nursallahh.videofetcher.core.model.ErrorKind.Network, "bağlantı kapandı")
            val code = status.split(' ')[1].toInt()
            val hs = LinkedHashMap<String, List<String>>()
            while (true) { val l = line(); if (l.isEmpty()) break; hs[l.substringBefore(':').trim()] = listOf(l.substringAfter(':').trim()) }
            val len = hs.entries.firstOrNull { it.key.equals("Content-Length", true) }?.value?.first()?.toLongOrNull()
            val body = if (method == "HEAD" || len == null) inp else object : java.io.FilterInputStream(inp) {
                var left: Long = len
                override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
                override fun read(b: ByteArray, off: Int, l: Int): Int = if (left <= 0) -1 else super.read(b, off, minOf(l.toLong(), left).toInt()).also { if (it > 0) left -= it }
            }
            return io.github.nursallahh.videofetcher.core.net.HttpResponse(code, hs, if (method == "HEAD") null else body, url, { sock.close() }, { sock.close() })
        } catch (e: java.io.IOException) {
            sock.close()
            throw io.github.nursallahh.videofetcher.core.model.DownloadException(io.github.nursallahh.videofetcher.core.model.ErrorKind.Network, "ağ hatası", e)
        }
    }
}
