package io.github.nursallahh.videofetcher.core.util

/**
 * "Küçült" için hedef görüntü bit hızı. Eski hesap çözünürlüğe göre bir taban koyuyordu ve zaten iyi
 * sıkıştırılmış videolarda tabanı kaynaktan yükseğe çıkarıyordu (123 MB → 200 MB). Artık:
 * - hedef her zaman kaynağın görüntü bit hızının altında (H.265: %50, H.264: %65),
 * - kalite tabanının altına inmek gerekiyorsa küçültme hiç yapılmaz (yer kazandırmaz, yalnız kaliteyi düşürür).
 */
object ShrinkPlan {
    data class Plan(val videoBps: Long, val expectedBytes: Long)

    sealed class Decision {
        data class Go(val plan: Plan) : Decision()
        data class Skip(val reason: String) : Decision()
    }

    private const val AUDIO_BPS = 128_000L

    /** [totalBps]: biliniyorsa kaynağın bildirdiği toplam bit hızı (yoksa boyut/süreden hesaplanır). */
    fun decide(sizeBytes: Long, durationMs: Long, height: Int, hevc: Boolean, totalBps: Long? = null): Decision {
        if (durationMs <= 0 || sizeBytes <= 0) return Decision.Skip("Videonun süresi okunamadı.")
        val total = totalBps?.takeIf { it > 0 } ?: (sizeBytes * 8_000 / durationMs)
        val video = (total - AUDIO_BPS).coerceAtLeast((total * 0.7).toLong())
        val floor = when { height >= 2000 -> 4_000_000L; height >= 1000 -> 1_000_000L; height >= 700 -> 600_000L; else -> 350_000L }
        var target = (video * if (hevc) 0.50 else 0.65).toLong()
        if (target < floor) {
            if (video * 0.8 < floor) return Decision.Skip("Bu video zaten iyi sıkıştırılmış (${"%.1f".format(video / 1e6)} Mbps); küçültmek yer kazandırmaz, yalnız kaliteyi düşürür.")
            target = floor
        }
        val expected = (target + AUDIO_BPS) * durationMs / 8_000
        if (expected > sizeBytes * 0.85) return Decision.Skip("Kazanç çok az olur (≈ ${Format.bytes(expected)} / ${Format.bytes(sizeBytes)}).")
        return Decision.Go(Plan(target, expected))
    }
}
