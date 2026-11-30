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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    /** Bu kadar süre bayt gelmeyen segment bağlantısı kesilip yeniden istenir. */
    private val stallMs: Long = 8_000,
) {
    suspend fun download(
        segments: List<HlsSegment>,
        headers: Map<String, String>,
        workDir: File,
        listener: ProgressListener?,
        initialChannels: Int = 32,
    ): List<File> = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "HLS segment listesi boş.")
        workDir.mkdirs()
        val gate = AdaptiveGate(initialChannels, min = 4, max = MAX_CHANNELS)
        fun fileOf(seg: HlsSegment) = File(workDir, "seg_%05d.seg".format(seg.index))
        // Önceki denemeden kalan segmentler baştan sayılır: ilerleme yeniden denemede 0'a düşmez.
        val already = segments.filter { fileOf(it).let { f -> f.exists() && f.length() > 0 } }
        val completed = AtomicInteger(already.size)
        val bytes = AtomicLong(already.sumOf { fileOf(it).length() })
        val shown = AtomicLong(bytes.get())
        val anyOk = java.util.concurrent.atomic.AtomicBoolean(already.isNotEmpty())
        if (already.isNotEmpty()) listener?.onProgress(DownloadProgress(JobState.Downloading, completed.get().toDouble() / segments.size, bytes.get(), null, "Kaldığı yerden devam"))
        val inflight = java.util.concurrent.ConcurrentHashMap<Any, RangeDownloader.Inflight>()
        val stats = coroutineContext[JobStats]
        stats?.mode = "HLS"; stats?.segments?.addAndGet(segments.size)
        coroutineScope {
            val watchdog = launch {
                while (isActive) {
                    delay(minOf(1_000L, stallMs / 2))
                    val now = System.currentTimeMillis()
                    inflight.values.forEach { f -> if (now - f.lastByte.get() > stallMs) { f.lastByte.set(now); stats?.stalls?.incrementAndGet(); f.resp.abort() } }
                }
            }
            try {
                val skip = already.mapTo(HashSet()) { it.index }
                val onBytes: (Long) -> Unit = { n ->
                    // Bayt okundukça bildirilir: büyük segmentlerde hız "0 Mbps"e düşmüş gibi görünmez.
                    val b = bytes.addAndGet(n)
                    synchronized(shown) {
                        val v = maxOf(shown.get(), b); shown.set(v)
                        listener?.onProgress(DownloadProgress(JobState.Downloading, completed.get().toDouble() / segments.size, v, null, "Parça ${completed.get()}/${segments.size} • ${gate.currentLimit} bağlantı"))
                    }
                }
                suspend fun one(seg: HlsSegment): Throwable? = try {
                    val t0 = System.currentTimeMillis()
                    val (_, throttled) = fetchSegment(seg, headers, fileOf(seg), gate, anyOk, inflight, onBytes)
                    anyOk.set(true)
                    if (!throttled) gate.reportSuccess(System.currentTimeMillis() - t0)
                    val c = completed.incrementAndGet()
                    synchronized(shown) { listener?.onProgress(DownloadProgress(JobState.Downloading, c.toDouble() / segments.size, shown.get(), null, "Parça $c/${segments.size} • ${gate.currentLimit} bağlantı")) }
                    null
                } catch (e: CancellationException) { throw e
                } catch (e: DownloadException) {
                    if (e.kind == ErrorKind.Unsupported || e.kind == ErrorKind.Storage) throw e
                    e // bu segment sonraya bırakılır; diğerleri inmeye devam eder
                }
                var pending = segments.filter { it.index !in skip }
                var lastErrors: List<Throwable> = emptyList()
                // 1. tur: hepsi paralel. Sonraki turlar: yalnız başarısız segmentler, artan beklemeyle (bağlantı düzelince iner).
                for (round in 0..RETRY_ROUNDS) {
                    if (round > 0) {
                        val wait = ROUND_WAIT_MS[round - 1] * retryDelayMs / 400
                        listener?.onProgress(DownloadProgress(JobState.Downloading, completed.get().toDouble() / segments.size, shown.get(), null,
                            "${pending.size} parça yeniden deneniyor (${round}/$RETRY_ROUNDS)"))
                        delay(wait)
                    }
                    val results = pending.map { seg -> async(NetDispatcher.io) { seg to one(seg) } }.awaitAll()
                    val failed = results.filter { it.second != null }
                    if (failed.isEmpty()) { pending = emptyList(); break }
                    val progressed = failed.size < pending.size
                    pending = failed.map { it.first }
                    lastErrors = failed.mapNotNull { it.second }
                    // Hiçbir segment inmiyorsa ve hata gerçek bir ret ise beklemenin anlamı yok.
                    if (!progressed && round > 0 && lastErrors.all { (it as? DownloadException)?.httpCode in setOf(401, 403, 404, 410) }) break
                }
                if (pending.isNotEmpty()) {
                    throw lastErrors.firstOrNull() as? DownloadException
                        ?: DownloadException(ErrorKind.Network, "${pending.size} parça indirilemedi. Tamamlanan parçalar korunuyor; yeniden deneyin.")
                }
            } finally { watchdog.cancel() }
        }
        segments.sortedBy { it.index }.map { fileOf(it) }
    }

    /**
     * Bir segmenti indirir. Bağlantı izni her denemede ayrı alınır (beklerken başkası çalışır);
     * 429/503 ve çok bağlantıdaki 401/403 "yavaşla" sayılır; sıradan kopmalar bağlantı sayısını düşürmez.
     */
    private suspend fun fetchSegment(
        seg: HlsSegment, headers: Map<String, String>, done: File, gate: AdaptiveGate,
        anyOk: java.util.concurrent.atomic.AtomicBoolean, inflight: java.util.concurrent.ConcurrentHashMap<Any, RangeDownloader.Inflight>,
        onBytes: (Long) -> Unit = {},
    ): Pair<Long, Boolean> {
        val part = File(done.path.removeSuffix(".seg") + ".part")
        var lastError: Throwable? = null
        var throttled = false
        val stats = coroutineContext[JobStats]
        var netFailures = 0
        var denied = 0
        var deniedAtMin = 0
        fun denialIsFatal() = deniedAtMin >= 6 || denied >= 30 || (!anyOk.get() && denied >= 6 && gate.currentLimit <= 4)
        while (true) {
            coroutineContext.ensureActive()
            gate.acquire()
            stats?.requests?.incrementAndGet(); stats?.peak(gate.activeCount.get())
            val key = Any()
            try {
                http.open(seg.url, headers, "GET", seg.byteRange).use { r ->
                    when {
                        r.code == 429 || r.code == 503 -> { throttled = true; stats?.throttled?.incrementAndGet(); gate.reportThrottle(); throw httpError(r.code, seg.url) }
                        r.code == 401 || r.code == 403 -> {
                            denied++; throttled = true; stats?.denied?.incrementAndGet()
                            if (gate.currentLimit <= 4) deniedAtMin++
                            if (!denialIsFatal()) gate.reportThrottle()
                            throw httpError(r.code, seg.url)
                        }
                        r.code !in 200..299 -> throw httpError(r.code, seg.url)
                    }
                    if (seg.byteRange != null && r.code != 206) throw DownloadException(ErrorKind.Unsupported, "Sunucu HLS bayt aralığı isteğini desteklemiyor.")
                    deniedAtMin = 0
                    val watch = RangeDownloader.Inflight(r, AtomicLong(System.currentTimeMillis()))
                    inflight[key] = watch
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
                            watch.lastByte.set(System.currentTimeMillis())
                            onBytes(n.toLong())
                        }
                    }
                    if (written == 0L) throw DownloadException(ErrorKind.Network, "Segment boş indi.")
                    if (expected != null && written != expected) throw DownloadException(ErrorKind.Network, "Segment yarıda kesildi.")
                    if (!part.renameTo(done)) throw DownloadException(ErrorKind.Storage, "Segment kaydedilemedi.")
                    return written to throttled
                }
            } catch (e: CancellationException) { part.delete(); throw e
            } catch (e: DownloadException) {
                part.delete()
                if (e.kind == ErrorKind.NotFound || e.kind == ErrorKind.Unsupported || e.kind == ErrorKind.Storage || e.httpCode == 410) throw e
                if (e.httpCode in setOf(401, 403) && denialIsFatal()) throw e
                lastError = e
                if (e.httpCode == null || e.kind == ErrorKind.Network || e.kind == ErrorKind.Timeout) { netFailures++; stats?.netErrors?.incrementAndGet() }
            } catch (e: Exception) { part.delete(); lastError = e; netFailures++; stats?.netErrors?.incrementAndGet()
            } finally {
                inflight.remove(key)
                gate.release()
            }
            if (netFailures > MAX_ATTEMPTS) {
                throw DownloadException(ErrorKind.Network, "Bağlantı birkaç dakikadır kesik olduğu için indirme durdu. Tamamlanan parçalar korunuyor; bağlantı gelince kendiliğinden devam eder.", lastError)
            }
            delay(if (throttled) minOf(retryDelayMs * 4 * (denied + 1), 8_000L) else minOf(retryDelayMs * (1L shl minOf(netFailures - 1, 5).coerceAtLeast(0)), 15_000L))
        }
    }

    /** Kısa kopmalar (mobil ağ, CDN anlık hatası) işi düşürmesin: üstel bekleme ile ~2 dakikaya kadar denenir. */
    companion object {
        const val MAX_ATTEMPTS = 12
        /** Başarısız segmentler diğerleri bitince bu kadar tur daha denenir (bekleme: 3 sn, 15 sn, 45 sn). */
        const val RETRY_ROUNDS = 3
        private val ROUND_WAIT_MS = longArrayOf(3_000, 15_000, 45_000)
        /** HLS segmentleri ayrı dosyalar: yavaş başlangıçla 96 bağlantıya kadar çıkılır, sunucu sınır koyarsa düşülür. */
        const val MAX_CHANNELS = 96
    }
}

