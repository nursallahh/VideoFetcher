package io.github.nursallahh.videofetcher.core.download

import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.ProgressListener
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.readNBytesCompat
import io.github.nursallahh.videofetcher.core.net.httpError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    /** Bir bağlantıdan bu kadar süre hiç bayt gelmezse kesilip aynı yerden yeniden istenir (takılan bağlantı = "0'a düşme"). */
    private val stallMs: Long = 8_000,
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
        initialChannels: Int = 32,
        resume: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        val probe = probe(url, headers)
        destination.parentFile?.mkdirs()
        val total = probe.totalBytes
        val part = File(destination.path + ".part")
        val stateFile = File(destination.path + ".part.state")
        val chunk = chunkSizeFor(total ?: 0)
        val previous = if (resume) PartState.read(stateFile) else null
        // CDN'lerde her uç sunucu farklı ETag verebilir: doğrulayıcı tutmasa da tamamlanmış parçalardan örnek
        // alınıp karşılaştırılır; içerik aynıysa kaldığı yerden devam edilir (eskiden baştan iniyordu).
        val sameShape = previous != null && part.exists() && total != null && previous.total == total && previous.chunk == chunk && probe.supportsRange
        val canReuse = sameShape && (previous!!.validator == probe.validator || samplesMatch(url, headers, part, previous, total!!))
        if (!canReuse) { part.delete(); stateFile.delete() }
        if (total != null) ensureSpace(destination.parentFile ?: destination, total - (if (canReuse) part.length() else 0))
        val state = if (canReuse) previous!! else PartState(total ?: -1, chunk, probe.validator, sortedSetOf())
        if (resume && !canReuse && total != null && probe.supportsRange) state.write(stateFile)
        try {
            if (!probe.supportsRange || total == null || total <= chunk) {
                val resumable = resume && probe.supportsRange && total != null
                coroutineContext[JobStats]?.mode = "tek bağlantı (sunucu parçalı indirmeye izin vermiyor)"
                singleStream(url, headers, part, total, listener, if (resumable) probe.validator else null, resumable)
            } else {
                try {
                    coroutineContext[JobStats]?.mode = "paralel"
                    parallel(url, headers, part, total, chunk, initialChannels, listener, state, if (resume) stateFile else null, fresh = !canReuse,
                        finalUrl = probe.finalUrl,
                        useIfRange = canReuse && previous?.validator == probe.validator)
                } catch (_: RangeNotHonored) {
                    // Sunucu Accept-Ranges dediği halde 200 döndü ya da dosya değişti (If-Range): tek bağlantıyla baştan.
                    part.delete(); stateFile.delete()
                    coroutineContext[JobStats]?.mode = "tek bağlantı (sunucu aralık isteğini yok saydı)"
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
        state: PartState, stateFile: File?, fresh: Boolean, useIfRange: Boolean = true, finalUrl: String? = null,
    ) = coroutineScope {
        // Yönlendirmeli adreslerde (ör. "video.php?id=…" → CDN) parçalar doğrudan son adresten istenir: her parça için
        // yönlendirici yeniden çağrılmaz (yavaş/sınırlı yönlendiriciler hızı düşürüyordu). Son adres reddederse asıl adrese dönülür.
        val urls = UrlChoice(url, finalUrl)
        val stats = coroutineContext[JobStats]
        if (fresh || part.length() != total) RandomAccessFile(part, "rw").use { raf -> raf.setLength(total) }
        val ranges = generateSequence(0L) { it + chunk }.takeWhile { it < total }.map { it..minOf(it + chunk - 1, total - 1) }.toList()
        val gate = AdaptiveGate(initial, min = 4, max = MAX_CHANNELS)
        val doneSet = synchronized(state) { state.done.toSet() }
        val chunkLen = { r: LongRange -> r.last - r.first + 1 }
        // Yarım parçalar: kayıtlı ofset parça boyunu aşmıyorsa oradan devam edilir.
        val startAt = HashMap<Int, Long>()
        synchronized(state) {
            ranges.forEachIndexed { i, r -> val p = state.partial[i]; if (i !in doneSet && p != null && p in 1 until chunkLen(r)) startAt[i] = p }
            state.partial.clear(); state.partial.putAll(startAt)
        }
        val progress = java.util.concurrent.ConcurrentHashMap<Int, AtomicLong>()
        startAt.forEach { (i, p) -> progress[i] = AtomicLong(p) }
        val done = AtomicLong(ranges.withIndex().filter { it.index in doneSet }.sumOf { chunkLen(it.value) } + startAt.values.sum())
        // İlerleme hiçbir zaman geri gitmez: eşzamanlı iş parçacıkları farklı sırayla bildirse de en büyük değer gösterilir.
        val shown = AtomicLong(done.get())
        val anyChunkOk = java.util.concurrent.atomic.AtomicBoolean(doneSet.isNotEmpty())
        if (done.get() > 0) listener?.onProgress(DownloadProgress(JobState.Downloading, done.get().toDouble() / total, done.get(), total, "Kaldığı yerden devam"))
        fun saveState() {
            if (stateFile == null) return
            synchronized(state) {
                progress.forEach { (i, a) -> if (i !in state.done) state.partial[i] = a.get() }
                state.write(stateFile)
            }
        }
        // Yarım parçaların ilerlemesi düzenli kaydedilir: uygulama kapansa da indirilen bayt kaybolmaz.
        val saver = if (stateFile != null) launch { while (isActive) { delay(STATE_SAVE_MS); runCatching { saveState() } } } else null
        // Takılma bekçisi: veri gelmeyen bağlantı okuma zaman aşımını (20-30 sn) beklemeden kesilir, parça kaldığı yerden sürer.
        val inflight = java.util.concurrent.ConcurrentHashMap<Any, Inflight>()
        val watchdog = launch {
            while (isActive) {
                delay(minOf(1_000L, stallMs / 2))
                val now = System.currentTimeMillis()
                inflight.values.forEach { f -> if (now - f.lastByte.get() > stallMs) { f.lastByte.set(now); stats?.stalls?.incrementAndGet(); f.resp.abort() } }
            }
        }
        // Parçalarda If-Range kullanılmaz: CDN uç sunucuları farklı ETag verince her parça için tüm dosya gönderiliyordu.
        // Dosyanın değişmediği devam başında tamamlanmış parçalardan örnekle doğrulanır (samplesMatch).
        val chunkHeaders = headers
        // Parça → kalan alt parça sayısı (iş çalma ile bölünen parça, iki yarısı da bitince tamamlanır).
        val outstanding = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()
        val active = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Piece, Boolean>())
        val onBytes: (Long) -> Unit = { n ->
            val d = done.addAndGet(n)
            synchronized(shown) {
                val v = maxOf(shown.get(), d); shown.set(v)
                listener?.onProgress(DownloadProgress(JobState.Downloading, v.toDouble() / total, v, total, "${gate.currentLimit} bağlantı"))
            }
        }
        suspend fun runPiece(pc: Piece) {
            val t0 = System.currentTimeMillis()
            val throttled = try { fetchChunkWithRetry(urls, chunkHeaders, part, pc, gate, anyChunkOk, inflight, onBytes) } finally { active.remove(pc) }
            anyChunkOk.set(true)
            if (!throttled) gate.reportSuccess(System.currentTimeMillis() - t0)
            if (outstanding.getValue(pc.slot).decrementAndGet() == 0) {
                progress.remove(pc.slot)
                synchronized(state) { state.done += pc.slot; state.partial.remove(pc.slot); if (stateFile != null) state.write(stateFile) }
            }
        }
        val deferred = java.util.concurrent.ConcurrentLinkedQueue<Pair<Piece, DownloadException>>()
        suspend fun safeRun(pc: Piece) {
            try { runPiece(pc) } catch (e: DownloadException) {
                if (e.kind == ErrorKind.Storage) throw e
                deferred += pc to e // bu parça sonraya; diğer kanallar inmeye devam eder
            }
        }
        /** Bekleyen parça kalmadıysa en çok işi kalan parçanın ikinci yarısını üstlenir (sondaki "%99'da takılma"yı önler). */
        fun steal(): Piece? {
            if (gate.waiting.get() > 0 || gate.recentlyThrottled(3_000)) return null
            val victim = active.maxByOrNull { it.remaining() } ?: return null
            val half = victim.splitOff(MIN_STEAL) ?: return null
            outstanding.getValue(half.slot).incrementAndGet()
            active += half
            return half
        }
        try {
            ranges.withIndex().filter { it.index !in doneSet }.map { (i, range) ->
                val counter = progress.getOrPut(i) { AtomicLong(0) }
                val pc = Piece(i, range.first, range.last, counter)
                outstanding[i] = java.util.concurrent.atomic.AtomicInteger(1)
                active += pc
                async(NetDispatcher.io) {
                    safeRun(pc)
                    while (true) { val h = steal() ?: break; safeRun(h) }
                }
            }.awaitAll()
            // Takılan/hatalı parçalar diğerlerini durdurmaz: hepsi bitince kalan parçalar artan beklemeyle yeniden denenir
            // (inen kısmın sonundan devam eder). Dosya parçaların yerine yazıldığı için sıra her zaman doğrudur.
            for (round in 1..RETRY_ROUNDS) {
                if (deferred.isEmpty()) break
                // Hepsi gerçek ret (süresi dolan bağlantı) ise beklemek yerine hemen bildirilir: bağlantı tazelenir.
                if (deferred.all { it.second.httpCode in setOf(401, 403, 404, 410) }) break
                val batch = generateSequence { deferred.poll() }.toList()
                listener?.onProgress(DownloadProgress(JobState.Downloading, shown.get().toDouble() / total, shown.get(), total,
                    "${batch.size} parça yeniden deneniyor ($round/$RETRY_ROUNDS)"))
                delay(ROUND_WAIT_MS[round - 1] * retryDelayMs / 400)
                batch.map { (pc, _) -> async(NetDispatcher.io) { active += pc; safeRun(pc) } }.awaitAll()
            }
            deferred.peek()?.let { throw it.second }
        } finally {
            saver?.cancel(); watchdog.cancel()
            // Durdurma/hata: o ana kadar inen yarım parçalar da kaydedilir.
            withContext(NonCancellable) { runCatching { saveState() } }
        }
    }

    /** Doğrulayıcı (ETag) değişmişse: tamamlanmış ilk ve son parçadan 64 KB örnek sunucudakiyle aynı mı? */
    private fun samplesMatch(url: String, headers: Map<String, String>, part: File, st: PartState, total: Long): Boolean = runCatching {
        // Örnek bölgeler: ilk/son tamamlanmış parça ve en büyük yarım parça (yalnız yarım parça varsa da devam edilebilsin).
        val picks = buildList {
            st.done.firstOrNull()?.let { add(it to st.chunk) }
            st.done.lastOrNull()?.let { add(it to st.chunk) }
            st.partial.maxByOrNull { it.value }?.let { add(it.key to it.value) }
        }.distinctBy { it.first }
        if (picks.isEmpty()) return false
        picks.all { (idx, have) ->
            val start = idx * st.chunk
            val end = minOf(start + 65_535, total - 1, start + have - 1)
            val remote = http.open(url, headers, "GET", start..end).use { r ->
                if (r.code != 206) return false
                r.body?.readNBytesCompat((end - start + 1).toInt()) ?: return false
            }
            val local = ByteArray(remote.size)
            RandomAccessFile(part, "r").use { it.seek(start); it.readFully(local) }
            remote.contentEquals(local)
        }
    }.getOrDefault(false)

    /**
     * Bir parçayı indirir. Dayanıklılık kuralları (CDN simülasyonuyla doğrulandı):
     * - Bağlantı koparsa parça baştan değil, inen kısmın sonundan istenir; bağlantı sayısı düşürülmez.
     * - 429/503 ve çok bağlantıda gelen 401/403 "yavaşla" demektir: bağlantı sayısı yarıya iner ve yeniden denenir.
     * - Yük altında Range'i yok sayıp 200 dönen sunucu: başka parçalar başarıyla indiyse geçici sayılır (baştan başlanmaz).
     * true: parça sırasında hız sınırlamasıyla karşılaşıldı.
     */
    private suspend fun fetchChunkWithRetry(
        urls: UrlChoice, headers: Map<String, String>, part: File, pc: Piece, gate: AdaptiveGate,
        anyChunkOk: java.util.concurrent.atomic.AtomicBoolean,
        inflight: java.util.concurrent.ConcurrentHashMap<Any, Inflight>, onBytes: (Long) -> Unit,
    ): Boolean {
        var throttled = false
        var lastError: Throwable? = null
        val stats = coroutineContext[JobStats]
        var netFailures = 0
        var denied = 0
        var deniedAtMin = 0 // en düşük bağlantı sayısındayken art arda gelen ret: bağlantının süresi gerçekten dolmuş demektir
        fun denialIsFatal() = deniedAtMin >= 6 || denied >= 30 || (!anyChunkOk.get() && denied >= 6 && gate.currentLimit <= 4)
        var ignoredRange = 0
        while (true) {
            coroutineContext.ensureActive()
            if (pc.isComplete()) return throttled
            val from = pc.start + pc.got.get()
            val to = pc.end
            val url = urls.current
            val gotBefore = pc.got.get()
            gate.acquire()
            stats?.requests?.incrementAndGet(); stats?.peak(gate.activeCount.get())
            val key = Any()
            var opened = false
            try {
                http.open(url, headers, "GET", from..to).use { r ->
                    opened = true
                    if (r.code == 206) deniedAtMin = 0
                    val watch = Inflight(r, AtomicLong(System.currentTimeMillis()))
                    inflight[key] = watch
                    when {
                        r.code in setOf(401, 403, 404, 410) && urls.fallback() ->
                            throw DownloadException(ErrorKind.Network, "Yönlendirilen adres reddetti; asıl adrese dönülüyor.")
                        r.code == 429 || r.code == 503 -> { throttled = true; stats?.throttled?.incrementAndGet(); gate.reportThrottle(); throw httpError(r.code, url) }
                        r.code == 401 || r.code == 403 -> {
                            // Çok bağlantıda erişim reddi: önce yavaşla; en düşük bağlantıda da sürerse gerçek red.
                            denied++; throttled = true; stats?.denied?.incrementAndGet()
                            if (gate.currentLimit <= 4) deniedAtMin++
                            if (denialIsFatal()) throw httpError(r.code, url)
                            gate.reportThrottle(); throw httpError(r.code, url)
                        }
                        r.code in 200..299 && r.code != 206 -> {
                            ignoredRange++
                            if (!anyChunkOk.get() && ignoredRange >= 2) throw RangeNotHonored()
                            throttled = true; gate.reportThrottle()
                            throw DownloadException(ErrorKind.Network, "Sunucu aralık isteğini bu kez yok saydı.")
                        }
                        r.code != 206 -> throw httpError(r.code, url)
                    }
                    val cr = r.contentRange
                    if (cr != null && (cr.first != from || cr.second != to)) {
                        throw DownloadException(ErrorKind.Http, "Sunucu farklı bir bayt aralığı döndürdü.")
                    }
                    RandomAccessFile(part, "rw").use { raf ->
                        raf.seek(from)
                        val input = r.body ?: throw DownloadException(ErrorKind.Network, "Boş parça yanıtı.")
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            coroutineContext.ensureActive()
                            // Parçanın sonu iş çalma ile kısalmış olabilir: yalnız kendi payına düşen kadar okunur.
                            val want = pc.allowance(buf.size)
                            if (want <= 0) break
                            val n = input.read(buf, 0, want)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            pc.got.addAndGet(n.toLong())
                            watch.lastByte.set(System.currentTimeMillis())
                            onBytes(n.toLong())
                        }
                    }
                    if (!pc.isComplete()) throw DownloadException(ErrorKind.Network, "Parça eksik indi (${pc.got.get()} / ${pc.length()}).")
                }
                return throttled
            } catch (e: CancellationException) { throw e
            } catch (e: RangeNotHonored) { throw e
            } catch (e: DownloadException) {
                if (e.kind == ErrorKind.NotFound || e.httpCode == 410 || e.httpCode == 416) throw e
                if (e.httpCode in setOf(401, 403) && denialIsFatal()) throw e
                lastError = e
                if (e.httpCode == null || e.kind == ErrorKind.Network || e.kind == ErrorKind.Timeout) { netFailures++; stats?.netErrors?.incrementAndGet() }
                // Yanıt bile gelmeden reddedilen bağlantı: sunucu bağlantı sınırına dayandı (AIMD "kayıp" sinyali).
                if (!opened && e.httpCode == null) gate.reportThrottle()
            } catch (e: Exception) {
                lastError = e; netFailures++; stats?.netErrors?.incrementAndGet()
                if (!opened) gate.reportThrottle()
            } finally {
                inflight.remove(key)
                gate.release()
            }
            // İlerleme kaydeden deneme sayılmaz: yalnız art arda hiç bayt getirmeyen denemeler indirmeyi durdurabilir.
            if (pc.got.get() > gotBefore) netFailures = minOf(netFailures, 1)
            if (netFailures > MAX_ATTEMPTS) {
                throw lastError as? DownloadException ?: DownloadException(ErrorKind.Network, "Bağlantı birkaç dakikadır kesik olduğu için indirme durdu. İnen kısım korunuyor; bağlantı gelince kendiliğinden devam eder.", lastError)
            }
            // Kopma: kısa bekle (bağlantı sayısı korunur). Yavaşla sinyali: daha uzun bekle.
            delay(if (throttled) minOf(retryDelayMs * 4 * (denied + 1), 8_000L) else minOf(retryDelayMs * netFailures, 5_000L))
        }
    }

    /**
     * İndirilen bir bayt aralığı. [got]: [start]'tan itibaren diske ardışık yazılmış bayt.
     * [end] iş çalma ile küçülebilir; bölme, okunmakta olan arabelleğin ötesinden yapılır, böylece iki bağlantı aynı baytı yazmaz.
     */
    internal class Piece(val slot: Int, val start: Long, end: Long, val got: AtomicLong) {
        @Volatile var end: Long = end; private set
        @Synchronized fun length() = end - start + 1
        @Synchronized fun remaining() = end - (start + got.get()) + 1
        @Synchronized fun isComplete() = got.get() >= end - start + 1
        @Synchronized fun allowance(max: Int): Int = minOf(max.toLong(), end - (start + got.get()) + 1).toInt()
        /** Kalanın ikinci yarısını yeni parça olarak ayırır; kalan [minPiece]'ın iki katından azsa null. */
        @Synchronized fun splitOff(minPiece: Long): Piece? {
            val pos = start + got.get() + BUFFER // okunmakta olan arabellek bu sınırı aşamaz
            val rem = end - pos + 1
            if (rem < 2 * minPiece) return null
            val mid = pos + rem / 2
            val half = Piece(slot, mid, end, AtomicLong(0))
            end = mid - 1
            return half
        }
    }

    /** Parçaların istendiği adres: önce yönlendirme sonrası adres, reddedilirse asıl adres. */
    internal class UrlChoice(private val original: String, final: String?) {
        @Volatile var current: String = final?.takeIf { it.startsWith("http") && it != original } ?: original
            private set
        /** Son adres reddedildi: asıl adrese geç. Zaten asıl adresteyse false. */
        fun fallback(): Boolean = synchronized(this) { if (current == original) false else { current = original; true } }
    }

    internal class Inflight(val resp: io.github.nursallahh.videofetcher.core.net.HttpResponse, val lastByte: AtomicLong)

    /** `.part.state`: hangi parçaların tamamlandığı. Satır tabanlı, bağımlılıksız biçim. */
    internal class PartState(
        val total: Long, val chunk: Long, val validator: String?, val done: java.util.SortedSet<Int>,
        /** Yarım kalan parçalar: parça no → baştan itibaren diske yazılmış bayt. Durdur/çökme sonrası parça ortasından devam. */
        val partial: MutableMap<Int, Long> = sortedMapOf(),
    ) {
        fun write(f: File) {
            val tmp = File(f.path + ".tmp")
            val p = partial.entries.filter { it.value > 0 && it.key !in done }.joinToString(",") { "${it.key}:${it.value}" }
            tmp.writeText("v2\ntotal=$total\nchunk=$chunk\nvalidator=${validator ?: ""}\ndone=${done.joinToString(",")}\npartial=$p\n")
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }

        companion object {
            fun read(f: File): PartState? = runCatching {
                if (!f.isFile) return null
                val kv = f.readLines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                PartState(
                    kv.getValue("total").toLong(), kv.getValue("chunk").toLong(), kv["validator"]?.ifBlank { null },
                    kv["done"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toSortedSet(),
                    kv["partial"].orEmpty().split(',').mapNotNull { e ->
                        val k = e.substringBefore(':').trim().toIntOrNull(); val v = e.substringAfter(':', "").trim().toLongOrNull()
                        if (k != null && v != null && v > 0) k to v else null
                    }.toMap(sortedMapOf()),
                )
            }.getOrNull()
        }
    }

    companion object {
        const val BUFFER = 128 * 1024
        const val MAX_ATTEMPTS = 10
        const val STATE_SAVE_MS = 1_000L
        /** Başarısız parçalar diğerleri bitince bu kadar tur daha denenir (bekleme: 3 sn, 15 sn, 45 sn). */
        const val RETRY_ROUNDS = 3
        private val ROUND_WAIT_MS = longArrayOf(3_000, 15_000, 45_000)
        /** İş çalmada bölünecek en küçük yarım (bundan küçük kalan için yeni bağlantı açmaya değmez). */
        const val MIN_STEAL = 256L * 1024
        const val SPACE_MARGIN = 50L * 1024 * 1024
        /** Doğrudan dosyada en çok 128 eşzamanlı bağlantı; sunucu sınır koyarsa (429/403/kopma) kendiliğinden düşer. */
        const val MAX_CHANNELS = 128

        /** 64 bağlantıyı besleyecek kadar parça olsun (dosya / ~128), ama parça başına istek yükü de küçük kalsın. */
        fun chunkSizeFor(total: Long): Long = (total / 256).coerceIn(1L * 1024 * 1024, 16L * 1024 * 1024)

        /** Zayıf ETag'ler (W/) bayt eşitliğini garanti etmediği için If-Range'de kullanılmaz; Last-Modified'a düşülür. */
        internal fun validatorOf(etag: String?, lastModified: String?): String? =
            etag?.takeIf { it.isNotBlank() && !it.startsWith("W/") } ?: lastModified?.takeIf { it.isNotBlank() }
    }
}
