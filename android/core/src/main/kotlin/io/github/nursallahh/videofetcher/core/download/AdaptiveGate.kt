package io.github.nursallahh.videofetcher.core.download

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * `HighSpeedDownloadManager.AdaptiveChannelGate` (AIMD) portu.
 * Sınırlar 4…32 (masaüstü 8…64). Başarılı her 3 parçada +2 bağlantı; 429/503 ya da hata görülünce yarıya iner.
 * Eski sürüm 2…8 aralığındaydı ve büyük parçalar 2,5 sn'den uzun sürdüğü için hiç artmıyordu (0.2'deki yavaşlığın ana nedeni).
 */
class AdaptiveGate(initial: Int, private val min: Int = 4, private val max: Int = 32) {
    private val lock = Any()
    @Volatile var currentLimit: Int = initial.coerceIn(min, max); private set
    private var active = 0
    private var successStreak = 0
    val activeCount = AtomicInteger(0)

    suspend fun acquire() {
        while (true) {
            synchronized(lock) {
                if (active < currentLimit) { active++; activeCount.incrementAndGet(); return }
            }
            delay(20)
        }
    }

    fun release() = synchronized(lock) { if (active > 0) { active--; activeCount.decrementAndGet() } }

    fun reportSuccess(elapsedMs: Long) = synchronized(lock) {
        // Yalnızca aşırı yavaş parçalar (sunucu boğuluyor olabilir) artışı durdurur; parça boyu büyüdükçe süre doğal olarak uzar.
        if (elapsedMs > 30_000) { successStreak = 0; return@synchronized }
        successStreak++
        if (successStreak >= 3 && currentLimit < max) { currentLimit = minOf(max, currentLimit + 2); successStreak = 0 }
    }

    fun reportThrottle() = synchronized(lock) { successStreak = 0; currentLimit = maxOf(min, currentLimit / 2) }

    suspend inline fun <T> withPermit(block: () -> T): T { acquire(); try { return block() } finally { release() } }
}
