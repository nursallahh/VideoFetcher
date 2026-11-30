package io.github.nursallahh.videofetcher.core.util

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Kayık altyazıyı sese göre otomatik eşitleme (ffsubsync / alass yaklaşımı, bağımlılıksız).
 *
 * 1. Videonun birkaç bölümünden ses çözülür (Android'de MediaCodec) ve 100 ms'lik dilimlerde "konuşma var mı"
 *    çıkarılır ([SpeechMeter]: konuşma bandını öne çıkaran fark sinyalinin enerjisi, uyarlanır eşik).
 * 2. Her bölümde altyazının "ekranda yazı var" zaman çizelgesi ±[maxShiftMs] kaydırılarak konuşmayla
 *    örtüştürülür; en iyi kaydırma ve güven (z-puanı) bulunur.
 * 3. Altyazı başka kare hızındaki sürüme aitse (25 ↔ 23,976 vb.) bilinen oranlar denenir; bölümlerin
 *    kaydırmaları birbirini tutan oran + kayma seçilir.
 */
object SubtitleSync {
    const val FRAME_MS = 100L

    /** Bir bölümün konuşma işareti: [startMs]'den itibaren 100 ms'lik dilimler, 0/1. */
    class Window(val startMs: Long, val speech: FloatArray) {
        val endMs get() = startMs + speech.size * FRAME_MS
    }

    /** Uygulanacak düzeltme: yeni zaman = eski × [scale] + [offsetMs]. */
    data class Result(val offsetMs: Long, val scale: Double, val confidence: Double, val perWindow: List<Pair<Long, Long>>) {
        val changes: Boolean get() = abs(offsetMs) >= 200 || abs(scale - 1.0) > 0.0005
        fun describe(): String {
            val parts = mutableListOf<String>()
            if (abs(scale - 1.0) > 0.0005) parts += "hız ×%.4f".format(scale)
            if (abs(offsetMs) >= 100) parts += (if (offsetMs > 0) "+" else "−") + "%.1f sn".format(abs(offsetMs) / 1000.0)
            return parts.joinToString(", ").replace('.', ',').ifBlank { "değişiklik yok" }
        }
    }

    fun apply(cues: List<Subtitles.Cue>, r: Result): List<Subtitles.Cue> = cues.mapNotNull { c ->
        val s = (c.startMs * r.scale).toLong() + r.offsetMs
        val e = (c.endMs * r.scale).toLong() + r.offsetMs
        if (e <= 0) null else Subtitles.Cue(s.coerceAtLeast(0), e, c.text)
    }

    /**
     * Konuşma işaretinden dilim başına enerji toplar. PCM parçaları sunum zamanlarıyla verilir;
     * böylece çözücünün atladığı ya da sardığı yerler zaman çizelgesini kaydırmaz.
     */
    class SpeechMeter(private val sampleRate: Int, private val channels: Int) {
        private val energy = HashMap<Long, Double>()
        private val counts = HashMap<Long, Int>()
        private var prev = 0.0

        /** [pcm] 16 bit, kanallar iç içe; [ptsUs] ilk örneğin zamanı. */
        fun feed(pcm: ShortArray, count: Int, ptsUs: Long) {
            val ch = channels.coerceAtLeast(1)
            val frames = count / ch
            for (i in 0 until frames) {
                var m = 0.0
                for (k in 0 until ch) m += pcm[i * ch + k]
                m /= ch
                // Birinci dereceden fark: bas/müzik tabanını bastırır, konuşma bandını (1–4 kHz) öne çıkarır.
                val d = m - prev; prev = m
                val tMs = ptsUs / 1000 + i * 1000L / sampleRate
                val slot = tMs / FRAME_MS
                energy[slot] = (energy[slot] ?: 0.0) + d * d
                counts[slot] = (counts[slot] ?: 0) + 1
            }
        }

        /** [startMs, endMs) aralığının konuşma işareti (uyarlanır eşik: sessiz taban ile yüksek seviyenin arası). */
        fun window(startMs: Long, endMs: Long): Window? {
            val first = startMs / FRAME_MS; val last = endMs / FRAME_MS
            val n = (last - first).toInt()
            if (n < 300) return null
            val logE = DoubleArray(n) { i ->
                val s = first + i
                val c = counts[s] ?: 0
                if (c == 0) Double.NaN else ln(1e-6 + (energy[s] ?: 0.0) / c)
            }
            val known = logE.filter { !it.isNaN() }.sorted()
            if (known.size < n / 2) return null
            val lo = known[(known.size * 0.15).toInt()]
            val hi = known[(known.size * 0.97).toInt().coerceAtMost(known.size - 1)]
            if (hi - lo < 1.0) return null // neredeyse düz ses: güvenilmez
            val th = lo + 0.40 * (hi - lo)
            val raw = FloatArray(n) { i -> if (!logE[i].isNaN() && logE[i] > th) 1f else 0f }
            // Konuşma araları kısa: 300 ms'den kısa boşluklar doldurulur.
            val out = raw.copyOf()
            var i = 0
            while (i < n) {
                if (raw[i] == 0f) {
                    var j = i; while (j < n && raw[j] == 0f) j++
                    if (i > 0 && j < n && j - i <= 3) for (k in i until j) out[k] = 1f
                    i = j
                } else i++
            }
            return Window(first * FRAME_MS, out)
        }
    }

    /**
     * Altyazı başka kare hızındaki sürümden gelmiş olabilir (25 ↔ 23,976 vb.): o zaman kayma zamanla büyür.
     * Bu oranlar denenir; her oranda bölümlerin verdiği kaydırmalar birbirini tutuyorsa (≤ 0,4 sn) oran kabul edilir.
     */
    private val scales = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 30.0 / 29.97, 29.97 / 30.0)

    /** Bölümlerden düzeltme tahmini; güvenilir sonuç yoksa null. */
    fun estimate(cues: List<Subtitles.Cue>, windows: List<Window>, maxShiftMs: Long = 30_000): Result? {
        if (cues.size < 10 || windows.isEmpty()) return null
        val shifts = (maxShiftMs / FRAME_MS).toInt()
        var best: Result? = null
        var bestScore = 0.0
        for (k in scales) {
            val scaled = if (k == 1.0) cues else cues.map { Subtitles.Cue((it.startMs * k).toLong(), (it.endMs * k).toLong(), it.text) }
            val good = windows.mapNotNull { w -> bestShift(scaled, w, shifts) }.filter { it.third >= 4.0 }
            if (good.isEmpty()) continue
            val offsets = good.map { it.second }.sorted()
            val median = offsets[offsets.size / 2]
            val agreeing = good.filter { abs(it.second - median) <= 400 }
            // Tek bölümde yüksek güven de yeter; birden çok bölüm varsa çoğunluk aynı kaydırmayı vermeli.
            if (good.size >= 2 && agreeing.size < 2) continue
            // 1,0 dışındaki oranlar ancak belirgin biçimde daha iyi uyuyorsa seçilir (yanlış pozitif olmasın).
            val score = agreeing.sumOf { it.third } * (if (k == 1.0) 1.15 else 1.0)
            if (score > bestScore) {
                bestScore = score
                best = Result(agreeing.map { it.second }.sorted()[agreeing.size / 2], k, agreeing.maxOf { it.third }, good.map { it.first to it.second })
            }
        }
        return best
    }

    /**
     * Hızlı ve güvenilir eşitleme: önce videonun 3 yerinden 45'er sn dinlenir (çözme ~2–4 sn). Bölümlerden en az
     * ikisi aynı kaydırmayı veriyorsa (≤ 0,4 sn) bitti; vermiyorsa (sessiz / müzikli sahne denk geldiyse) 2'şer
     * dakikaya genişletilir. Tek kısa bölüme güvenilmez: sessiz bir sahne yanlış kaydırma verebilir.
     * Altyazı ile video süresi de karşılaştırılır: altyazıyı videonun sonundan taşıran bir oran kabul edilmez.
     */
    fun estimateAdaptive(cues: List<Subtitles.Cue>, videoDurationMs: Long, probe: (spanMs: Long) -> List<Window>): Result? {
        if (cues.size < 10) return null
        val subEnd = cues.maxOf { it.endMs }
        fun plausible(r: Result) = videoDurationMs <= 0 || (subEnd * r.scale + r.offsetMs) <= videoDurationMs + 15_000
        for (span in longArrayOf(45_000, 120_000)) {
            val w = probe(span)
            val r = estimate(cues, w)?.takeIf { plausible(it) } ?: continue
            val agreeing = r.perWindow.count { abs(it.second - r.perWindow.map { p -> p.second }.sorted()[r.perWindow.size / 2]) <= 400 }
            if (agreeing >= 2 || (w.size == 1 && r.confidence >= 6)) return r
        }
        return null
    }

    /** (bölüm ortası ms, en iyi kaydırma ms, güven z-puanı). */
    private fun bestShift(cues: List<Subtitles.Cue>, w: Window, shifts: Int): Triple<Long, Long, Double>? {
        val n = w.speech.size
        val base = w.startMs / FRAME_MS - shifts
        val len = n + 2 * shifts
        // Altyazının "yazı var" çizelgesi, bölüm ± en büyük kaydırma aralığında.
        val cov = FloatArray(len)
        for (c in cues) {
            val a = (c.startMs / FRAME_MS - base).toInt(); val b = (c.endMs / FRAME_MS - base).toInt()
            if (b < 0 || a >= len) continue
            for (k in a.coerceAtLeast(0) until b.coerceAtMost(len)) cov[k] = 1f
        }
        if (cov.count { it > 0 } < 20) return null
        val ms = w.speech.average().toFloat()
        val s = FloatArray(n) { w.speech[it] - ms }
        val scores = DoubleArray(2 * shifts + 1)
        for (d in -shifts..shifts) {
            // yeni zaman = eski + d  ⇒  t anındaki konuşma, eski çizelgede t − d'ye denk gelir
            var acc = 0.0
            val off = shifts - d
            for (f in 0 until n) acc += s[f] * cov[f + off]
            scores[d + shifts] = acc
        }
        val best = scores.indices.maxByOrNull { scores[it] } ?: return null
        val mean = scores.average()
        val sd = sqrt(scores.sumOf { (it - mean) * (it - mean) } / scores.size)
        if (sd <= 0) return null
        val z = (scores[best] - mean) / sd
        return Triple(w.startMs + n * FRAME_MS / 2, (best - shifts) * FRAME_MS, z)
    }
}
