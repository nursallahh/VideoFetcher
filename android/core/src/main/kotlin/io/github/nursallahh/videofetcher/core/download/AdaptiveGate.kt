package io.github.nursallahh.videofetcher.core.download

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * `HighSpeedDownloadManager.AdaptiveChannelGate` (AIMD) portu.
 * Sınırlar 4…32 (doğrudan dosyada 128). Yavaş başlangıçta her başarılı parça +4; ilk "yavaşla"dan sonra her 2 parçada +max/16;
 * 429/503 ya da hata görülünce yarıya iner.
 * Eski sürüm 2…8 aralığındaydı ve büyük parçalar 2,5 sn'den uzun sürdüğü için hiç artmıyordu (0.2'deki yavaşlığın ana nedeni).
 */
class AdaptiveGate(initial: Int, private val min: Int = 4, private val max: Int = 32) {
    private val lock = Any()
    @Volatile var currentLimit: Int = initial.coerceIn(min, max); private set
    private var active = 0
    private var successStreak = 0
    /** Yavaş başlangıç (TCP gibi): sunucu henüz "yavaşla" demediyse her başarılı parça +4 bağlantı açar → 100+ kanala saniyeler içinde çıkılır. */
    private var slowStart = true
    private var lastCutNs = 0L
    val activeCount = AtomicInteger(0)
    /** İzin bekleyen istek sayısı (0 ise sırada iş yok: boştaki bağlantılar iş çalabilir). */
    val waiting = AtomicInteger(0)

    suspend fun acquire() {
        waiting.incrementAndGet()
        try {
            while (true) {
                synchronized(lock) {
                    if (active < currentLimit) { active++; activeCount.incrementAndGet(); return }
                }
                delay(20)
            }
        } finally { waiting.decrementAndGet() }
    }

    fun release() = synchronized(lock) { if (active > 0) { active--; activeCount.decrementAndGet() } }

    fun reportSuccess(elapsedMs: Long) = synchronized(lock) {
        // Yalnızca aşırı yavaş parçalar (sunucu boğuluyor olabilir) artışı durdurur; parça boyu büyüdükçe süre doğal olarak uzar.
        if (elapsedMs > 30_000) { successStreak = 0; return@synchronized }
        if (slowStart) { currentLimit = minOf(max, currentLimit + 4); return@synchronized }
        successStreak++
        if (successStreak >= 2 && currentLimit < max) { currentLimit = minOf(max, currentLimit + maxOf(2, max / 16)); successStreak = 0 }
    }

    /** Son [ms] içinde "yavaşla" sinyali geldi mi (geldiyse fazladan bağlantı açılmaz). */
    fun recentlyThrottled(ms: Long): Boolean = synchronized(lock) { lastCutNs != 0L && System.nanoTime() - lastCutNs < ms * 1_000_000L }

    /** Aynı anda gelen onlarca 429/403 tek bir "yavaşla" sayılır: 300 ms içinde en çok bir kez yarıya iner. */
    fun reportThrottle() = synchronized(lock) {
        successStreak = 0; slowStart = false
        val now = System.nanoTime()
        if (now - lastCutNs < 300_000_000L) return@synchronized
        lastCutNs = now
        currentLimit = maxOf(min, currentLimit / 2)
    }

    suspend inline fun <T> withPermit(block: () -> T): T { acquire(); try { return block() } finally { release() } }
}
