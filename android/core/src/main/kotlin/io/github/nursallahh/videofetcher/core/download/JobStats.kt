package io.github.nursallahh.videofetcher.core.download

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * İş başına teşhis sayaçları (coroutine bağlamında taşınır; indiriciler varsa doldurur).
 * Bitişte "Ayrıntı" satırı olarak gösterilir: yavaş indirmenin nedeni (sunucu reddi, kopma, tek bağlantı…) görülsün.
 * Adres ya da gizli parametre içermez.
 */
class JobStats : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<JobStats>

    val requests = AtomicInteger()
    val denied = AtomicInteger()      // 401/403
    val throttled = AtomicInteger()   // 429/503, bağlantı reddi
    val netErrors = AtomicInteger()   // kopma, zaman aşımı
    val stalls = AtomicInteger()      // bekçinin kestiği takılmalar
    val peakConnections = AtomicInteger()
    val segments = AtomicInteger()
    val fakeHeaders = AtomicInteger() // önüne sahte resim eklenmiş segment
    @Volatile var mode: String = ""  // "paralel", "tek bağlantı", "HLS"
    val downloadMs = AtomicLong()
    val mergeMs = AtomicLong()
    val remuxMs = AtomicLong()
    val embedMs = AtomicLong()
    @Volatile var remuxMethod: String = ""
    val bytes = AtomicLong()

    fun peak(n: Int) = peakConnections.accumulateAndGet(n) { a, b -> maxOf(a, b) }

    fun summary(): String {
        val secs = downloadMs.get() / 1000.0
        val speed = if (secs > 0) bytes.get() / secs else 0.0
        val sp = if (speed >= 1_048_576) "%.1f MB/s".format(speed / 1_048_576) else "%.0f KB/s".format(speed / 1024)
        val dur = if (secs >= 60) "${(secs / 60).toInt()} dk ${(secs % 60).toInt()} sn" else "${secs.toInt()} sn"
        return buildString {
            append("Ayrıntı: ").append(mode.ifBlank { "indirme" }).append(" · ").append(dur).append(" · ort. ").append(sp)
            if (peakConnections.get() > 0) append(" · en çok ").append(peakConnections.get()).append(" bağlantı")
            if (segments.get() > 0) append(" · ").append(segments.get()).append(" parça")
            append(" · ").append(requests.get()).append(" istek")
            val issues = listOfNotNull(
                denied.get().takeIf { it > 0 }?.let { "ret(403) $it" },
                throttled.get().takeIf { it > 0 }?.let { "yavaşla(429/503) $it" },
                netErrors.get().takeIf { it > 0 }?.let { "kopma $it" },
                stalls.get().takeIf { it > 0 }?.let { "takılma $it" },
                fakeHeaders.get().takeIf { it > 0 }?.let { "sahte resim başlığı $it" },
            )
            if (issues.isNotEmpty()) append(" · ").append(issues.joinToString(", "))
            fun sec(ms: Long) = if (ms >= 60_000) "${ms / 60_000} dk ${(ms / 1000) % 60} sn" else "${ms / 1000} sn"
            val post = listOfNotNull(
                mergeMs.get().takeIf { it > 0 }?.let { "birleştirme ${sec(it)}" },
                remuxMs.get().takeIf { it > 0 }?.let { "MP4 ${sec(it)}" + (remuxMethod.takeIf { m -> m.isNotBlank() }?.let { m -> " ($m)" } ?: "") },
                embedMs.get().takeIf { it > 0 }?.let { "altyazı ekleme ${sec(it)}" },
            )
            if (post.isNotEmpty()) append(" · ").append(post.joinToString(", "))
        }
    }
}
