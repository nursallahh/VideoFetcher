package io.github.nursallahh.videofetcher.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.nursallahh.videofetcher.core.pipeline.RemuxReport
import io.github.nursallahh.videofetcher.core.pipeline.Remuxer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Testler için yerleşik HTTP sunucusu: dosya kökünden servis eder, davranış modları seçilebilir. */
class TestServer(private val root: File) : AutoCloseable {
    enum class Mode { Range, NoRange, LyingRange, Flaky, Slow }

    @Volatile var mode = Mode.Range
    /** Flaky modunda, her yol için ilk N istekte gövde [flakyCutBytes] sonra kesilir. */
    @Volatile var flakyFailuresPerPath = 1
    @Volatile var flakyCutBytes = 64 * 1024
    @Volatile var headMethodAllowed = true
    val requests = AtomicInteger(0)
    val rangeRequests = AtomicInteger(0)
    /** Gövde olarak gönderilen toplam bayt (devam ettirme testleri için). */
    val bytesServed = java.util.concurrent.atomic.AtomicLong(0)
    val pathHits = ConcurrentHashMap<String, AtomicInteger>()
    /** Slow modunda her 16 KB arası bekleme (ms). */
    @Volatile var slowDelayMs = 20L
    private val flakyCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 64)
    private val pool = Executors.newFixedThreadPool(32) { r -> Thread(r, "test-http").apply { isDaemon = true } }

    init {
        server.executor = pool
        server.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { runCatching { ex.close() } } }
        server.start()
    }

    val base: String get() = "http://127.0.0.1:${server.address.port}"
    fun url(path: String) = "$base/${path.trimStart('/')}"

    private fun handle(ex: HttpExchange) {
        requests.incrementAndGet()
        val path = ex.requestURI.path
        pathHits.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
        if (path == "/redirect") { ex.responseHeaders.add("Location", "/media/sample.mp4"); ex.sendResponseHeaders(302, -1); ex.close(); return }
        if (path == "/page.html") {
            val body = "<!doctype html><html><head><title>Sayfa</title></head><body><video src=\"/media/sample.mp4\"></video></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8"); ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }; return
        }
        val file = File(root, path.removePrefix("/"))
        if (!file.isFile || !file.canonicalPath.startsWith(root.canonicalPath)) { ex.sendResponseHeaders(404, -1); ex.close(); return }
        val bytes = file.readBytes()
        val ct = when (file.extension) { "m3u8" -> "application/vnd.apple.mpegurl"; "mpd" -> "application/dash+xml"; "mp4", "php" -> "video/mp4"; "ts" -> "video/mp2t"; else -> "application/octet-stream" }
        ex.responseHeaders.add("Content-Type", ct)
        val etag = "\"" + sha256Bytes(bytes).take(16) + "\""
        ex.responseHeaders.add("ETag", etag)
        if (mode != Mode.NoRange) ex.responseHeaders.add("Accept-Ranges", "bytes")
        if (ex.requestMethod == "HEAD") {
            if (!headMethodAllowed) { ex.sendResponseHeaders(405, -1); ex.close(); return }
            ex.responseHeaders.add("Content-Length", bytes.size.toString()); ex.sendResponseHeaders(200, -1); ex.close(); return
        }
        val rangeHeader = ex.requestHeaders.getFirst("Range")
        var start = 0; var end = bytes.size - 1; var status = 200
        val ifRange = ex.requestHeaders.getFirst("If-Range")
        val rangeAllowed = ifRange == null || ifRange == etag
        if (rangeHeader != null && rangeAllowed && (mode == Mode.Range || mode == Mode.Flaky || mode == Mode.Slow)) {
            rangeRequests.incrementAndGet()
            val m = Regex("""bytes=(\d+)-(\d*)""").find(rangeHeader)!!
            start = m.groupValues[1].toInt(); end = m.groupValues[2].toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
            status = 206
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${bytes.size}")
        }
        val len = end - start + 1
        ex.sendResponseHeaders(status, len.toLong())
        ex.responseBody.use { os ->
            if (mode == Mode.Flaky) {
                val key = "$path#$start"
                val c = flakyCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                if (c <= flakyFailuresPerPath && len > flakyCutBytes) {
                    os.write(bytes, start, flakyCutBytes); os.flush(); bytesServed.addAndGet(flakyCutBytes.toLong())
                    throw java.io.IOException("bağlantı kasıtlı kesildi")
                }
            }
            if (mode == Mode.Slow) {
                var off = start
                while (off <= end) { val n = minOf(16 * 1024, end - off + 1); os.write(bytes, off, n); os.flush(); bytesServed.addAndGet(n.toLong()); off += n; Thread.sleep(slowDelayMs) }
            } else { os.write(bytes, start, len); bytesServed.addAndGet(len.toLong()) }
        }
    }

    override fun close() { server.stop(0); pool.shutdownNow() }
}

