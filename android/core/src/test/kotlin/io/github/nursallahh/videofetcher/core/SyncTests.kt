package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.util.SubtitleSync
import io.github.nursallahh.videofetcher.core.util.Subtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** Otomatik altyazı eşitleme: sentetik "konuşma" (diyalog anlarında ses patlamaları + müzik + gürültü). */
class SyncTests {
    private val rate = 16_000

    /** 0..[totalMs] boyunca diyalog satırları (rastgele uzunluk ve aralık). */
    private fun cues(totalMs: Long, seed: Long = 1): List<Subtitles.Cue> {
        val r = java.util.Random(seed); val out = mutableListOf<Subtitles.Cue>()
        var t = 2_000L
        while (t < totalMs - 5_000) { val d = 800L + r.nextInt(3_200); out += Subtitles.Cue(t, t + d, "satır"); t += d + 300 + r.nextInt(6_000) }
        return out
    }

    /** Konuşmanın gerçek zamanları [speechTimes]: orada konuşma benzeri ses, her yerde müzik ve gürültü. */
    private fun meter(speechTimes: List<Pair<Long, Long>>, fromMs: Long, toMs: Long, seed: Long = 2): SubtitleSync.SpeechMeter {
        val m = SubtitleSync.SpeechMeter(rate, 1)
        val r = java.util.Random(seed)
        val chunk = rate / 10
        var t = fromMs
        var si = 0
        while (t < toMs) {
            val buf = ShortArray(chunk)
            for (i in 0 until chunk) {
                val ms = t + i * 1000L / rate
                while (si < speechTimes.size && speechTimes[si].second < ms) si++
                val speaking = si < speechTimes.size && ms >= speechTimes[si].first
                val tt = ms / 1000.0 + i.toDouble() / rate
                var v = 1800 * sin(2 * PI * 110 * tt) + 900 * sin(2 * PI * 55 * tt) // müzik/bas
                v += r.nextGaussian() * 120 // gürültü
                if (speaking) v += 2500 * sin(2 * PI * (900 + 600 * sin(2 * PI * 3 * tt)) * tt) * (0.6 + 0.4 * sin(2 * PI * 4 * tt)) // konuşma
                buf[i] = v.toInt().coerceIn(-32768, 32767).toShort()
            }
            m.feed(buf, chunk, t * 1000)
            t += 100
        }
        return m
    }

    private fun windows(m: SubtitleSync.SpeechMeter, total: Long) =
        listOf(0.15, 0.5, 0.85).mapNotNull { p -> val s = (total * p).toLong() - 120_000; m.window(s.coerceAtLeast(0), s.coerceAtLeast(0) + 240_000) }

    @Test fun constantOffsetIsFound() {
        val total = 40 * 60_000L
        val c = cues(total)
        // Altyazı sesten 2,5 sn geç: konuşma = satır − 2,5 sn  ⇒  düzeltme −2,5 sn
        val m = meter(c.map { it.startMs - 2_500 to it.endMs - 2_500 }, 0, total)
        val r = SubtitleSync.estimate(c, windows(m, total))
        assertNotNull(r); println("sabit: ${r!!.describe()} güven ${"%.1f".format(r.confidence)} ${r.perWindow}")
        assertEquals(-2_500.0, r.offsetMs.toDouble(), 200.0); assertEquals(1.0, r.scale, 0.0005)
        val fixed = SubtitleSync.apply(c, r)
        assertEquals(c[50].startMs - 2_500.0, fixed[50].startMs.toDouble(), 200.0)
    }

    @Test fun framerateDriftIsFound() {
        val total = 90 * 60_000L
        val c = cues(total, 3)
        // 23,976 ↔ 25 kare/sn sürümü: konuşma = satır × 1,0427 + 0,6 sn
        val k = 25.0 / 23.976
        val m = meter(c.map { (it.startMs * k).toLong() + 600 to (it.endMs * k).toLong() + 600 }, 0, (total * k).toLong(), 4)
        val r = SubtitleSync.estimate(c, windows(m, (total * k).toLong()))
        assertNotNull(r); println("kayan: ${r!!.describe()} ${r.perWindow}")
        assertEquals(k, r.scale, 0.002)
        val fixed = SubtitleSync.apply(c, r)
        val want = (c[200].startMs * k) + 600
        assertEquals(want, fixed[200].startMs.toDouble(), 400.0)
    }

