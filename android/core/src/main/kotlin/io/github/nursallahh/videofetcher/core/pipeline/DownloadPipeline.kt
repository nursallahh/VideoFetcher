package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.download.HlsSegmentDownloader
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.download.SegmentMerger
import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.DashRepresentation
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.DownloadProgress
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.HlsSegment
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.ProgressListener
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.SubtitleFetcher
import io.github.nursallahh.videofetcher.core.util.Subtitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Kayıpsız kap dönüştürücü (masaüstündeki ffmpeg `-c copy` karşılığı). Android'de MediaMuxer, testlerde ffmpeg.
 * [audioOnly]: yalnızca ses izi yazılır (F2). [trim]: anahtar kareden başlayarak kırpılır (F9).
 */
interface Remuxer {
    fun remux(video: File, audio: File?, output: File, audioOnly: Boolean = false, trim: TimeRange? = null): RemuxReport
}

/** F12: yeniden kodlama gerektiren efektler (Android'de Media3 Transformer). */
interface VideoProcessor {
    /** [burnIn] doluysa altyazılar görüntüye yakılır (efekt None olsa da yeniden kodlanır). */
    fun process(input: File, output: File, effect: VideoEffect, progress: (Double) -> Unit, burnIn: List<Subtitles.Cue>? = null)
}

data class RemuxReport(val hasVideo: Boolean, val hasAudio: Boolean, val videoMime: String? = null, val audioMime: String? = null)

data class PipelineResult(
    val file: File,
    val mimeType: String,
    val extension: String,
    val hasAudio: Boolean?,
    val warnings: List<String>,
    /** F4: videonun yanına kaydedilecek .srt dosyası. */
    val subtitleFile: File? = null,
    val subtitleLanguage: String? = null,
)

/**
 * `ExecuteDownloadJobAsync` akışının platformdan bağımsız kısmı.
 * Çıktı [workDir] içinde kalır; kalıcı konuma (MediaStore/SAF) taşımak ve klasörü silmek çağıranın işidir.
 * `options.resumable=false` iken hata/iptalde ara dosyalar silinir; true iken (F5) korunur ve sonraki
 * çalıştırma tamamlanmış segment/parçaları yeniden indirmez. Başarısız bir iş asla dosya döndürmez.
 */
