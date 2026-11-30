package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.media.Mp4SubtitleEmbedder
import io.github.nursallahh.videofetcher.core.util.AudioFingerprint
import io.github.nursallahh.videofetcher.core.util.EpisodePrints
import io.github.nursallahh.videofetcher.core.util.IntroDetector
import io.github.nursallahh.videofetcher.core.util.SkipInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Giriş algılama: aynı "jenerik müziği" iki bölümde farklı yerlerde (100 ms'nin katı olmayan kaymayla), farklı AAC
 * bit hızlarıyla kodlanmış ve farklı ses düzeyinde; bölümlerin geri kalanı farklı içerik.
 */
class IntroTests {
    private val dir = File(System.getProperty("java.io.tmpdir"), "intro-" + System.nanoTime()).apply { mkdirs() }
    private val rate = 44_100

    /** Melodi + akorlar + vurmalı: gerçek müziğe benzer, tohuma göre belirlenimli. */
    private fun music(sec: Double, seed: Long): FloatArray {
        val r = java.util.Random(seed)
        val n = (sec * rate).toInt(); val out = FloatArray(n)
        val beat = rate / 4
        var note = 220.0
        for (i in 0 until n) {
            if (i % beat == 0) note = 220.0 * Math.pow(2.0, r.nextInt(24) / 12.0)
            val t = i.toDouble() / rate
            val env = 1.0 - (i % beat).toDouble() / beat
            out[i] = (0.3 * sin(2 * PI * note * t) * env + 0.15 * sin(2 * PI * note * 1.5 * t) + 0.08 * sin(2 * PI * note * 2.01 * t) * env).toFloat()
        }
        return out
    }

    /** "Konuşma": rastgele süreli gürültü patlamaları + değişen tonlar. */
    private fun speech(sec: Double, seed: Long): FloatArray {
        val r = java.util.Random(seed)
        val n = (sec * rate).toInt(); val out = FloatArray(n)
        var i = 0
        while (i < n) {
            val len = rate / 5 + r.nextInt(rate)
            val f = 120.0 + r.nextInt(250)
            val amp = if (r.nextInt(4) == 0) 0.02 else 0.25
            for (k in 0 until len) if (i + k < n) out[i + k] = (amp * (sin(2 * PI * f * k / rate) * 0.6 + (r.nextGaussian() * 0.25))).toFloat()
            i += len
        }
        return out
    }

    private fun episode(name: String, coldOpenSec: Double, intro: FloatArray, gain: Float, seed: Long, kbps: Int, totalSec: Double = 300.0): File {
        val a = speech(coldOpenSec, seed); val b = speech(totalSec - coldOpenSec - intro.size.toDouble() / rate, seed + 99)
        val all = FloatArray(a.size + intro.size + b.size)
        System.arraycopy(a, 0, all, 0, a.size)
        for (k in intro.indices) all[a.size + k] = intro[k] * gain
        System.arraycopy(b, 0, all, a.size + intro.size, b.size)
        val raw = File(dir, "$name.f32"); raw.writeBytes(ByteBuffer.allocate(all.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { all.forEach { putFloat(it) } }.array())
        val m4a = File(dir, "$name.m4a")
        Ffmpeg.run("-f", "f32le", "-ar", "$rate", "-ac", "1", "-i", raw.path, "-c:a", "aac", "-b:a", "${kbps}k", m4a.path)
        return m4a
    }

    /** ffmpeg ile çözülmüş PCM'den (telefonda MediaCodec'in yaptığı) parmak izi. */
    private fun print(f: File, fromMs: Long, toMs: Long): AudioFingerprint.Print {
        val pcm = File(dir, f.name + ".$fromMs.s16")
        Ffmpeg.run("-ss", "${fromMs / 1000.0}", "-to", "${toMs / 1000.0}", "-i", f.path, "-f", "s16le", "-ac", "2", "-ar", "48000", pcm.path)
        val bytes = pcm.readBytes()
        val s = ShortArray(bytes.size / 2); ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
        val fp = AudioFingerprint(48_000, 2)
        var off = 0
        while (off < s.size) { val n = minOf(8192, s.size - off); fp.feed(s.copyOfRange(off, off + n), n, fromMs * 1000 + off / 2 * 1_000_000L / 48_000); off += n }
        return fp.result()
    }

    @Test fun findsIntroAcrossEpisodes() {
        assumeTrue(Ffmpeg.available)
        val intro = music(52.0, 7)
        val e1 = episode("e1", 61.37, intro, 1.0f, 1, 128)
        val e2 = episode("e2", 94.81, intro, 0.7f, 2, 96)
        val t0 = System.nanoTime()
        val p1 = print(e1, 0, 180_000); val p2 = print(e2, 0, 180_000)
        val t1 = System.nanoTime()
        val seg = IntroDetector.match(p1, p2)
        val t2 = System.nanoTime()
        println("parmak izi ${(t1 - t0) / 1_000_000} ms (ffmpeg dahil), eşleme ${(t2 - t1) / 1_000_000} ms → $seg")
        assertNotNull(seg); seg!!
        assertEquals(61_370.0, seg.aStartMs.toDouble(), 2_500.0)
        assertEquals(61_370.0 + 52_000, seg.aEndMs.toDouble(), 2_500.0)
        assertEquals(94_810.0, seg.bStartMs.toDouble(), 2_500.0)
        assertEquals(94_810.0 + 52_000, seg.bEndMs.toDouble(), 2_500.0)

        // Saklama / yükleme
        val f = File(dir, "e1.fp"); EpisodePrints(300_000, p1, null).save(f)
        val back = EpisodePrints.load(f)!!
        assertEquals(p1.hashes.toList(), back.intro!!.hashes.toList()); assertEquals(p1.startMs, back.intro!!.startMs)
    }

    /** Elle işaretlenen giriş (bir bölümden kesit) diğer bölümde aranır: oynatıcıdaki ⏭ işaretlemenin yayılması. */
    @Test fun markedIntroFoundInOtherEpisode() {
        assumeTrue(Ffmpeg.available)
        val intro = music(40.0, 21)
        val e1 = episode("m1", 30.0, intro, 1.0f, 5, 128)
        val e2 = episode("m2", 75.5, intro, 0.8f, 6, 96)
        val p1 = print(e1, 0, 180_000); val p2 = print(e2, 0, 180_000)
        val hop = AudioFingerprint.HOP_MS
        val from = 30_000L; val to = 70_000L
        val i = ((from - p1.startMs) / hop).toInt(); val j = ((to - p1.startMs) / hop).toInt()
        val ref = AudioFingerprint.Print(p1.startMs + i * hop, p1.hashes.copyOfRange(i, j), p1.silent.copyOfRange(i, j))
        val len = to - from
        val s = IntroDetector.match(ref, p2, minMs = (len * 0.6).toLong(), maxMs = len + 10_000)
        assertNotNull(s); s!!
        val bStart = s.bStartMs - (s.aStartMs - ref.startMs)
        println("işaretli giriş diğer bölümde: $bStart ms (beklenen 75500)")
        assertEquals(75_500.0, bStart.toDouble(), 2_000.0)
    }

    @Test fun noFalseIntroWhenEpisodesDiffer() {
        assumeTrue(Ffmpeg.available)
        val e1 = episode("x1", 60.0, music(50.0, 11), 1f, 3, 128)
        val e2 = episode("x2", 80.0, music(50.0, 12), 1f, 4, 128) // farklı müzik
        assertNull(IntroDetector.match(print(e1, 0, 180_000), print(e2, 0, 180_000)))
    }

    @Test fun chaptersForVlc() {
        assumeTrue(Ffmpeg.available)
        val mp4 = File(dir, "v.mp4")
        Ffmpeg.run("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25", "-f", "lavfi", "-i", "sine=frequency=440", "-t", "30", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", mp4.path)
        val info = SkipInfo(introStartMs = 5_000, introEndMs = 12_000, creditsStartMs = 25_000, source = "test")
        assertTrue(Mp4SubtitleEmbedder.addChaptersInPlace(mp4, info.chapters(30_000), 30_000))
        val out = ProcessBuilder("ffprobe", "-v", "error", "-show_chapters", "-of", "csv=p=0", mp4.path).redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        println(out)
        val rows = out.lines().filter { it.isNotBlank() }
        assertEquals(listOf("Başlangıç", "Giriş", "Bölüm", "Jenerik"), rows.map { it.substringAfterLast(',') })
        assertTrue(rows[1].contains("5.000000")); assertTrue(rows[2].contains("12.000000"))
        // video + ses bozulmadı
        val dec = ProcessBuilder("ffmpeg", "-v", "error", "-i", mp4.path, "-map", "0:v", "-map", "0:a", "-f", "null", "-").redirectErrorStream(true).start()
        assertEquals("", dec.inputStream.bufferedReader().readText().trim())
        // ikinci kez eklenmez
        assertTrue(!Mp4SubtitleEmbedder.addChaptersInPlace(mp4, info.chapters(30_000), 30_000))
    }
}
