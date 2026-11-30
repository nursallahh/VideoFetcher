package io.github.nursallahh.videofetcher.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.pipeline.RemuxReport
import io.github.nursallahh.videofetcher.core.pipeline.Remuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Masaüstündeki `FfmpegConversionEngine.RemuxHlsToMp4Async` / `MuxSeparateVideoAndAudioAsync` /
 * kırpma (`-ss/-to -c copy`) karşılığı: platformun MediaExtractor + MediaMuxer sınıflarıyla, yeniden kodlama olmadan.
 *
 * - [audioOnly] (F2): yalnızca ses izi yazılır (.m4a).
 * - [trim] (F9): video, başlangıçtan önceki son anahtar kareden başlar (kayıpsız kesimin doğası); bitişten sonraki
 *   örnekler yazılmaz. Zaman damgaları yeni başlangıca göre sıfırlanır.
 *
 * Desteklenen girişler: MPEG-TS, fMP4/MP4, ADTS AAC. MP4'e yazılabilen kodekler: H.264, H.265, (API 34+) AV1,
 * MPEG-4; AAC, AMR. VP9/Opus gibi kodekler açık bir hatayla reddedilir.
 */
class MediaMuxerRemuxer : Remuxer {
    /** Segment dizinini (.vfcat) ConcatDataSource ile doğrudan okur: birleştirme kopyası yok. */
    override val supportsSegmentIndex: Boolean get() = true

    private fun open(ex: MediaExtractor, f: File, sources: MutableList<ConcatDataSource>) {
        if (io.github.nursallahh.videofetcher.core.download.SegmentIndex.isIndex(f)) ex.setDataSource(ConcatDataSource(f).also { sources += it })
        else ex.setDataSource(f.path)
    }


    private class Track(val extractor: MediaExtractor, val srcIndex: Int, val isVideo: Boolean) {
        var dstIndex = -1
        var lastWrittenUs = Long.MIN_VALUE
    }

