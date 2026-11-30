package io.github.nursallahh.videofetcher.core.util

/**
 * Bölüm atlama noktaları altyazıdan çıkarılır (ses analizi gerektirmez, anında):
 * - Giriş (jenerik müziği): ilk 8 dakikada konuşmasız ≥ 40 sn'lik ilk boşluk.
 * - Kapanış jeneriği: son altyazı satırından sonra videonun sonuna ≥ 60 sn kalıyorsa.
 */
object SkipPoints {
    data class Points(val introStartMs: Long?, val introEndMs: Long?, val creditsStartMs: Long?)

    fun find(cues: List<Subtitles.Cue>, durationMs: Long): Points {
        if (cues.size < 20) return Points(null, null, null)
        val sorted = cues.sortedBy { it.startMs }
        var introS: Long? = null; var introE: Long? = null
        // Videonun başı ile ilk satır arası da giriş olabilir (soğuk açılışsız diziler)
        val firstGap = sorted.first().startMs
        if (firstGap in 40_000..240_000) { introS = 0; introE = firstGap - 1_000 }
        else for (i in 0 until sorted.size - 1) {
            val a = sorted[i].endMs; val b = sorted[i + 1].startMs
            if (a > 8 * 60_000L) break
            if (b - a in 40_000..180_000) { introS = a + 1_000; introE = b - 1_000; break }
        }
        val last = sorted.maxOf { it.endMs }
        val credits = if (durationMs > 0 && durationMs - last >= 60_000) last + 3_000 else null
        return Points(introS, introE, credits)
    }
}
