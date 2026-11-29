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

/** [validator]: ETag ya da Last-Modified; devam ederken dosyanın sunucuda değişmediğini doğrulamak için. */
data class ProbeResult(val supportsRange: Boolean, val totalBytes: Long?, val contentType: String, val finalUrl: String, val validator: String? = null)

/**
 * `DownloadDirectRangeParallelAsync` portu, şu düzeltmelerle:
 * - TB-3: range yanıtı 206 + doğru Content-Range olmalı; aksi halde tek bağlantıya düşülür (dosya bozulmaz).
 * - TB-4: çıktı önce `.part` dosyasına yazılır; boyut doğrulanınca yeniden adlandırılır.
 * - TB-8: HEAD başarısızsa `Range: bytes=0-0` ile yoklanır.
 * - TB-12: tek akışta da bayt bazlı ilerleme; toplam bilinmiyorsa fraction=null.
 *
 * F5 (gerçek devam ettirme): `resume=true` iken hata/iptalde `.part` ve `.part.state` korunur. Sonraki çağrıda
 * toplam boyut ve doğrulayıcı (ETag/Last-Modified) aynıysa tamamlanmış parçalar atlanır; tek akışta
 * `Range: bytes=N-` ile kalan kısım istenir. Sunucu dosyayı değiştirdiyse (`If-Range` → 200) baştan başlanır.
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
                    if (accepts && len != null && len > 0) return@withContext ProbeResult(true, len, r.contentType, r.finalUrl, validatorOf(r.header("ETag"), r.header("Last-Modified")))
                }
            }
        }
        http.open(url, headers, "GET", 0L..0L).use { r ->
            val v = validatorOf(r.header("ETag"), r.header("Last-Modified"))
            when {
                r.code == 206 -> {
                    val cr = r.contentRange
                    ProbeResult(cr?.third != null, cr?.third, r.contentType, r.finalUrl, v)
                }
                r.code in 200..299 -> ProbeResult(false, r.contentLength, r.contentType, r.finalUrl, v)
                else -> throw httpError(r.code, url)
            }
        }
    }

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        destination: File,
        listener: ProgressListener?,
        initialChannels: Int = 16,
        resume: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        val probe = probe(url, headers)
        destination.parentFile?.mkdirs()
        val total = probe.totalBytes
        val part = File(destination.path + ".part")
        val stateFile = File(destination.path + ".part.state")
        val chunk = chunkSizeFor(total ?: 0)
        val previous = if (resume) PartState.read(stateFile) else null
        val canReuse = previous != null && part.exists() && total != null && previous.total == total &&
            previous.chunk == chunk && previous.validator == probe.validator && probe.supportsRange
        if (!canReuse) { part.delete(); stateFile.delete() }
        if (total != null) ensureSpace(destination.parentFile ?: destination, total - (if (canReuse) part.length() else 0))
        val state = if (canReuse) previous!! else PartState(total ?: -1, chunk, probe.validator, sortedSetOf())
        if (resume && !canReuse && total != null && probe.supportsRange) state.write(stateFile)
        try {
            if (!probe.supportsRange || total == null || total <= chunk) {
                val resumable = resume && probe.supportsRange && total != null
                singleStream(url, headers, part, total, listener, if (resumable) probe.validator else null, resumable)
            } else {
                try {
                    parallel(url, headers, part, total, chunk, initialChannels, listener, state, if (resume) stateFile else null, fresh = !canReuse)
                } catch (_: RangeNotHonored) {
                    // Sunucu Accept-Ranges dediği halde 200 döndü ya da dosya değişti (If-Range): tek bağlantıyla baştan.
                    part.delete(); stateFile.delete()
                    singleStream(url, headers, part, total, listener, null, false)
                }
            }
            if (total != null && part.length() != total) {
                throw DownloadException(ErrorKind.Network, "İndirme eksik kaldı (${part.length()} / $total bayt). Yeniden deneyin.")
            }
            if (destination.exists()) destination.delete()
            if (!part.renameTo(destination)) throw DownloadException(ErrorKind.Storage, "Dosya kaydedilemedi.")
            stateFile.delete()
            destination
        } catch (t: Throwable) {
            if (!resume) { part.delete(); stateFile.delete() }
            throw t
        }
    }

    private fun ensureSpace(dir: File, needed: Long) {
        val free = freeSpace(dir)
        if (free in 0 until needed + SPACE_MARGIN) {
            throw DownloadException(ErrorKind.Storage, "Yeterli depolama alanı yok (gereken ≈ ${needed / 1_048_576} MB, boş ${free / 1_048_576} MB). Yer açıp yeniden deneyin.")
        }
    }

    /**
     * [resumeValidator] doluysa ve `.part` boş değilse kalan kısım `Range: bytes=N-` + `If-Range` ile istenir.
     * [keepPartial] true ise bağlantı koptuğunda yazılan kısım korunur ve sonraki denemede oradan devam edilir.
     */
    private suspend fun singleStream(
        url: String, headers: Map<String, String>, part: File, total: Long?, listener: ProgressListener?,
        resumeValidator: String?, keepPartial: Boolean,
    ) {
        var lastError: Throwable? = null
        var validator = resumeValidator
        for (attempt in 1..3) {
            coroutineContext.ensureActive()
            val offset = if ((validator != null || keepPartial) && part.exists() && total != null && part.length() in 1 until total) part.length() else 0L
            if (offset == 0L && part.exists()) part.delete()
            try {
                val reqHeaders = if (offset > 0 && validator != null) headers + ("If-Range" to validator) else headers
                http.open(url, reqHeaders, "GET", if (offset > 0) offset..(total!! - 1) else null).use { r ->
                    if (r.code !in 200..299) throw httpError(r.code, url)
                    val append = offset > 0 && r.code == 206 && r.contentRange?.first == offset
                    if (offset > 0 && !append) part.delete() // sunucu tam dosya gönderdi: baştan yaz
                    val start = if (append) offset else 0L
                    val expected = (r.contentLength?.let { it + start }) ?: total
                    var done = start
                    FileOutputStream(part, append).use { out ->
                        val input = r.body ?: throw DownloadException(ErrorKind.Network, "Sunucu boş yanıt döndürdü.")
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            listener?.onProgress(DownloadProgress(JobState.Downloading, expected?.let { done.toDouble() / it }, done, expected, if (append) "Kaldığı yerden devam" else "Tek bağlantı"))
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
            if (!keepPartial) { part.delete(); validator = null }
            delay(retryDelayMs * attempt)
        }
        throw lastError as? DownloadException ?: DownloadException(ErrorKind.Network, "İndirme tamamlanamadı. Bağlantınızı kontrol edip yeniden deneyin.", lastError)
    }

    private suspend fun parallel(
        url: String, headers: Map<String, String>, part: File, total: Long, chunk: Long, initial: Int, listener: ProgressListener?,
        state: PartState, stateFile: File?, fresh: Boolean,
    ) = coroutineScope {
        if (fresh || part.length() != total) RandomAccessFile(part, "rw").use { raf -> raf.setLength(total) }
        val ranges = generateSequence(0L) { it + chunk }.takeWhile { it < total }.map { it..minOf(it + chunk - 1, total - 1) }.toList()
        val gate = AdaptiveGate(initial)
        val doneSet = synchronized(state) { state.done.toSet() }
        val done = AtomicLong(ranges.withIndex().filter { it.index in doneSet }.sumOf { it.value.last - it.value.first + 1 })
        if (done.get() > 0) listener?.onProgress(DownloadProgress(JobState.Downloading, done.get().toDouble() / total, done.get(), total, "Kaldığı yerden devam"))
        val chunkHeaders = if (!fresh && state.validator != null) headers + ("If-Range" to state.validator) else headers
        ranges.withIndex().filter { it.index !in doneSet }.map { (i, range) ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val t0 = System.currentTimeMillis()
                    val throttled = fetchChunkWithRetry(url, chunkHeaders, part, range, gate) { n ->
                        val d = done.addAndGet(n)
                        listener?.onProgress(DownloadProgress(JobState.Downloading, d.toDouble() / total, d, total, "${gate.currentLimit} bağlantı"))
                    }
                    if (!throttled) gate.reportSuccess(System.currentTimeMillis() - t0)
                    synchronized(state) { state.done += i; if (stateFile != null) state.write(stateFile) }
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
            } catch (e: CancellationException) {
                if (written > 0) onBytes(-written)
                throw e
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

    /** `.part.state`: hangi parçaların tamamlandığı. Satır tabanlı, bağımlılıksız biçim. */
    internal class PartState(val total: Long, val chunk: Long, val validator: String?, val done: java.util.SortedSet<Int>) {
        fun write(f: File) {
            val tmp = File(f.path + ".tmp")
            tmp.writeText("v1\ntotal=$total\nchunk=$chunk\nvalidator=${validator ?: ""}\ndone=${done.joinToString(",")}\n")
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }

        companion object {
            fun read(f: File): PartState? = runCatching {
                if (!f.isFile) return null
                val kv = f.readLines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                PartState(
                    kv.getValue("total").toLong(), kv.getValue("chunk").toLong(), kv["validator"]?.ifBlank { null },
                    kv["done"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toSortedSet(),
                )
            }.getOrNull()
        }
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

        /** Zayıf ETag'ler (W/) bayt eşitliğini garanti etmediği için If-Range'de kullanılmaz; Last-Modified'a düşülür. */
        internal fun validatorOf(etag: String?, lastModified: String?): String? =
            etag?.takeIf { it.isNotBlank() && !it.startsWith("W/") } ?: lastModified?.takeIf { it.isNotBlank() }
    }
}
