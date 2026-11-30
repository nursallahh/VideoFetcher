package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.media.TsToMp4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Saf Kotlin TS→MP4: ffmpeg'in ürettiği gerçek TS'ler; çıktı ffprobe/ffmpeg ile doğrulanır. */
class TsToMp4Tests {
    private val dir = File(System.getProperty("java.io.tmpdir"), "ts2mp4-" + System.nanoTime()).apply { mkdirs() }

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "${cmd.joinToString(" ")}\n$out" }
        return out
    }

    private fun need() = assumeTrue("ffmpeg yok", Ffmpeg.available)

    /** [sec] sn H.264 (B kareli) + AAC test videosu. */
    private fun makeTs(name: String, sec: Int, offsetSec: Int = 10, extra: Array<String> = emptyArray()): File {
        val f = File(dir, name)
        run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-t", "$sec", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "2", "-g", "50", "-c:a", "aac", "-b:a", "96k",
            "-output_ts_offset", "$offsetSec", *extra, "-f", "mpegts", f.path)
        return f
    }

    private fun probe(f: File, entry: String, stream: String = "v:0"): String =
        run("ffprobe", "-v", "error", "-select_streams", stream, "-show_entries", entry, "-of", "csv=p=0", f.path).trim()

    private fun durationSec(f: File) = run("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", f.path).trim().toDouble()

    private fun decodeErrors(f: File): String {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-i", f.path, "-f", "null", "-").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText(); p.waitFor(); return out.trim()
    }

    private fun frames(f: File, s: String = "v:0") =
        run("ffprobe", "-v", "error", "-count_packets", "-select_streams", s, "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", f.path).lines().first { it.isNotBlank() }.trim().toInt()

    @Test fun singleTs_h264_aac() {
        need()
        val ts = makeTs("a.ts", 20)
        assertTrue(TsToMp4.isTs(ts))
        val out = File(dir, "a.mp4")
        val r = TsToMp4.remux(ts, null, out)
        assertTrue(r.hasVideo && r.hasAudio)
        assertEquals(640, r.width); assertEquals(360, r.height)
        assertEquals("h264,640,360", probe(out, "stream=codec_name,width,height"))
        assertEquals("aac,48000,1", probe(out, "stream=codec_name,sample_rate,channels", "a:0"))
        assertEquals(500, frames(out))
        assertEquals(frames(ts, "a:0"), frames(out, "a:0"))
        assertEquals(20.0, durationSec(out), 0.15)
        assertEquals("", decodeErrors(out))
        // Başlangıçta 10 sn ofset kaldırılmış olmalı; ilk görüntü 0'da.
        val firstPts = run("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts_time", "-read_intervals", "%+#1", "-of", "csv=p=0", out.path).trim().lines().first().substringBefore(",").toDouble()
        assertEquals(0.0, firstPts, 0.05)
    }

    /** HLS gibi: segmentler + sahte PNG başlığı (dizin ofseti atlar) + segment sınırında zaman sıfırlanması. */
    @Test fun segmentIndex_withFakeHeaders_andDiscontinuity() {
        need()
        val a = makeTs("s1.ts", 6, offsetSec = 10)
        val b = makeTs("s2.ts", 6, offsetSec = 10) // aynı zaman damgalarıyla yeniden başlar (süreksizlik)
        val c = makeTs("s3.ts", 6, offsetSec = 500)  // ileri sıçrama
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(120) { 7 }
        val idx = File(dir, "video_merged.ts.vfcat")
        idx.writeText(listOf(a, b, c).joinToString("\n") { s ->
            val disguised = File(dir, s.name + ".img"); disguised.writeBytes(png + s.readBytes())
            "${disguised.path}\t${png.size}\t${s.length()}"
        })
        assertTrue(TsToMp4.isTs(idx))
        val out = File(dir, "seg.mp4")
        val r = TsToMp4.remux(idx, null, out)
        assertTrue(r.hasVideo && r.hasAudio)
        assertEquals(450, frames(out))
        assertEquals(18.0, durationSec(out), 0.3)
        assertEquals("", decodeErrors(out))
    }

    @Test fun separateAudioTs_andAudioOnly() {
        need()
        val av = makeTs("av.ts", 12)
        val v = File(dir, "v.ts"); run("ffmpeg", "-y", "-v", "error", "-i", av.path, "-map", "0:v", "-c", "copy", "-f", "mpegts", v.path)
        val a = File(dir, "a.ts"); run("ffmpeg", "-y", "-v", "error", "-i", av.path, "-map", "0:a", "-c", "copy", "-f", "mpegts", a.path)
        val out = File(dir, "sep.mp4")
        val r = TsToMp4.remux(v, a, out)
        assertTrue(r.hasVideo && r.hasAudio)
        assertEquals(300, frames(out))
        assertEquals(12.0, durationSec(out), 0.15)
        assertEquals("", decodeErrors(out))

        val m4a = File(dir, "x.m4a")
        val ra = TsToMp4.remux(av, null, m4a, audioOnly = true)
        assertFalse(ra.hasVideo); assertTrue(ra.hasAudio)
        assertEquals(12.0, durationSec(m4a), 0.15)
    }

    @Test fun hevc_isRejected_forFallback() {
        need()
        val f = File(dir, "h.ts")
        val ok = runCatching { run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25", "-t", "2", "-c:v", "libx265", "-preset", "ultrafast", "-f", "mpegts", f.path) }.isSuccess
        assumeTrue("libx265 yok", ok)
        val e = runCatching { TsToMp4.remux(f, null, File(dir, "h.mp4")) }.exceptionOrNull()
        assertTrue("$e", e is TsToMp4.Unsupported)
    }

    @Test fun speed_largeFile() {
        need()
        val ts = makeTs("big.ts", 240, extra = arrayOf("-b:v", "6M"))
        val out = File(dir, "big.mp4")
        val t0 = System.nanoTime()
        val r = TsToMp4.remux(ts, null, out)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val mb = ts.length() / 1e6
        println("TsToMp4: ${"%.0f".format(mb)} MB → $ms ms (${"%.0f".format(mb / (ms / 1000.0))} MB/sn)")
        assertTrue(r.hasVideo)
        assertEquals(240.0, durationSec(out), 0.2)
        assertEquals("", decodeErrors(out))
    }
}