/** `DownloadHlsSegmentsAsync` sonundaki ikili birleştirme ve kap tespiti. */
object SegmentMerger {
    enum class Container(val ext: String) { Fmp4("mp4"), Ts("ts"), Adts("aac"), Unknown("bin") }

    private val isoBoxes = setOf("ftyp", "styp", "sidx", "moof", "moov", "emsg", "prft")

    /** Verinin [off] konumundan gerçek medya mı başlıyor (TS senkronu ya da ISO kutusu)? */
    private fun mediaStartsAt(d: ByteArray, n: Int, off: Int): Container? {
        if (off < 0 || off + 8 > n) return null
        if (d[off] == 0x47.toByte()) {
            val more = (1..2).count { k -> off + k * 188 < n && d[off + k * 188] == 0x47.toByte() }
            val possible = (1..2).count { k -> off + k * 188 < n }
            if (more == possible) return Container.Ts
        }
        val type = String(d, off + 4, 4, Charsets.ISO_8859_1)
        if (type in isoBoxes) {
            val size = ((d[off].toLong() and 0xFF) shl 24) or ((d[off + 1].toLong() and 0xFF) shl 16) or ((d[off + 2].toLong() and 0xFF) shl 8) or (d[off + 3].toLong() and 0xFF)
            if (size == 1L || size >= 8) return Container.Fmp4
        }
        if (d[off] == 0xFF.toByte() && (d[off + 1].toInt() and 0xF6) == 0xF0) return Container.Adts
        if (d[off] == 'I'.code.toByte() && d[off + 1] == 'D'.code.toByte() && d[off + 2] == '3'.code.toByte()) return Container.Adts
        return null
    }

