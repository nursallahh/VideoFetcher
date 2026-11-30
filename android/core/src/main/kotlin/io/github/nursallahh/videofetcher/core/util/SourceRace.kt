package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "En hızlı kaynak": her kaynaktan birkaç saniyelik deneme indirmesi yapılır ve gerçek hız ölçülür
 * (bağlantı kurma süresi dahil). Doğrudan dosyada baştan, HLS'te listenin 4. segmentinden en çok [maxBytes].
 * Ölçüm dosyaya yazılmaz; kaynak başına ≈ 3 MB veri harcar.
 */
class SourceRace(private val http: HttpFetcher) {
    data class Speed(val candidateId: String, val bytesPerSec: Long, val firstByteMs: Long)

    suspend fun measure(c: MediaCandidate, budgetMs: Long = 4_000, maxBytes: Int = 3 shl 20): Speed? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(budgetMs + 3_000) {
            runCatching {
                val (url, range) = when (c.protocol) {
                    StreamProtocol.Hls -> {
                        var pl = HlsParser.parse(http.fetchText(c.url, c.headers), c.url, "", c.headers)
                        if (pl.isMaster) pl.variants.firstOrNull()?.let { v -> pl = HlsParser.parse(http.fetchText(v.url, c.headers), v.url, "", c.headers) }
                        val seg = pl.segments.getOrNull(minOf(3, pl.segments.size - 1)) ?: return@runCatching null
                        seg.url to (seg.byteRange ?: 0L until maxBytes.toLong())
                    }
                    else -> c.url to (0L until maxBytes.toLong())
                }
                val t0 = System.nanoTime()
                var first = -1L
                var got = 0L
                http.open(url, c.headers, "GET", range).use { r ->
                    if (r.code !in 200..299) return@runCatching null
                    val input = r.body ?: return@runCatching null
                    val buf = ByteArray(64 * 1024)
                    while (got < maxBytes && (System.nanoTime() - t0) / 1_000_000 < budgetMs) {
                        val n = input.read(buf); if (n < 0) break
                        if (first < 0) first = (System.nanoTime() - t0) / 1_000_000
                        got += n
                    }
                }
                val secs = (System.nanoTime() - t0) / 1e9
                if (got < 64 * 1024 || secs <= 0) null else Speed(c.id, (got / secs).toLong(), first)
            }.getOrNull()
        }
    }

    /** Hepsini aynı anda ölçer; en hızlıdan yavaşa. */
    suspend fun rank(list: List<MediaCandidate>): List<Speed> = coroutineScope {
        list.take(8).map { async { measure(it) } }.awaitAll().filterNotNull().sortedByDescending { it.bytesPerSec }
    }
}