    override fun remux(video: File, audio: File?, output: File, audioOnly: Boolean, trim: TimeRange?, expectedSec: Double?, progress: (Double, String) -> Unit): RemuxReport {
        val extractors = mutableListOf<MediaExtractor>()
        val sources = mutableListOf<ConcatDataSource>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val vEx = MediaExtractor().also { extractors += it; open(it, video, sources) }
            val aEx = audio?.let { f -> MediaExtractor().also { extractors += it; open(it, f, sources) } }
            val tracks = mutableListOf<Track>()
            var videoMime: String? = null
            var audioMime: String? = null
            var rotation = 0

            for (i in 0 until vEx.trackCount) {
                val f = vEx.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoMime == null && !audioOnly) {
                    videoMime = mime; tracks += Track(vEx, i, true)
                    if (f.containsKey(MediaFormat.KEY_ROTATION)) rotation = f.getInteger(MediaFormat.KEY_ROTATION)
                } else if (mime.startsWith("audio/") && aEx == null && audioMime == null) {
                    audioMime = mime; tracks += Track(vEx, i, false)
                }
            }
            if (aEx != null) {
                for (i in 0 until aEx.trackCount) {
                    val mime = aEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) { audioMime = mime; tracks += Track(aEx, i, false); break }
                }
            }
            if (tracks.isEmpty()) throw DownloadException(ErrorKind.Remux, "İndirilen dosyada okunabilir video ya da ses izi bulunamadı.")
            tracks.forEach { t ->
                val mime = t.extractor.getTrackFormat(t.srcIndex).getString(MediaFormat.KEY_MIME)!!
                if (!isMp4Compatible(mime)) throw DownloadException(
                    ErrorKind.Unsupported,
                    "Bu akışın kodeği ($mime) MP4 içine kayıpsız aktarılamıyor. Başka bir kalite seçeneği deneyin.",
                )
            }

            muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)
            var maxInput = 1 shl 20
            tracks.forEach { t ->
                val fmt = t.extractor.getTrackFormat(t.srcIndex)
                if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxInput = maxOf(maxInput, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                t.extractor.selectTrack(t.srcIndex)
                t.dstIndex = muxer.addTrack(fmt)
            }
            val buffer = ByteBuffer.allocateDirect(maxOf(maxInput, 4 shl 20))
            val info = MediaCodec.BufferInfo()
            muxer.start(); started = true

            // Kaynakların ilk örnek zamanı (TS akışları 10 sn gibi ofsetlerle başlayabilir).
            val sourceStartUs = extractors.distinct().mapNotNull { ex -> ex.sampleTime.takeIf { it >= 0 } }.minOrNull() ?: 0L
            var cutStartUs = sourceStartUs
            var cutEndUs = Long.MAX_VALUE
            if (trim != null) {
                val wantStart = sourceStartUs + (trim.startSeconds * 1_000_000).toLong()
                // Video varsa önceki anahtar kareye; ses ayrı extractor'daysa aynı noktaya hizalanır.
                val videoEx = tracks.firstOrNull { it.isVideo }?.extractor
                if (videoEx != null) {
                    videoEx.seekTo(wantStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    cutStartUs = videoEx.sampleTime.takeIf { it >= 0 } ?: wantStart
                } else cutStartUs = wantStart
                extractors.distinct().filter { it !== videoEx }.forEach { it.seekTo(cutStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                trim.endSeconds?.let { cutEndUs = sourceStartUs + (it * 1_000_000).toLong() }
            }

            val byExtractor = tracks.groupBy { it.extractor }
            val pending = byExtractor.keys.toMutableList()
            var wrote = 0
            var maxOutUs = 0L
            // İlerleme için toplam süre: kaynağın bildirdiği süre (TS'de çoğu zaman yok) ya da listedeki süre.
            val totalUs = tracks.maxOfOrNull { t -> t.extractor.getTrackFormat(t.srcIndex).let { f -> if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L } }
                ?.takeIf { it > 0 } ?: ((expectedSec ?: 0.0) * 1_000_000).toLong()
            // Birleştirilmiş HLS'te segment sınırında zaman damgası sıfırlanabilir / sıçrayabilir (EXT-X-DISCONTINUITY).
            // Kaynak başına düzeltme: 5 sn'den büyük geri ya da 30 sn'den büyük ileri sıçrama önceki zamanın ardına eklenir.
            val lastSrc = HashMap<MediaExtractor, Long>()
            val rebase = HashMap<MediaExtractor, Long>()
            while (pending.isNotEmpty()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                // Ayrı dosyalardaki video ve sesi zamana göre iç içe yaz (interleave).
                val ex = pending.minByOrNull { it.sampleTime.takeIf { t -> t >= 0 } ?: Long.MAX_VALUE }!!
                val idx = ex.sampleTrackIndex
                if (idx < 0) { pending.remove(ex); continue }
                val track = byExtractor[ex]!!.firstOrNull { it.srcIndex == idx }
                if (track == null) { ex.advance(); continue }
                val st = ex.sampleTime
                if (st >= cutEndUs) { pending.remove(ex); continue }
                if (st < cutStartUs && !track.isVideo) { ex.advance(); continue } // sesi kesim noktasına hizala
                buffer.clear()
                val size = ex.readSampleData(buffer, 0)
                if (size < 0) { pending.remove(ex); continue }
                val prevSrc = lastSrc[ex]
                if (prevSrc != null && trim == null && (st < prevSrc - 5_000_000 || st > prevSrc + 30_000_000)) {
                    rebase[ex] = (rebase[ex] ?: 0L) + (prevSrc + 40_000 - st)
                }
                lastSrc[ex] = st
                var t = st + (rebase[ex] ?: 0L) - cutStartUs
                if (t < 0) t = 0
                if (!track.isVideo && t <= track.lastWrittenUs) t = track.lastWrittenUs + 1 // ses: kesin artan
                track.lastWrittenUs = maxOf(track.lastWrittenUs, t)
                info.set(0, size, t, if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(track.dstIndex, buffer, info)
                maxOutUs = maxOf(maxOutUs, t)
                wrote++
                if (wrote % 500 == 0 && totalUs > 0) progress(maxOutUs.toDouble() / totalUs, "MP4'e dönüştürülüyor")
                ex.advance()
            }
            if (wrote == 0) throw DownloadException(ErrorKind.InvalidInput, "Seçilen zaman aralığında örnek bulunamadı.")
            muxer.stop(); started = false
            return RemuxReport(hasVideo = videoMime != null, hasAudio = audioMime != null, videoMime = videoMime, audioMime = audioMime, durationUs = maxOutUs, method = "MediaMuxer")
        } catch (e: DownloadException) {
            output.delete(); throw e
        } catch (e: InterruptedException) {
            output.delete(); throw e
        } catch (e: Exception) {
            output.delete()
            throw DownloadException(ErrorKind.Remux, "Dosya MP4 olarak birleştirilemedi (${e.javaClass.simpleName}).", e)
        } finally {
            runCatching { if (started) muxer?.stop() }
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
            sources.forEach { runCatching { it.close() } }
        }
    }

    private fun isMp4Compatible(mime: String): Boolean = when (mime) {
        MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_MPEG4, MediaFormat.MIMETYPE_VIDEO_H263 -> true
        MediaFormat.MIMETYPE_VIDEO_AV1 -> Build.VERSION.SDK_INT >= 34
        MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_AMR_NB, MediaFormat.MIMETYPE_AUDIO_AMR_WB -> true
        else -> false
    }
}
