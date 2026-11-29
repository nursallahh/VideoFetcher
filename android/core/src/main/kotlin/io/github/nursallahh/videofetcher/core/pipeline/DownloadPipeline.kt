package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.download.HlsSegmentDownloader
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.download.SegmentMerger
import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.ProgressListener
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Kayıpsız kap dönüştürücü (masaüstündeki ffmpeg `-c copy` karşılığı). Android'de MediaMuxer, testlerde ffmpeg. */
interface Remuxer {
    /** [audio] null değilse videodaki ses yerine/yanına bu dosyanın ilk ses izi eklenir. */
    fun remux(video: File, audio: File?, output: File): RemuxReport
}

data class RemuxReport(val hasVideo: Boolean, val hasAudio: Boolean, val videoMime: String? = null, val audioMime: String? = null)

data class PipelineResult(
    val file: File,
    val mimeType: String,
    val extension: String,
    val hasAudio: Boolean?,
    val warnings: List<String>,
)

/**
 * `ExecuteDownloadJobAsync` akışının platformdan bağımsız kısmı.
 * Çıktı [workDir] içinde kalır; kalıcı konuma (MediaStore) taşımak çağıranın işidir.
 * Hata ya da iptalde ara dosyalar silinir; başarısız bir iş asla dosya döndürmez.
 */