    /**
     * Segmentin önüne yapıştırılmış sahte resmi atlar (PNG, JPEG, GIF, BMP — "resim sunucusu" hilesi; N_m3u8DL-RE ile
     * aynı yaklaşım). PNG parçaları IEND'e kadar yürünür; diğerlerinde bitiş işaretinden sonra medya aranır.
     * Bulunamazsa ilk [d] içinde ardışık 3 TS paketi ya da ISO kutusu taranır. Dönen: (başlangıç, kap) ya da null.
     */
    fun payload(d: ByteArray, n: Int): Pair<Int, Container>? {
        mediaStartsAt(d, n, 0)?.let { return 0 to it }
        fun u32(i: Int) = ((d[i].toLong() and 0xFF) shl 24) or ((d[i + 1].toLong() and 0xFF) shl 16) or ((d[i + 2].toLong() and 0xFF) shl 8) or (d[i + 3].toLong() and 0xFF)
        // PNG: 8 bayt imza + parçalar (uzunluk, tür, veri, CRC) … IEND
        if (n > 8 && d[0] == 0x89.toByte() && d[1] == 'P'.code.toByte() && d[2] == 'N'.code.toByte() && d[3] == 'G'.code.toByte()) {
            var i = 8
            while (i + 12 <= n) {
                val len = u32(i); val type = String(d, i + 4, 4, Charsets.ISO_8859_1)
                if (len < 0 || len > n) break
                i += 12 + len.toInt()
                if (type == "IEND") { mediaStartsAt(d, n, i)?.let { return i to it }; break }
            }
        }
        // JPEG (FF D8 … FF D9), GIF ("GIF8" … 0x3B): bitiş işaretinin hemen ardından medya
        val jpeg = n > 2 && d[0] == 0xFF.toByte() && d[1] == 0xD8.toByte()
        val gif = n > 6 && d[0] == 'G'.code.toByte() && d[1] == 'I'.code.toByte() && d[2] == 'F'.code.toByte()
        if (jpeg || gif) {
            for (i in 2 until n - 8) {
                val endHere = if (jpeg) d[i] == 0xFF.toByte() && d[i + 1] == 0xD9.toByte() else d[i] == 0x3B.toByte()
                if (endHere) { val at = i + if (jpeg) 2 else 1; mediaStartsAt(d, n, at)?.let { return at to it } }
            }
        }
        // BMP: "BM" + dosya boyutu (küçük sonlu)
        if (n > 6 && d[0] == 'B'.code.toByte() && d[1] == 'M'.code.toByte()) {
            val size = (d[2].toInt() and 0xFF) or ((d[3].toInt() and 0xFF) shl 8) or ((d[4].toInt() and 0xFF) shl 16) or ((d[5].toInt() and 0xFF) shl 24)
            mediaStartsAt(d, n, size)?.let { return size to it }
        }
        // Genel tarama: ardışık TS paketleri ya da ISO kutusu
        val limit = n - 8
        for (i in 1 until limit) {
            if (d[i] == 0x47.toByte() && i + 376 < n && d[i + 188] == 0x47.toByte() && d[i + 376] == 0x47.toByte()) return i to Container.Ts
            if (d[i + 4] == 'm'.code.toByte() || d[i + 4] == 'f'.code.toByte() || d[i + 4] == 's'.code.toByte()) {
                val t = String(d, i + 4, 4, Charsets.ISO_8859_1)
                if (t == "ftyp" || t == "moof" || t == "styp") return i to Container.Fmp4
            }
        }
        return null
    }

