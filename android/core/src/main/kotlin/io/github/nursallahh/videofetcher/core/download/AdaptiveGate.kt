package io.github.nursallahh.videofetcher.core.download

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * `HighSpeedDownloadManager.AdaptiveChannelGate` (AIMD) portu.
 * Mobil için sınırlar 2…8 (masaüstü 8…64): hücresel ağ, pil ve CDN hız sınırları.
 */
class AdaptiveGate(initial: Int, private val min: Int = 2, private val max: Int = 8) {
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
        if (elapsedMs > 2500) return@synchronized
        successStreak++
        if (successStreak >= 6 && currentLimit < max) { currentLimit++; successStreak = 0 }
    }

    fun reportThrottle() = synchronized(lock) { successStreak = 0; currentLimit = maxOf(min, currentLimit / 2) }

    suspend inline fun <T> withPermit(block: () -> T): T { acquire(); try { return block() } finally { release() } }
}