class DownloadPipeline(
    private val http: HttpFetcher,
    private val remuxer: Remuxer,
    private val range: RangeDownloader = RangeDownloader(http),
    private val hls: HlsSegmentDownloader = HlsSegmentDownloader(http),
) {
    suspend fun run(candidate: MediaCandidate, workDir: File, listener: ProgressListener): PipelineResult = withContext(Dispatchers.IO) {
        candidate.unsupportedReason?.let { throw DownloadException(ErrorKind.Unsupported, it) }
        workDir.mkdirs()
        val progress = MonotonicProgress(listener)
        try {
            when (candidate.protocol) {
                StreamProtocol.DirectFile -> direct(candidate, workDir, progress)
                StreamProtocol.Hls -> hlsJob(candidate, workDir, progress)
                StreamProtocol.Dash -> dashJob(candidate, workDir, progress)
            }
        } catch (e: CancellationException) {
            workDir.deleteRecursively(); throw e
        } catch (e: Throwable) {
            workDir.deleteRecursively(); throw e
        }
    }

    private suspend fun direct(c: MediaCandidate, dir: File, p: MonotonicProgress): PipelineResult {
        p.phase(0.0, 1.0)
        p.emit(DownloadProgress(JobState.Preparing, null, message = "Bağlantı yoklanıyor"))
        val raw = range.download(c.url, c.headers, File(dir, "direct.bin"), p)
        val kind = raw.inputStream().use { s -> ByteArray(16).let { b -> val n = s.read(b); MediaClassifier.sniff(b, maxOf(n, 0)) } }
        if (kind == MediaClassifier.Sniffed.Html) throw DownloadException(ErrorKind.Unsupported, "Bağlantı video yerine bir web sayfası döndürdü. Sayfayı tarayıcıda açıp videoyu oradan yakalayın.")
        val (ext, mime) = when (kind) {
            MediaClassifier.Sniffed.WebM -> "webm" to "video/webm"
            else -> "mp4" to "video/mp4"
        }
        val out = File(dir, "output.$ext"); raw.renameTo(out)
        return PipelineResult(out, mime, ext, null, emptyList())
    }

    private suspend fun hlsJob(c: MediaCandidate, dir: File, p: MonotonicProgress): PipelineResult {
        val warnings = mutableListOf<String>()
        p.emit(DownloadProgress(JobState.Preparing, null, message = "Parça listesi alınıyor"))
        var text = c.prefetchedManifest?.takeIf { HlsParser.looksLikeHls(it) } ?: http.fetchText(c.url, c.headers)
        var base = c.url
        var parsed = HlsParser.parse(text, base, c.title, c.headers)
        var sepAudio = c.separateAudioUrl
        if (parsed.isMaster) {
            val best = parsed.variants.firstOrNull() ?: throw DownloadException(ErrorKind.Unsupported, "HLS listesinde video yok.")
            sepAudio = sepAudio ?: best.separateAudioUrl
            text = http.fetchText(best.url, c.headers); base = best.url
            parsed = HlsParser.parse(text, base, c.title, c.headers)
        }
        if (parsed.isEncrypted) throw DownloadException(ErrorKind.Drm, "Bu içerik şifreli (${parsed.keyMethod}). Korumalı içerik indirilemez.")
        if (parsed.segments.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "HLS segment listesi boş.")
        if (parsed.isLive) warnings += "Canlı yayın: yalnızca şu an listede bulunan bölüm indirildi."

        val audioWeight = if (sepAudio != null) 0.2 else 0.0
        p.phase(0.0, 0.9 - audioWeight)
        val segs = hls.download(parsed.segments, c.headers, File(dir, "video"), p)
        p.emit(DownloadProgress(JobState.Merging, null, message = "Parçalar birleştiriliyor"))
        val (videoMerged, vc) = SegmentMerger.merge(segs, File(dir, "video_merged"))
        File(dir, "video").deleteRecursively()

        var audioMerged: File? = null
        if (sepAudio != null) {
            val aText = http.fetchText(sepAudio, c.headers)
            val aParsed = HlsParser.parse(aText, sepAudio, c.title, c.headers)
            if (aParsed.isEncrypted) throw DownloadException(ErrorKind.Drm, "Ses akışı şifreli. Korumalı içerik indirilemez.")
            if (aParsed.segments.isNotEmpty()) {
                p.phase(0.9 - audioWeight, 0.9)
                val aSegs = hls.download(aParsed.segments, c.headers, File(dir, "audio"), p)
                audioMerged = SegmentMerger.merge(aSegs, File(dir, "audio_merged")).first
                File(dir, "audio").deleteRecursively()
            }
        }

        p.phase(0.9, 1.0)
        p.emit(DownloadProgress(JobState.Merging, 0.0, message = "MP4 olarak birleştiriliyor (kayıpsız)"))
        val out = File(dir, "output.mp4")
        return try {
            val report = remuxer.remux(videoMerged, audioMerged, out)
            if (!report.hasVideo && audioMerged == null && vc != SegmentMerger.Container.Adts) throw DownloadException(ErrorKind.Remux, "Birleştirilen dosyada video izi bulunamadı.")
            if (!report.hasAudio) warnings += "Bu akışta ses izi bulunamadı; video sessiz kaydedildi."
            videoMerged.delete(); audioMerged?.delete()
            p.emit(DownloadProgress(JobState.Merging, 1.0, message = "Birleştirildi"))
            PipelineResult(out, "video/mp4", "mp4", report.hasAudio, warnings)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            out.delete()
            // MP4'e çevrilemezse ve ayrı ses yoksa ham .ts yine oynatılabilir bir dosyadır: açıkça belirterek kaydet.
            if (vc == SegmentMerger.Container.Ts && audioMerged == null) {
                warnings += "MP4'e dönüştürülemedi (${e.message ?: "bilinmeyen hata"}); dosya .ts olarak kaydedildi. VLC gibi oynatıcılarla açılabilir."
                PipelineResult(videoMerged, "video/mp2t", "ts", null, warnings)
            } else {
                throw e as? DownloadException ?: DownloadException(ErrorKind.Remux, "Video MP4 olarak birleştirilemedi: ${e.message}", e)
            }
        }
    }

    private suspend fun dashJob(c: MediaCandidate, dir: File, p: MonotonicProgress): PipelineResult {
        val audioUrl = c.separateAudioUrl
        p.phase(0.0, if (audioUrl != null) 0.75 else 0.9)
        val video = range.download(c.url, c.headers, File(dir, "dash_video.mp4"), p)
        var audio: File? = null
        if (audioUrl != null) {
            p.phase(0.75, 0.9)
            audio = range.download(audioUrl, c.headers, File(dir, "dash_audio.mp4"), p)
        }
        p.phase(0.9, 1.0)
        p.emit(DownloadProgress(JobState.Merging, 0.0, message = "Video ve ses birleştiriliyor (kayıpsız)"))
        val out = File(dir, "output.mp4")
        val report = try { remuxer.remux(video, audio, out) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw e as? DownloadException ?: DownloadException(ErrorKind.Remux, "DASH video ve ses birleştirilemedi: ${e.message}", e)
        }
        video.delete(); audio?.delete()
        val warnings = if (!report.hasAudio) listOf("Bu akışta ses izi bulunamadı; video sessiz kaydedildi.") else emptyList()
        return PipelineResult(out, "video/mp4", "mp4", report.hasAudio, warnings)
    }
}

/**
 * Aşamaları tek bir 0..1 ilerlemeye eşler ve geri gitmesini engeller
 * (masaüstündeki `_maxProgressPct` mantığı; ses aşaması ilerlemeyi sıfırlamaz).
 */
class MonotonicProgress(private val target: ProgressListener) : ProgressListener {
    private var start = 0.0
    private var end = 1.0
    private var max = 0.0
    fun phase(from: Double, to: Double) { start = from; end = to }
    fun emit(p: DownloadProgress) = onProgress(p)
    @Synchronized override fun onProgress(progress: DownloadProgress) {
        val f = progress.fraction
        if (f == null) { target.onProgress(progress.copy(fraction = if (max > 0) max else null)); return }
        val mapped = (start + (end - start) * f.coerceIn(0.0, 1.0)).coerceAtLeast(max)
        max = mapped
        target.onProgress(progress.copy(fraction = mapped))
    }
}
