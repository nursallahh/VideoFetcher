package io.github.nursallahh.videofetcher.core.download

import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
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
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

internal class RangeNotHonored : Exception()

data class ProbeResult(val supportsRange: Boolean, val totalBytes: Long?, val contentType: String, val finalUrl: String)

/**
 * `DownloadDirectRangeParallelAsync` portu, şu düzeltmelerle:
 * - TB-3: range yanıtı 206 + doğru Content-Range olmalı; aksi halde parça yeniden denenir/iş başarısız olur.
 * - TB-4: çıktı önce `.part` dosyasına yazılır; boyut doğrulanınca yeniden adlandırılır, hata/iptalde silinir.
 * - TB-8: HEAD başarısızsa `Range: bytes=0-0` ile yoklanır.
 * - TB-12: tek akışta da bayt bazlı ilerleme raporlanır; toplam bilinmiyorsa fraction=null.
 */
class RangeDownloader(
    private val http: HttpFetcher,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val retryDelayMs: Long = 400,
) {
    suspend fun probe(url: String, headers: Map<String, String>): ProbeResult = withContext(Dispatchers.IO) {
        runCatching {
            http.open(url, headers, "HEAD").use { r ->
                if (r.code in 200..299) {
                    val len = r.contentLength
                    val accepts = r.header("Accept-Ranges")?.contains("bytes", true) == true
                    if (accepts && len != null && len > 0) return@withContext ProbeResult(true, len, r.contentType, r.finalUrl)
                }
            }
        }
        http.open(url, headers, "GET", 0L..0L).use { r ->
            when {
                r.code == 206 -> {
                    val cr = r.contentRange
                    ProbeResult(cr?.third != null, cr?.third, r.contentType, r.finalUrl)
                }
                r.code in 200..299 -> ProbeResult(false, r.contentLength, r.contentType, r.finalUrl)
                else -> throw httpError(r.code, url)
            }
        }
    }

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        destination: File,
        listener: ProgressListener?,
        initialChannels: Int = 4,
    ): File = withContext(Dispatchers.IO) {
        val probe = probe(url, headers)
        destination.parentFile?.mkdirs()
        val total = probe.totalBytes
        if (total != null) ensureSpace(destination.parentFile ?: destination, total)
        val part = File(destination.path + ".part")
        part.delete()
        try {
            val chunk = chunkSizeFor(total ?: 0)
            if (!probe.supportsRange || total == null || total <= chunk) {
                singleStream(url, headers, part, total, listener)
            } else {
                try {
                    parallel(url, headers, part, total, chunk, initialChannels, listener)
                } catch (_: RangeNotHonored) {
                    // Sunucu Accept-Ranges dediği halde 200 döndü: tek bağlantıya düş (dosya bozulmaz).
                    part.delete()
                    singleStream(url, headers, part, total, listener)
                }
            }
            if (total != null && part.length() != total) {
                throw DownloadException(ErrorKind.Network, "İndirme eksik kaldı (${part.length()} / $total bayt). Yeniden deneyin.")
            }
            if (destination.exists()) destination.delete()
            if (!part.renameTo(destination)) throw DownloadException(ErrorKind.Storage, "Dosya kaydedilemedi.")
            destination
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    private fun ensureSpace(dir: File, needed: Long) {
        val free = freeSpace(dir)
        if (free in 0 until needed + SPACE_MARGIN) {
            throw DownloadException(ErrorKind.Storage, "Yeterli depolama alanı yok (gereken ≈ ${needed / 1_048_576} MB, boş ${free / 1_048_576} MB). Yer açıp yeniden deneyin.")
        }
    }

    private suspend fun singleStream(url: String, headers: Map<String, String>, part: File, total: Long?, listener: ProgressListener?) {
        var lastError: Throwable? = null
        for (attempt in 1..3) {
            coroutineContext.ensureActive()
            try {
                http.open(url, headers).use { r ->
                    if (r.code !in 200..299) throw httpError(r.code, url)
                    val expected = r.contentLength ?: total
                    var done = 0L
                    FileOutputStream(part, false).use { out ->
                        val input = r.body ?: throw DownloadException(ErrorKind.Network, "Sunucu boş yanıt döndürdü.")
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            listener?.onProgress(DownloadProgress(JobState.Downloading, expected?.let { done.toDouble() / it }, done, expected, "Tek bağlantı"))
                        }
                    }
                    if (expected != null && done != expected) throw DownloadException(ErrorKind.Network, "Bağlantı yarıda kesildi ($done / $expected bayt).")
                    if (done == 0L) throw DownloadException(ErrorKind.Network, "Sunucu boş dosya döndürdü.")
                }
                return
            } catch (e: CancellationException) { throw e
            } catch (e: DownloadException) {
                if (e.kind == ErrorKind.NotFound || (e.httpCode in 400..499 && e.httpCode != 429)) throw e
                lastError = e
            } catch (e: Exception) { lastError = e }
            delay(retryDelayMs * attempt)
        }
        throw lastError as? DownloadException ?: DownloadException(ErrorKind.Network, "İndirme tamamlanamadı. Bağlantınızı kontrol edip yeniden deneyin.", lastError)
    }

    private suspend fun parallel(
        url: String, headers: Map<String, String>, part: File, total: Long, chunk: Long, initial: Int, listener: ProgressListener?,
    ) = coroutineScope {
        RandomAccessFile(part, "rw").use { raf -> raf.setLength(total) }
        val ranges = generateSequence(0L) { it + chunk }.takeWhile { it < total }.map { it..minOf(it + chunk - 1, total - 1) }.toList()
        val gate = AdaptiveGate(initial)
        val done = AtomicLong(0)
        ranges.map { range ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val t0 = System.currentTimeMillis()
                    val throttled = fetchChunkWithRetry(url, headers, part, range, gate) { n ->
                        val d = done.addAndGet(n)
                        listener?.onProgress(DownloadProgress(JobState.Downloading, d.toDouble() / total, d, total, "${gate.currentLimit} bağlantı"))
                    }
                    if (!throttled) gate.reportSuccess(System.currentTimeMillis() - t0)
                }
            }
        }.awaitAll()
    }

    /** true: parça sırasında hız sınırlamasıyla karşılaşıldı. */
    private suspend fun fetchChunkWithRetry(
        url: String, headers: Map<String, String>, part: File, range: LongRange, gate: AdaptiveGate, onBytes: (Long) -> Unit,
    ): Boolean {
        var throttled = false
        var lastError: Throwable? = null
        val expected = range.last - range.first + 1
        for (attempt in 1..MAX_ATTEMPTS) {
            coroutineContext.ensureActive()
            var written = 0L
            try {
                http.open(url, headers, "GET", range).use { r ->
                    if (r.code == 429 || r.code == 503) { throttled = true; gate.reportThrottle(); throw httpError(r.code, url) }
                    if (r.code != 206) {
                        // TB-3: 200 tam gövdeyi parçanın ofsetine yazmak dosyayı bozar.
                        if (r.code in 200..299) throw RangeNotHonored()
                        throw httpError(r.code, url)
                    }
                    val cr = r.contentRange
                    if (cr != null && (cr.first != range.first || cr.second != range.last)) {
                        throw DownloadException(ErrorKind.Http, "Sunucu farklı bir bayt aralığı döndürdü.")
                    }
                    RandomAccessFile(part, "rw").use { raf ->
                        raf.seek(range.first)
                        val input = r.body ?: throw DownloadException(ErrorKind.Network, "Boş parça yanıtı.")
                        val buf = ByteArray(BUFFER)
                        while (written < expected) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), expected - written).toInt())
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            written += n
                            onBytes(n.toLong())
                        }
                    }
                    if (written != expected) throw DownloadException(ErrorKind.Network, "Parça eksik indi ($written / $expected).")
                }
                return throttled
            } catch (e: CancellationException) { throw e
            } catch (e: RangeNotHonored) { throw e
            } catch (e: DownloadException) {
                if (written > 0) onBytes(-written)
                if (e.kind == ErrorKind.NotFound || e.httpCode in setOf(401, 403, 410, 416)) throw e
                lastError = e
            } catch (e: Exception) {
                if (written > 0) onBytes(-written)
                lastError = e
            }
            if (!throttled) gate.reportThrottle()
            delay(retryDelayMs * (1L shl (attempt - 1)))
        }
        throw lastError as? DownloadException ?: DownloadException(ErrorKind.Network, "Ağ kesintisi nedeniyle indirme tamamlanamadı. Bağlantı gelince yeniden deneyin.", lastError)
    }

    companion object {
        const val BUFFER = 128 * 1024
        const val MAX_ATTEMPTS = 4
        const val SPACE_MARGIN = 50L * 1024 * 1024
        fun chunkSizeFor(total: Long): Long = when {
            total > 512L * 1024 * 1024 -> 8L * 1024 * 1024
            total > 64L * 1024 * 1024 -> 4L * 1024 * 1024
            else -> 2L * 1024 * 1024
        }
    }
}