class DownloadPipeline(
    private val http: HttpFetcher,
    private val remuxer: Remuxer,
    private val range: RangeDownloader = RangeDownloader(http),
    private val hls: HlsSegmentDownloader = HlsSegmentDownloader(http),
    private val processor: VideoProcessor? = null,
    private val subtitles: SubtitleFetcher = SubtitleFetcher(http),
) {
    suspend fun run(
        candidate: MediaCandidate,
        workDir: File,
        listener: ProgressListener,
        options: DownloadOptions = DownloadOptions(resumable = false),
    ): PipelineResult = withContext(Dispatchers.IO) {
        candidate.unsupportedReason?.let { throw DownloadException(ErrorKind.Unsupported, it) }
        val burn = options.burnSubtitles && options.subtitle != null && !candidate.audioOnly
        if ((options.effect != VideoEffect.None || burn) && processor == null) {
            throw DownloadException(ErrorKind.Unsupported, "Bu cihazda görüntü işleme (efekt / altyazı yakma) yapılamıyor.")
        }
        workDir.mkdirs()
        val progress = MonotonicProgress(listener)
        val effectShare = if ((options.effect != VideoEffect.None || burn) && !candidate.audioOnly) 0.3 else 0.0
        try {
            progress.scale(0.0, 1.0 - effectShare)
            var result = when (candidate.protocol) {
                StreamProtocol.DirectFile -> direct(candidate, workDir, progress, options)
                StreamProtocol.Hls -> hlsJob(candidate, workDir, progress, options)
                StreamProtocol.Dash -> dashJob(candidate, workDir, progress, options)
            }
            var cues: List<Subtitles.Cue>? = null
            options.subtitle?.let { sub ->
                try {
                    val srt = File(workDir, "subtitle.srt")
                    subtitles.downloadAsSrt(sub, candidate.headers, srt, options.trim)
                    result = result.copy(subtitleFile = srt, subtitleLanguage = sub.language)
                    if (burn) cues = Subtitles.parse(srt.readText()).takeIf { it.isNotEmpty() }
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    result = result.copy(warnings = result.warnings + "Altyazı indirilemedi (${e.message ?: e.javaClass.simpleName}); video altyazısız kaydedildi.")
                }
            }
            if (effectShare > 0 && (options.effect != VideoEffect.None || cues != null)) {
                result = applyEffect(result, workDir, progress, options.effect, 1.0 - effectShare, cues)
            }
            result
        } catch (e: Throwable) {
            if (!options.resumable || e is DownloadException && e.kind in setOf(ErrorKind.Drm, ErrorKind.Unsupported, ErrorKind.NotFound)) {
                workDir.deleteRecursively()
            }
            throw e
        }
    }

    private fun applyEffect(r: PipelineResult, dir: File, p: MonotonicProgress, effect: VideoEffect, from: Double, cues: List<Subtitles.Cue>?): PipelineResult {
        if (r.mimeType != "video/mp4") throw DownloadException(ErrorKind.Unsupported, "Görüntü efekti yalnızca MP4 çıktıya uygulanabilir.")
        p.scale(from, 1.0)
        p.emit(DownloadProgress(JobState.Merging, 0.0, message = when {
            effect == VideoEffect.HdrToSdr -> "HDR → SDR dönüştürülüyor"
            effect == VideoEffect.Cinema -> "Sinema iyileştirmesi uygulanıyor"
            else -> "Altyazı videoya yazılıyor"
        }))
        val out = File(dir, "output_fx.mp4")
        try {
            processor!!.process(r.file, out, effect, { f -> p.emit(DownloadProgress(JobState.Merging, f, message = "Görüntü işleniyor")) }, cues)
        } catch (e: CancellationException) { out.delete(); throw e
        } catch (e: DownloadException) { out.delete(); throw e
        } catch (e: Exception) {
            out.delete(); throw DownloadException(ErrorKind.Remux, "Görüntü efekti uygulanamadı: ${e.message}", e)
        }
        r.file.delete()
        return r.copy(file = out)
    }

    private suspend fun direct(c: MediaCandidate, dir: File, p: MonotonicProgress, o: DownloadOptions): PipelineResult {
        val needsRemux = c.audioOnly || o.trim != null
        p.phase(0.0, if (needsRemux) 0.9 else 1.0)
        p.emit(DownloadProgress(JobState.Preparing, null, message = "Bağlantı yoklanıyor"))
        val raw = range.download(c.url, c.headers, File(dir, "direct.bin"), p, resume = o.resumable)
        val kind = raw.inputStream().use { s -> ByteArray(16).let { b -> val n = s.read(b); MediaClassifier.sniff(b, maxOf(n, 0)) } }
        if (kind == MediaClassifier.Sniffed.Html) throw DownloadException(ErrorKind.Unsupported, "Bağlantı video yerine bir web sayfası döndürdü. Sayfayı tarayıcıda açıp videoyu oradan yakalayın.")
        if (needsRemux) return finalize(raw, null, dir, p, c, o, deleteInputs = true)
        val (ext, mime) = when (kind) {
            MediaClassifier.Sniffed.WebM -> "webm" to "video/webm"
            else -> "mp4" to "video/mp4"
        }
        val out = File(dir, "output.$ext"); raw.renameTo(out)
        return PipelineResult(out, mime, ext, null, emptyList())
    }

    private suspend fun hlsJob(c: MediaCandidate, dir: File, p: MonotonicProgress, o: DownloadOptions): PipelineResult {
        val warnings = mutableListOf<String>()
        p.emit(DownloadProgress(JobState.Preparing, null, message = "Parça listesi alınıyor"))
        var text = c.prefetchedManifest?.takeIf { HlsParser.looksLikeHls(it) } ?: http.fetchText(c.url, c.headers)
        var base = c.url
        var parsed = HlsParser.parse(text, base, c.title, c.headers)
        var sepAudio = if (c.audioOnly) null else c.separateAudioUrl
        if (parsed.isMaster) {
            val pick = (if (c.audioOnly) parsed.variants.minByOrNull { it.bandwidthBps ?: Long.MAX_VALUE } else parsed.variants.firstOrNull())
                ?: throw DownloadException(ErrorKind.Unsupported, "HLS listesinde video yok.")
            if (c.audioOnly && pick.separateAudioUrl != null) {
                base = pick.separateAudioUrl
            } else {
                sepAudio = sepAudio ?: pick.separateAudioUrl.takeIf { !c.audioOnly }
                base = pick.url
            }
            text = http.fetchText(base, c.headers)
            parsed = HlsParser.parse(text, base, c.title, c.headers)
        }
        if (parsed.isEncrypted) throw DownloadException(ErrorKind.Drm, "Bu içerik şifreli (${parsed.keyMethod}). Korumalı içerik indirilemez.")
        if (parsed.segments.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "HLS segment listesi boş.")
        if (parsed.isLive) warnings += "Canlı yayın: yalnızca şu an listede bulunan bölüm indirildi."

        // F9: yalnızca kırpma aralığıyla kesişen segmentler indirilir.
        val (segments, localTrim) = HlsTrim.select(parsed.segments, o.trim)

        val audioWeight = if (sepAudio != null) 0.2 else 0.0
        p.phase(0.0, 0.9 - audioWeight)
        val (videoMerged, vc) = downloadAndMerge(segments, c, dir, "video", p)

        var audioMerged: File? = null
        if (sepAudio != null) {
            val aText = http.fetchText(sepAudio, c.headers)
            val aParsed = HlsParser.parse(aText, sepAudio, c.title, c.headers)
            if (aParsed.isEncrypted) throw DownloadException(ErrorKind.Drm, "Ses akışı şifreli. Korumalı içerik indirilemez.")
            if (aParsed.segments.isNotEmpty()) {
                p.phase(0.9 - audioWeight, 0.9)
                val (aSegs, _) = HlsTrim.select(aParsed.segments, o.trim)
                audioMerged = downloadAndMerge(aSegs, c, dir, "audio", p).first
            }
        }
        val effective = o.copy(trim = localTrim)
        return try {
            finalize(videoMerged, audioMerged, dir, p, c, effective, deleteInputs = true).let { it.copy(warnings = warnings + it.warnings) }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            // MP4'e çevrilemezse ve ayrı ses/kırpma yoksa ham .ts yine oynatılabilir: açıkça belirterek kaydet.
            if (vc == SegmentMerger.Container.Ts && audioMerged == null && localTrim == null && !c.audioOnly && videoMerged.exists()) {
                warnings += "MP4'e dönüştürülemedi (${e.message ?: "bilinmeyen hata"}); dosya .ts olarak kaydedildi. VLC gibi oynatıcılarla açılabilir."
                PipelineResult(videoMerged, "video/mp2t", "ts", null, warnings)
            } else {
                throw e as? DownloadException ?: DownloadException(ErrorKind.Remux, "Video MP4 olarak birleştirilemedi: ${e.message}", e)
            }
        }
    }

    /** F5: birleştirilmiş dosya ve `.done` işareti varsa segmentler yeniden indirilmez. */
    private suspend fun downloadAndMerge(segments: List<HlsSegment>, c: MediaCandidate, dir: File, name: String, p: MonotonicProgress): Pair<File, SegmentMerger.Container> {
        val marker = File(dir, "${name}_merged.done")
        if (marker.exists()) {
            val ext = marker.readText().trim()
            val f = File(dir, "${name}_merged.$ext")
            if (f.isFile && f.length() > 0) {
                p.emit(DownloadProgress(JobState.Downloading, 1.0, f.length(), f.length(), "Önceden indirilmiş parçalar kullanılıyor"))
                return f to SegmentMerger.Container.entries.first { it.ext == ext }
            }
        }
        val segs = hls.download(segments, c.headers, File(dir, name), p)
        p.emit(DownloadProgress(JobState.Merging, null, message = "Parçalar birleştiriliyor"))
        val merged = SegmentMerger.merge(segs, File(dir, "${name}_merged"))
        marker.writeText(merged.second.ext)
        File(dir, name).deleteRecursively()
        return merged
    }

    private suspend fun dashJob(c: MediaCandidate, dir: File, p: MonotonicProgress, o: DownloadOptions): PipelineResult {
        val manifest = c.prefetchedManifest?.takeIf { it.contains("<MPD", true) } ?: c.masterUrl?.let { http.fetchText(it, c.headers) }
        val dash = manifest?.let { runCatching { DashParser.parse(it, c.masterUrl ?: c.url) }.getOrNull() }
        val videoRep = dash?.videoTracks?.firstOrNull { c.dashVideoRepId != null && it.id == c.dashVideoRepId }
        val audioRep = dash?.audioTracks?.firstOrNull { c.dashAudioRepId != null && it.id == c.dashAudioRepId }

        if (c.audioOnly) {
            p.phase(0.0, 0.9)
            val a = fetchDashRep(audioRep, c.url, c, dir, "audio", p, o) ?: throw DownloadException(ErrorKind.Unsupported, "DASH ses akışı bulunamadı.")
            return finalize(a, null, dir, p, c, o, deleteInputs = true)
        }
        val audioUrl = c.separateAudioUrl
        p.phase(0.0, if (audioUrl != null) 0.75 else 0.9)
        val video = fetchDashRep(videoRep, c.url, c, dir, "video", p, o)!!
        var audio: File? = null
        if (audioUrl != null || audioRep != null) {
            p.phase(0.75, 0.9)
            audio = fetchDashRep(audioRep, audioUrl, c, dir, "audio", p, o)
        }
        return finalize(video, audio, dir, p, c, o, deleteInputs = true)
    }

    /** Segmentli temsil → segment indirici + birleştirme; tek dosyalı → range indirici. */
    private suspend fun fetchDashRep(rep: DashRepresentation?, fallbackUrl: String?, c: MediaCandidate, dir: File, name: String, p: MonotonicProgress, o: DownloadOptions): File? {
        val segs = rep?.segments
        if (segs != null) {
            if (segs.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "DASH segment listesi boş.")
            return downloadAndMerge(segs, c, dir, "dash_$name", p).first
        }
        val url = rep?.url ?: fallbackUrl ?: return null
        return range.download(url, c.headers, File(dir, "dash_$name.mp4"), p, resume = o.resumable)
    }

    private fun finalize(video: File, audio: File?, dir: File, p: MonotonicProgress, c: MediaCandidate, o: DownloadOptions, deleteInputs: Boolean): PipelineResult {
        p.phase(0.9, 1.0)
        p.emit(DownloadProgress(JobState.Merging, 0.0, message = when {
            c.audioOnly -> "Ses ayıklanıyor (kayıpsız)"
            o.trim != null -> "Kırpılıyor (kayıpsız)"
            else -> "MP4 olarak birleştiriliyor (kayıpsız)"
        }))
        val ext = if (c.audioOnly) "m4a" else "mp4"
        val out = File(dir, "output.$ext")
        val report = try {
            remuxer.remux(video, audio, out, c.audioOnly, o.trim)
        } catch (e: CancellationException) { out.delete(); throw e
        } catch (e: DownloadException) { out.delete(); throw e
        } catch (e: Exception) {
            out.delete(); throw DownloadException(ErrorKind.Remux, "Dosya birleştirilemedi: ${e.message}", e)
        }
        val warnings = mutableListOf<String>()
        if (c.audioOnly && !report.hasAudio) { out.delete(); throw DownloadException(ErrorKind.Unsupported, "Bu akışta ses izi bulunamadı.") }
        if (!c.audioOnly && !report.hasVideo && audio == null) { out.delete(); throw DownloadException(ErrorKind.Remux, "Birleştirilen dosyada video izi bulunamadı.") }
        if (!c.audioOnly && !report.hasAudio) warnings += "Bu akışta ses izi bulunamadı; video sessiz kaydedildi."
        if (o.trim != null) warnings += "Kırpma anahtar kareden başlar; başlangıç birkaç saniye erken olabilir."
        if (deleteInputs) { video.delete(); audio?.delete() }
        p.emit(DownloadProgress(JobState.Merging, 1.0, message = "Birleştirildi"))
        return PipelineResult(out, if (c.audioOnly) "audio/mp4" else "video/mp4", ext, report.hasAudio, warnings)
    }
}

