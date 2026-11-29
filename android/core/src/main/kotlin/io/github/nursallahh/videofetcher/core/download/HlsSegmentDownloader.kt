package io.github.nursallahh.videofetcher.core.download

import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.HlsSegment
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.ProgressListener
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.httpError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * `DownloadHlsSegmentsAsync` portu.
 * TB-5 düzeltmesi: segment önce `seg_NNNNN.part` dosyasına yazılır, tamamlanınca `.seg` olur;
 * yeniden denemede yalnızca tamamlanmış `.seg` dosyaları yeniden kullanılır.
 * #EXT-X-BYTERANGE segmentleri Range isteğiyle indirilir (TB-14).
 */
class HlsSegmentDownloader(
    private val http: HttpFetcher,
    private val retryDelayMs: Long = 400,
) {
    suspend fun download(
        segments: List<HlsSegment>,
        headers: Map<String, String>,
        workDir: File,
        listener: ProgressListener?,
        initialChannels: Int = 16,
    ): List<File> = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "HLS segment listesi boş.")
        workDir.mkdirs()
        val gate = AdaptiveGate(initialChannels)
        val completed = AtomicInteger(0)
        val bytes = AtomicLong(0)
        coroutineScope {
            segments.map { seg ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val done = File(workDir, "seg_%05d.seg".format(seg.index))
                        val t0 = System.currentTimeMillis()
                        val n = if (done.exists() && done.length() > 0) done.length() else fetchSegment(seg, headers, done, gate)
                        gate.reportSuccess(System.currentTimeMillis() - t0)
                        val c = completed.incrementAndGet()
                        val b = bytes.addAndGet(n)
                        listener?.onProgress(DownloadProgress(JobState.Downloading, c.toDouble() / segments.size, b, null, "Parça $c/${segments.size} • ${gate.currentLimit} bağlantı"))
                        done
                    }
                }
            }.awaitAll()
        }
        segments.sortedBy { it.index }.map { File(workDir, "seg_%05d.seg".format(it.index)) }
    }

    private suspend fun fetchSegment(seg: HlsSegment, headers: Map<String, String>, done: File, gate: AdaptiveGate): Long {
        val part = File(done.path.removeSuffix(".seg") + ".part")
        var lastError: Throwable? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            coroutineContext.ensureActive()
            try {
                http.open(seg.url, headers, "GET", seg.byteRange).use { r ->
                    if (r.code == 429 || r.code == 503) { gate.reportThrottle(); throw httpError(r.code, seg.url) }
                    if (r.code !in 200..299) throw httpError(r.code, seg.url)
                    if (seg.byteRange != null && r.code != 206) throw DownloadException(ErrorKind.Unsupported, "Sunucu HLS bayt aralığı isteğini desteklemiyor.")
                    val expected = r.contentLength
                    var written = 0L
                    FileOutputStream(part, false).use { out ->
                        val input = r.body ?: throw DownloadException(ErrorKind.Network, "Boş segment yanıtı.")
                        val buf = ByteArray(RangeDownloader.BUFFER)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); written += n
                        }
                    }
                    if (written == 0L) throw DownloadException(ErrorKind.Network, "Segment boş indi.")
                    if (expected != null && written != expected) throw DownloadException(ErrorKind.Network, "Segment yarıda kesildi.")
                    if (!part.renameTo(done)) throw DownloadException(ErrorKind.Storage, "Segment kaydedilemedi.")
                    return written
                }
            } catch (e: CancellationException) { part.delete(); throw e
            } catch (e: DownloadException) {
                part.delete()
                if (e.kind == ErrorKind.NotFound || e.kind == ErrorKind.Unsupported || e.httpCode in setOf(401, 403, 410)) throw e
                lastError = e
            } catch (e: Exception) { part.delete(); lastError = e }
            gate.reportThrottle()
            delay(retryDelayMs * (1L shl (attempt - 1)))
        }
        throw DownloadException(ErrorKind.Network, "Bir video parçası ${MAX_ATTEMPTS} denemede indirilemedi. Bağlantı gelince yeniden deneyin; tamamlanan parçalar korunur.", lastError)
    }

    companion object { const val MAX_ATTEMPTS = 4 }
}

/** `DownloadHlsSegmentsAsync` sonundaki ikili birleştirme ve kap tespiti. */
object SegmentMerger {
    enum class Container(val ext: String) { Fmp4("mp4"), Ts("ts"), Adts("aac"), Unknown("bin") }

    fun detect(first: File): Container {
        val probe = ByteArray(8192)
        val n = first.inputStream().use { it.read(probe) }
        if (n < 8) return Container.Unknown
        val box = String(probe, 4, 4, Charsets.US_ASCII)
        return when {
            box in setOf("ftyp", "styp", "sidx", "moof", "moov") -> Container.Fmp4
            probe[0] == 0xFF.toByte() && (probe[1].toInt() and 0xF0) == 0xF0 -> Container.Adts
            probe[0] == 0x47.toByte() || findMpegTsSyncOffset(probe, n) > 0 -> Container.Ts
            // ID3 etiketli paketlenmiş ses (HLS packed audio)
            probe[0] == 'I'.code.toByte() && probe[1] == 'D'.code.toByte() && probe[2] == '3'.code.toByte() -> Container.Adts
            else -> Container.Unknown
        }
    }

    /** Masaüstündeki `FindMpegTsSyncOffset` birebir portu (sahte PNG/GIF başlıklarını atlar). */
    fun findMpegTsSyncOffset(data: ByteArray, length: Int): Int {
        if (length == 0 || data[0] == 0x47.toByte()) return 0
        val limit = minOf(8192, length - 377)
        for (i in 1..limit) {
            if (data[i] == 0x47.toByte() && data[i + 188] == 0x47.toByte() && data[i + 376] == 0x47.toByte()) return i
        }
        return 0
    }

    suspend fun merge(files: List<File>, outBase: File): Pair<File, Container> = withContext(Dispatchers.IO) {
        require(files.isNotEmpty())
        // İlk dosya fMP4 init segmenti olabilir; kap türünü medya segmentlerinden de kontrol et.
        val container = detect(files.first()).let { c -> if (c == Container.Unknown && files.size > 1) detect(files[1]) else c }
        val out = File(outBase.path + "." + container.ext)
        val buf = ByteArray(512 * 1024)
        FileOutputStream(out, false).use { os ->
            for (f in files) {
                coroutineContext.ensureActive()
                f.inputStream().use { input ->
                    val first = input.read(buf)
                    if (first > 0) {
                        val off = if (container == Container.Ts) findMpegTsSyncOffset(buf, first) else 0
                        os.write(buf, off, first - off)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            os.write(buf, 0, n)
                        }
                    }
                }
            }
        }
        out to container
    }
}