    fun detect(first: File): Container {
        val probe = ByteArray(PROBE)
        val n = first.inputStream().use { readUpTo(it, probe) }
        if (n < 8) return Container.Unknown
        return payload(probe, n)?.second ?: Container.Unknown
    }

    /** Masaüstündeki `FindMpegTsSyncOffset` (geriye uyumluluk için). */
    fun findMpegTsSyncOffset(data: ByteArray, length: Int): Int = payload(data, length)?.takeIf { it.second == Container.Ts }?.first ?: 0

    private fun readUpTo(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) { val r = input.read(buf, total, buf.size - total); if (r < 0) break; total += r }
        return total
    }

    private const val PROBE = 2 * 1024 * 1024

    /**
     * Kopyasız birleştirme: segmentler tek dosyada birleştirilmez, sırası ve (sahte resim atlanmış) başlangıç
     * konumlarıyla bir dizin dosyası (.vfcat) yazılır. Android tarafı bunu tek dosyaymış gibi okur (MediaDataSource);
     * 4 GB'lık filmde 4 GB okuma + 4 GB yazma tasarrufu.
     */
    suspend fun writeIndex(files: List<File>, outBase: File): Pair<File, Container> = withContext(Dispatchers.IO) {
        require(files.isNotEmpty())
        val container = files.take(3).map { detect(it) }.firstOrNull { it != Container.Unknown } ?: Container.Unknown
        val out = File(outBase.path + "." + container.ext + ".vfcat")
        val buf = ByteArray(PROBE)
        out.bufferedWriter().use { w ->
            for (f in files) {
                coroutineContext.ensureActive()
                val n = f.inputStream().use { readUpTo(it, buf) }
                val off = if (container != Container.Unknown && n > 0) payload(buf, n)?.first ?: 0 else 0
                if (off > 0) coroutineContext[JobStats]?.fakeHeaders?.incrementAndGet()
                w.write("${f.absolutePath}\t$off\t${f.length() - off}\n")
            }
        }
        out to container
    }

    /** Dizindeki parçaları gerçek tek dosyaya yazar (yedek yöntemler ve .ts olarak kaydetme için). */
    fun materialize(index: File, out: File) {
        val buf = ByteArray(1 shl 20)
        FileOutputStream(out, false).use { os ->
            SegmentIndex.read(index).forEach { p ->
                java.io.RandomAccessFile(p.file, "r").use { raf ->
                    raf.seek(p.offset); var left = p.length
                    while (left > 0) { val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; os.write(buf, 0, n); left -= n }
                }
            }
        }
    }

    suspend fun merge(files: List<File>, outBase: File, progress: (Double) -> Unit = {}): Pair<File, Container> = withContext(Dispatchers.IO) {
        require(files.isNotEmpty())
        // İlk dosya fMP4 init segmenti olabilir; kap türünü medya segmentlerinden de kontrol et.
        val container = files.take(3).map { detect(it) }.firstOrNull { it != Container.Unknown } ?: Container.Unknown
        val out = File(outBase.path + "." + container.ext)
        val buf = ByteArray(PROBE)
        var lastTick = 0L
        FileOutputStream(out, false).use { os ->
            for ((fi, f) in files.withIndex()) {
                coroutineContext.ensureActive()
                val now = System.currentTimeMillis()
                if (now - lastTick > 500) { lastTick = now; progress(fi.toDouble() / files.size) }
                f.inputStream().use { input ->
                    val first = readUpTo(input, buf)
                    if (first > 0) {
                        // Her segmentin önündeki sahte resim ayrı ayrı atılır (her parçada tekrar eder).
                        val off = if (container != Container.Unknown) payload(buf, first)?.first ?: 0 else 0
                        if (off > 0) coroutineContext[JobStats]?.fakeHeaders?.incrementAndGet()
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

/** .vfcat dizini: her satır "yol<TAB>başlangıç<TAB>uzunluk". */
object SegmentIndex {
    data class Part(val file: File, val offset: Long, val length: Long)
    fun isIndex(f: File) = f.name.endsWith(".vfcat")
    fun read(index: File): List<Part> = index.readLines().filter { it.isNotBlank() }.map { l ->
        val (p, o, n) = l.split('\t'); Part(File(p), o.toLong(), n.toLong())
    }
    /** Dizinin işaret ettiği kap türü ("video_merged.ts.vfcat" → "ts"). */
    fun containerExt(index: File) = index.name.removeSuffix(".vfcat").substringAfterLast('.')
}