fun sha256Bytes(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

fun sha256(f: File): String = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

object Ffmpeg {
    val available: Boolean by lazy { runCatching { ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor() == 0 }.getOrDefault(false) }

    fun run(vararg args: String, dir: File? = null) {
        val p = ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args).redirectErrorStream(true).apply { if (dir != null) directory(dir) }.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "ffmpeg hata: $out" }
    }

    data class Probe(val streams: List<String>, val duration: Double)

    fun probe(f: File): Probe {
        val p = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name:format=duration", "-of", "csv=p=0", f.path).redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().readLines(); p.waitFor()
        val streams = lines.filter { it.contains(',') && (it.contains("video") || it.contains("audio")) }.map { it.trim() }
        val dur = lines.mapNotNull { it.trim().toDoubleOrNull() }.firstOrNull() ?: 0.0
        return Probe(streams, dur)
    }
}

/** JVM test remuxer'ı: Android'deki MediaMuxer'ın yerini alan ffmpeg `-c copy`. */
class FfmpegRemuxer : Remuxer {
    override fun remux(video: File, audio: File?, output: File, audioOnly: Boolean, trim: io.github.nursallahh.videofetcher.core.model.TimeRange?, expectedSec: Double?, progress: (Double, String) -> Unit): RemuxReport {
        val args = mutableListOf<String>()
        // Giriş tarafında -ss: anahtar kareye en yakın noktadan kayıpsız kesim (MediaExtractor.seekTo SYNC karşılığı).
        if (trim != null) args += listOf("-ss", trim.startSeconds.toString())
        args += listOf("-i", video.path)
        if (audio != null) { if (trim != null) args += listOf("-ss", trim.startSeconds.toString()); args += listOf("-i", audio.path) }
        if (trim?.endSeconds != null) args += listOf("-t", (trim.endSeconds!! - trim.startSeconds).toString())
        args += when {
            audioOnly -> listOf("-map", if (audio != null) "1:a:0" else "0:a:0", "-vn")
            audio != null -> listOf("-map", "0:v:0", "-map", "1:a:0")
            else -> listOf("-map", "0:v:0?", "-map", "0:a:0?")
        }
        args += listOf("-c", "copy", "-movflags", "+faststart", "-f", "mp4", output.path)
        Ffmpeg.run(*args.toTypedArray())
        val pr = Ffmpeg.probe(output)
        return RemuxReport(pr.streams.any { it.contains("video") }, pr.streams.any { it.contains("audio") })
    }
}

/** Test medyası (ffmpeg ile bir kez üretilir). */
object Fixtures {
    val root: File by lazy { File(System.getProperty("java.io.tmpdir"), "vf-fixtures").apply { build(this) } }