/** F9: HLS'te kırpma aralığıyla kesişen segmentleri seçer; yerel (seçilen ilk segmente göre) aralığı döndürür. */
object HlsTrim {
    fun select(segments: List<HlsSegment>, trim: TimeRange?): Pair<List<HlsSegment>, TimeRange?> {
        if (trim == null) return segments to null
        if (segments.none { it.durationSeconds > 0 }) return segments to trim
        val init = segments.filter { it.durationSeconds == 0.0 && it.index == segments.first().index }
        val media = segments - init.toSet()
        var t = 0.0
        val picked = mutableListOf<HlsSegment>()
        var firstStart: Double? = null
        for (s in media) {
            val sStart = t; val sEnd = t + s.durationSeconds
            t = sEnd
            if (sEnd <= trim.startSeconds) continue
            if (trim.endSeconds != null && sStart >= trim.endSeconds) break
            if (firstStart == null) firstStart = sStart
            picked += s
        }
        if (picked.isEmpty()) throw DownloadException(ErrorKind.InvalidInput, "Kırpma aralığı videonun süresi dışında.")
        val off = firstStart ?: 0.0
        val local = TimeRange((trim.startSeconds - off).coerceAtLeast(0.0), trim.endSeconds?.let { it - off })
        return (init + picked) to local
    }
}

