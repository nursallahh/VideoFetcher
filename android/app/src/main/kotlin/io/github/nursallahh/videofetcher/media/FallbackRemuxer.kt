package io.github.nursallahh.videofetcher.media

import android.util.Log
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.pipeline.RemuxReport
import io.github.nursallahh.videofetcher.core.pipeline.Remuxer
import java.io.File

/**
 * Önce hızlı ve kayıpsız MediaMuxer; o başarısız olursa (zaman damgası sıfırlanan TS, MP3 sesli TS, bozuk paket…)
 * Media3 ile MP4'e dönüştürülür. Böylece indirilen video .ts olarak kalmaz.
 */
class FallbackRemuxer(private val primary: Remuxer, private val media3: Media3VideoProcessor) : Remuxer {
    override val supportsSegmentIndex: Boolean get() = primary.supportsSegmentIndex

    /** Media3 segment dizinini okuyamaz: yedek yönteme geçerken dizin gerçek dosyaya yazılır. */
    private fun real(f: File?): File? = f?.let {
        if (!io.github.nursallahh.videofetcher.core.download.SegmentIndex.isIndex(it)) it
        else File(it.parentFile, it.name.removeSuffix(".vfcat") + ".real").also { out ->
            if (!out.exists()) io.github.nursallahh.videofetcher.core.download.SegmentMerger.materialize(it, out)
        }
    }

    private fun transmux(video: File, audio: File?, output: File, trim: TimeRange?, progress: (Double, String) -> Unit) {
        val v = real(video)!!; val a = real(audio)
        try { media3.transmux(v, a, output, trim) { f -> progress(f, "Yedek yöntemle (Media3) dönüştürülüyor") } }
        finally { if (v != video) v.delete(); if (a != null && a != audio) a.delete() }
    }

    override fun remux(video: File, audio: File?, output: File, audioOnly: Boolean, trim: TimeRange?, expectedSec: Double?, progress: (Double, String) -> Unit): RemuxReport {
        // 1) Saf Kotlin TS→MP4 (disk hızında, MediaExtractor'ın 188 baytlık JNI okumaları yok).
        if (trim == null && io.github.nursallahh.videofetcher.core.media.TsToMp4.canRemux(video, audio)) {
            try {
                val t = io.github.nursallahh.videofetcher.core.media.TsToMp4.remux(video, audio, output, audioOnly) { f -> progress(f, "MP4'e dönüştürülüyor (hızlı)") }
                val shortOut = !audioOnly && expectedSec != null && t.durationUs < expectedSec * 0.9 * 1_000_000
                if ((t.hasVideo || audioOnly) && !shortOut) {
                    return RemuxReport(hasVideo = t.hasVideo, hasAudio = t.hasAudio, videoMime = if (t.hasVideo) "video/avc" else null,
                        audioMime = if (t.hasAudio) "audio/mp4a-latm" else null, durationUs = t.durationUs, method = "Hızlı TS→MP4")
                }
                Log.w("VideoFetcher", "Hızlı TS→MP4 eksik sonuç verdi (${t.durationUs / 1_000_000} sn); MediaMuxer deneniyor")
            } catch (e: InterruptedException) {
                output.delete(); throw e
            } catch (e: Exception) {
                Log.w("VideoFetcher", "Hızlı TS→MP4 kullanılamadı (${e.message ?: e.javaClass.simpleName}); MediaMuxer deneniyor")
            }
            output.delete()
        }
        return try {
            val r = primary.remux(video, audio, output, audioOnly, trim, expectedSec, progress)
            // Çıktı beklenenden belirgin kısaysa (okuyucu TS'deki bir zaman sıçramasında erken durdu) Media3 ile yeniden.
            if (!audioOnly && expectedSec != null && r.durationUs >= 0 && r.durationUs < expectedSec * 0.9 * 1_000_000) {
                Log.w("VideoFetcher", "MediaMuxer çıktısı eksik (${r.durationUs / 1_000_000} / ${expectedSec.toLong()} sn); Media3 ile deneniyor")
                output.delete()
                val ok = runCatching { transmux(video, audio, output, trim, progress) }.isSuccess && output.length() > 0
                if (ok) return probe(output).copy(method = "Media3 (MediaMuxer eksik kaldı)")
                output.delete()
                return r.copy(durationUs = r.durationUs) // kısa sonuç: hattı eksik dosyayı kaydetmez, ham dosyayı korur
            }
            // MediaMuxer bazı TS dosyalarında görüntü izini göremiyor (Android'in TS okuyucusu katı); Media3'ün TS
            // okuyucusu (ExoPlayer) daha toleranslı: görüntü bulunamadıysa bir de onunla denenir.
            if (!audioOnly && !r.hasVideo) {
                Log.w("VideoFetcher", "MediaMuxer görüntü izi bulamadı; Media3 ile deneniyor")
                output.delete()
                val ok = runCatching { transmux(video, audio, output, trim, progress) }.isSuccess && output.length() > 0
                if (ok) return probe(output).copy(method = "Media3 (MediaMuxer eksik kaldı)")
                output.delete()
                return primary.remux(video, audio, output, audioOnly, trim, expectedSec, progress)
            }
            r
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            if (audioOnly) throw e
            Log.w("VideoFetcher", "MediaMuxer başarısız (${e.javaClass.simpleName}); Media3 ile dönüştürülüyor")
            output.delete()
            transmux(video, audio, output, trim, progress)
            probe(output).copy(method = "Media3 (MediaMuxer: ${e.javaClass.simpleName})")
        }
    }

    /** Çıktıda gerçekten hangi izler var (Media3 sessiz/görüntüsüz dosya da üretebilir). */
    private fun probe(f: File): RemuxReport {
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(f.path)
            val mimes = (0 until ex.trackCount).mapNotNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME) }
            val dur = (0 until ex.trackCount).maxOfOrNull { i -> ex.getTrackFormat(i).let { f -> if (f.containsKey(android.media.MediaFormat.KEY_DURATION)) f.getLong(android.media.MediaFormat.KEY_DURATION) else -1L } } ?: -1L
            RemuxReport(hasVideo = mimes.any { it.startsWith("video/") }, hasAudio = mimes.any { it.startsWith("audio/") },
                videoMime = mimes.firstOrNull { it.startsWith("video/") }, audioMime = mimes.firstOrNull { it.startsWith("audio/") }, durationUs = dur)
        } catch (_: Exception) {
            RemuxReport(hasVideo = true, hasAudio = true)
        } finally { ex.release() }
    }
}