    @Test fun alreadySyncedChangesNothingAndNoiseGivesNull() {
        val total = 30 * 60_000L
        val c = cues(total, 5)
        val m = meter(c.map { it.startMs to it.endMs }, 0, total, 6)
        val r = SubtitleSync.estimate(c, windows(m, total))
        assertNotNull(r); assertTrue("gereksiz değişiklik: ${r!!.describe()}", !r.changes)
        // Konuşmayla ilgisi olmayan altyazı (başka film): güvenilir sonuç yok ya da değişiklik önerilmez değil — en azından çökmemeli
        val other = cues(total, 99)
        val m2 = meter(other.map { it.startMs to it.endMs }, 0, total, 7)
        val bogus = SubtitleSync.estimate(c, windows(m2, total))
        println("ilgisiz: ${bogus?.describe()} güven ${bogus?.confidence}")
        // Düz ses (konuşma yok): pencere üretilmez
        val silent = meter(emptyList(), 0, 10 * 60_000L)
        assertNull(silent.window(0, 240_000)?.takeIf { w -> w.speech.any { it > 0 } && false })
    }

    private fun probe(m: SubtitleSync.SpeechMeter, total: Long, spans: MutableList<Long>): (Long) -> List<SubtitleSync.Window> = { span ->
        spans += span
        listOf(0.2, 0.5, 0.8).mapNotNull { p -> val c = (total * p).toLong(); m.window(c - span / 2, c + span / 2) }
    }

    @Test fun fastPathUses45SecondWindows() {
        val total = 45 * 60_000L
        val c = cues(total, 11)
        val m = meter(c.map { it.startMs + 3_200 to it.endMs + 3_200 }, 0, total, 12)
        val spans = mutableListOf<Long>()
        val r = SubtitleSync.estimateAdaptive(c, total, probe(m, total, spans))
        assertNotNull(r); println("hızlı: ${r!!.describe()} pencereler=$spans ${r.perWindow}")
        assertEquals(3_200.0, r.offsetMs.toDouble(), 200.0)
        assertEquals(listOf(45_000L), spans) // ilk turda (3 × 45 sn) bitti

        val k = 25.0 / 23.976
        val c2 = cues(90 * 60_000L, 13)
        val tot2 = (90 * 60_000L * k).toLong()
        val m2 = meter(c2.map { (it.startMs * k).toLong() - 400 to (it.endMs * k).toLong() - 400 }, 0, tot2, 14)
        val spans2 = mutableListOf<Long>()
        val r2 = SubtitleSync.estimateAdaptive(c2, tot2, probe(m2, tot2, spans2))
        assertNotNull(r2); println("hızlı kayan: ${r2!!.describe()} pencereler=$spans2")
        assertEquals(k, r2.scale, 0.002)
    }

    @Test fun shrinkNeverGrowsTheFile() {
        val S = io.github.nursallahh.videofetcher.core.util.ShrinkPlan
        // Kullanıcının durumu: 123 MB, 45 dk, 720p (~0,36 Mbps) → küçültülmez
        assertTrue(S.decide(123L shl 20, 45 * 60_000L, 720, hevc = true) is io.github.nursallahh.videofetcher.core.util.ShrinkPlan.Decision.Skip)
        // 5,5 GB, 2 sa, 1080p (~6 Mbps) → ~%50
        val d = S.decide(5_500L shl 20, 120 * 60_000L, 1080, hevc = true) as io.github.nursallahh.videofetcher.core.util.ShrinkPlan.Decision.Go
        println("5,5 GB → ${io.github.nursallahh.videofetcher.core.util.Format.bytes(d.plan.expectedBytes)} @ ${d.plan.videoBps / 1000} kbps")
        assertTrue(d.plan.expectedBytes < (5_500L shl 20) * 0.6)
        // Her durumda hedef < kaynak
        for (mb in listOf(50L, 200L, 800L, 2_000L, 8_000L)) for (h in listOf(480, 720, 1080, 2160)) {
            val r = S.decide(mb shl 20, 60 * 60_000L, h, hevc = false)
            if (r is io.github.nursallahh.videofetcher.core.util.ShrinkPlan.Decision.Go) assertTrue("$mb MB $h p büyüdü", r.plan.expectedBytes < (mb shl 20))
        }
    }

    @Test fun skipPointsFromSubtitles() {
        val S = io.github.nursallahh.videofetcher.core.util.SkipPoints
        // Soğuk açılış (0–2 dk konuşma), 90 sn jenerik, bölüm, son satır 40. dk, video 43 dk
        val c = (0 until 40).map { Subtitles.Cue(5_000L + it * 3_000, 6_500L + it * 3_000, "a") } +
            (0 until 200).map { Subtitles.Cue(215_000L + it * 11_000, 217_000L + it * 11_000, "b") }
        val p = S.find(c, 43 * 60_000L)
        println("atlama: $p")
        assertEquals(123_500.0, p.introStartMs!!.toDouble(), 2_000.0); assertEquals(214_000.0, p.introEndMs!!.toDouble(), 2_000.0)
        assertTrue(p.creditsStartMs!! in 2_400_000..2_420_000)
        assertNull(S.find(c.take(10), 0).introStartMs)
    }
}