/**
 * Aşamaları tek bir 0..1 ilerlemeye eşler ve geri gitmesini engeller
 * (masaüstündeki `_maxProgressPct` mantığı; ses aşaması ilerlemeyi sıfırlamaz).
 * [scale]: dış aralık (ör. efekt aşaması için yer ayırmak); [phase] bu aralığın içinde çalışır.
 */
class MonotonicProgress(private val target: ProgressListener) : ProgressListener {
    private var outerStart = 0.0
    private var outerEnd = 1.0
    private var start = 0.0
    private var end = 1.0
    private var max = 0.0
    @Synchronized fun scale(from: Double, to: Double) { outerStart = from; outerEnd = to; start = 0.0; end = 1.0 }
    @Synchronized fun phase(from: Double, to: Double) { start = from; end = to }
    fun emit(p: DownloadProgress) = onProgress(p)
    @Synchronized override fun onProgress(progress: DownloadProgress) {
        val f = progress.fraction
        if (f == null) { target.onProgress(progress.copy(fraction = if (max > 0) max else null)); return }
        val inner = start + (end - start) * f.coerceIn(0.0, 1.0)
        val mapped = (outerStart + (outerEnd - outerStart) * inner).coerceAtLeast(max)
        max = mapped
        target.onProgress(progress.copy(fraction = mapped))
    }
}