    private fun build(r: File) {
        if (File(r, ".ok3").exists()) return
        r.deleteRecursively(); r.mkdirs()
        val media = File(r, "media").apply { mkdirs() }
        // 9 MB rastgele gövde + ftyp başlığı: paralel range yolunu ve SHA eşitliğini sınamak için
        val rnd = java.util.Random(42)
        val big = ByteArray(9 * 1024 * 1024 + 12345).also { rnd.nextBytes(it) }
        byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()).copyInto(big)
        File(media, "big.mp4").writeBytes(big)
        File(media, "big_disguised.php").writeBytes(big)
        if (!Ffmpeg.available) { File(r, ".ok3").writeText("noffmpeg"); return }
        // Gerçek 12 sn H.264 + AAC MP4
        Ffmpeg.run("-f", "lavfi", "-i", "testsrc=size=640x360:rate=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-t", "12", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "50", "-c:a", "aac", "-b:a", "96k", File(media, "sample.mp4").path)
        val src = File(media, "sample.mp4").path
        // HLS TS: ayrı video ve ses varyantları + master
        val hls = File(r, "hls").apply { mkdirs() }
        File(hls, "v").mkdirs(); File(hls, "a").mkdirs()
        Ffmpeg.run("-i", src, "-map", "0:v", "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", File(hls, "v/s%03d.ts").path, File(hls, "v/index.m3u8").path)
        Ffmpeg.run("-i", src, "-map", "0:a", "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", File(hls, "a/s%03d.ts").path, File(hls, "a/index.m3u8").path)
        File(hls, "master.m3u8").writeText("""
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Türkçe",LANGUAGE="tr",DEFAULT=YES,AUTOSELECT=YES,URI="a/index.m3u8"
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=500000,BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.64001e,mp4a.40.2",AUDIO="aud"
            v/index.m3u8
        """.trimIndent())
        // HLS muxed (video+ses tek TS), sahte PNG başlıklı segmentlerle
        val muxed = File(r, "hlsmuxed").apply { mkdirs() }
        Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", File(muxed, "s%03d.ts").path, File(muxed, "index.m3u8").path)
        val fake = File(r, "hlsfake").apply { mkdirs() }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(12)
        muxed.listFiles()!!.forEach { f ->
            if (f.extension == "ts") File(fake, f.name.replace(".ts", ".png")).writeBytes(png + f.readBytes())
            else File(fake, f.name).writeText(f.readText().replace(".ts", ".png"))
        }
        // HLS fMP4
        val fmp4 = File(r, "hlsfmp4").apply { mkdirs() }
        // Göreli adlar + çalışma klasörü: Windows'ta ffmpeg'in hls(fmp4)/dash muxer'ları ters bölü ayraçlı
        // mutlak yolda init/segment dosyalarını manifestin yanına değil başka yere yazabiliyor.
        Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_type", "fmp4",
            "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", "s%03d.m4s", "index.m3u8", dir = fmp4)
        // HLS tek dosya + BYTERANGE
        val br = File(r, "hlsbyterange").apply { mkdirs() }
        Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_flags", "single_file", File(br, "index.m3u8").path)
        // Şifreli liste (yalnızca etiket; içerik gerekmez)
        File(r, "hlsenc").mkdirs()
        File(r, "hlsenc/index.m3u8").writeText("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:2.0,\ns000.ts\n#EXT-X-ENDLIST\n")
        // DASH tek dosya: ayrı video ve ses
        val dash = File(r, "dash").apply { mkdirs() }
        Ffmpeg.run("-i", src, "-map", "0:v", "-c", "copy", "-movflags", "+faststart", File(dash, "video_360.mp4").path)
        Ffmpeg.run("-i", src, "-map", "0:a", "-c", "copy", "-movflags", "+faststart", File(dash, "audio.mp4").path)
        File(dash, "manifest.mpd").writeText("""
            <?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <Representation id="v1" bandwidth="800000" width="640" height="360" codecs="avc1.64001e"><BaseURL>video_360.mp4</BaseURL></Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio">
                  <Representation id="a1" bandwidth="96000" codecs="mp4a.40.2"><BaseURL>audio.mp4</BaseURL></Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent())
        // F6: segmentli DASH — SegmentTimeline, süre tabanlı $Number$ ve SegmentList
        for ((name, extra) in listOf(
            "dashtl" to listOf("-use_template", "1", "-use_timeline", "1"),
            "dashnum" to listOf("-use_template", "1", "-use_timeline", "0"),
            "dashlist" to listOf("-use_template", "0"),
        )) {
            val d = File(r, name).apply { mkdirs() }
            Ffmpeg.run(*(listOf("-i", src, "-map", "0:v", "-map", "0:a", "-c", "copy", "-f", "dash", "-seg_duration", "2") + extra + listOf("manifest.mpd")).toTypedArray(), dir = d)
        }
        // F4: WebVTT segmentli HLS altyazısı + master
        val subs = File(r, "hlssubs").apply { mkdirs() }
        File(subs, "s0.vtt").writeText("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n00:00:01.000 --> 00:00:02.500\nMerhaba <b>dünya</b>\n\n00:00:03.000 --> 00:00:04.000\nİkinci satır\n")
        File(subs, "s1.vtt").writeText("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:1440000,LOCAL:00:00:00.000\n\n00:00:00.500 --> 00:00:01.500\nÜçüncü\n")
        File(subs, "tr.m3u8").writeText("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\ns0.vtt\n#EXTINF:6,\ns1.vtt\n#EXT-X-ENDLIST\n")
        File(r, "hls/master_subs.m3u8").writeText(File(r, "hls/master.m3u8").readText().replace("#EXT-X-STREAM-INF:", "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Türkçe\",LANGUAGE=\"tr\",URI=\"../hlssubs/tr.m3u8\"\n#EXT-X-STREAM-INF:"))
        File(r, ".ok3").writeText("ok")
    }
}

/** Test VideoProcessor'ı: Android'deki Media3 Transformer'ın yerine ffmpeg filtreleri. */
class FfmpegProcessor : io.github.nursallahh.videofetcher.core.pipeline.VideoProcessor {
    var calls = 0
    var lastCues: List<io.github.nursallahh.videofetcher.core.util.Subtitles.Cue>? = null
    override fun process(input: File, output: File, effect: io.github.nursallahh.videofetcher.core.model.VideoEffect, progress: (Double) -> Unit,
                         burnIn: List<io.github.nursallahh.videofetcher.core.util.Subtitles.Cue>?) {
        calls++; lastCues = burnIn
        val vf = if (effect == io.github.nursallahh.videofetcher.core.model.VideoEffect.Cinema) "eq=contrast=1.08:saturation=1.15,unsharp=5:5:0.6" else "format=yuv420p"
        Ffmpeg.run("-i", input.path, "-vf", vf, "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "copy", "-f", "mp4", output.path)
        progress(1.0)
    }
}
