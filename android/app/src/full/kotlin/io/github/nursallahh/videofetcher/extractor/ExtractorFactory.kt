package io.github.nursallahh.videofetcher.extractor

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.pipeline.ExternalExtractor
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.Relevance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "full" flavor: youtubedl-android (yt-dlp + Python, GPL-3.0) ile sayfa çözümleme.
 * Masaüstündeki `YtDlpExtractorBridge.ExtractAsync` (`--dump-single-json`) karşılığı. İndirmeyi yt-dlp'ye
 * bırakmak yerine, döndürdüğü biçimleri VideoFetcher'ın kendi indirme hattına aday olarak verir.
 * DRM'li biçimler (`has_drm`) atlanır.
 */
object ExtractorFactory {
    fun create(context: Context): ExternalExtractor = YtDlpExtractor(context.applicationContext)
}

private class YtDlpExtractor(private val context: Context) : ExternalExtractor {
    @Volatile private var initialized = false
    override val name = "yt-dlp"
    override val available = true

    private fun ensureInit() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            YoutubeDL.getInstance().init(context)
            runCatching { FFmpeg.getInstance().init(context) }
            initialized = true
        }
    }

    /**
     * Uygulamayla gelen yt-dlp kopyası zamanla eskir; YouTube gibi siteler sık değiştiği için eski sürüm video
     * bulamaz. Günde en çok bir kez (ve çözümleme başarısız olunca) GitHub'daki son kararlı sürüme güncellenir.
     */
    private fun updateIfStale(force: Boolean): Boolean {
        val prefs = context.getSharedPreferences("ytdlp", Context.MODE_PRIVATE)
        val last = prefs.getLong("updated", 0)
        if (!force && System.currentTimeMillis() - last < 24 * 3_600_000L) return false
        return try {
            ensureInit()
            val status = YoutubeDL.getInstance().updateYoutubeDL(context)
            prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
            Log.i("VideoFetcher", "yt-dlp güncelleme: $status")
            true
        } catch (e: Exception) {
            Log.w("VideoFetcher", "yt-dlp güncellenemedi: ${e.javaClass.simpleName}")
            false
        }
    }

    override suspend fun extract(pageUrl: String, headers: Map<String, String>): List<MediaCandidate> = withContext(Dispatchers.IO) {
        runCatching { updateIfStale(force = false) }
        try {
            extractOnce(pageUrl, headers)
        } catch (e: DownloadException) {
            // Eski yt-dlp sürümü: güncelleyip bir kez daha dene
            if (updateIfStale(force = true)) extractOnce(pageUrl, headers) else throw e
        }
    }

    private fun extractOnce(pageUrl: String, headers: Map<String, String>): List<MediaCandidate> {
        return try {
            ensureInit()
            val req = YoutubeDLRequest(pageUrl).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                headers["User-Agent"]?.let { addOption("--user-agent", it) }
                headers["Referer"]?.let { addOption("--referer", it) }
            }
            val info = YoutubeDL.getInstance().getInfo(req)
            val title = Relevance.displayTitle(info.title ?: "Video")
            val duration = (info.duration).toDouble()
            val formats = info.formats.orEmpty().filter { f -> f.url?.startsWith("http") == true }
            fun hasV(f: com.yausername.youtubedl_android.mapper.VideoFormat) = f.vcodec != null && f.vcodec != "none"
            fun hasA(f: com.yausername.youtubedl_android.mapper.VideoFormat) = f.acodec != null && f.acodec != "none"
            // MP4'e kayıpsız girebilen kodekler: görüntü H.264/H.265 (AV1 yalnız Android 14+), ses AAC.
            fun mp4Video(f: com.yausername.youtubedl_android.mapper.VideoFormat) = f.vcodec.orEmpty().let { v ->
                v.startsWith("avc") || v.startsWith("h264") || v.startsWith("hev") || v.startsWith("hvc") ||
                    (v.startsWith("av01") && android.os.Build.VERSION.SDK_INT >= 34)
            }
            fun mp4Audio(f: com.yausername.youtubedl_android.mapper.VideoFormat) = f.acodec.orEmpty().let { a -> a.startsWith("mp4a") || a.startsWith("aac") }
            // YouTube / Instagram'da yüksek kaliteler sessiz gelir, ses ayrıdır: en iyi AAC ses her sessiz görüntüye eşlenir.
            val bestAudio = formats.filter { !hasV(it) && hasA(it) && mp4Audio(it) && MediaClassifier.classify(it.url!!) != StreamProtocol.Dash }
                .maxByOrNull { it.abr.toDouble().takeIf { a -> a > 0 } ?: it.tbr.toDouble() }
            val list = formats.mapNotNull { f ->
                val url = f.url!!
                // Protokol URL'den belirlenir; parçalı DASH (yt-dlp'nin kendi birleştirdiği) biçimler atlanır.
                val proto = when (MediaClassifier.classify(url)) {
                    StreamProtocol.Hls -> StreamProtocol.Hls
                    StreamProtocol.Dash -> return@mapNotNull null
                    else -> StreamProtocol.DirectFile
                }
                val hasVideo = hasV(f)
                val hasAudio = hasA(f)
                if (!hasVideo && !hasAudio) return@mapNotNull null
                if (!hasVideo && !mp4Audio(f)) return@mapNotNull null // Opus/Vorbis yerine AAC sesi sunulur
                if (hasVideo && proto == StreamProtocol.DirectFile && !mp4Video(f)) return@mapNotNull null // VP9 vb. MP4'e kopyalanamaz
                val silent = hasVideo && !hasAudio && proto == StreamProtocol.DirectFile
                val pairAudio = if (silent) bestAudio?.url else null
                val res = if (f.height > 0 && f.width > 0) "${f.width}x${f.height}" else if (hasVideo) "Auto" else "Ses"
                val bw = ((f.tbr + if (pairAudio != null) (bestAudio?.tbr ?: 0) else 0) * 1000).toLong().takeIf { it > 0 }
                MediaCandidate(
                    id = Ids.short(), url = url, title = title, protocol = proto,
                    videoCodec = f.vcodec ?: "", audioCodec = if (pairAudio != null) bestAudio?.acodec ?: "" else f.acodec ?: "", resolution = res, bandwidthBps = bw,
                    headers = headers + f.httpHeaders.orEmpty(), durationSeconds = duration,
                    relevanceScore = Relevance.score(duration, bw, url, res, isAdaptive = proto == StreamProtocol.Hls),
                    sizeBytes = Relevance.estimatedSizeBytes(duration, bw),
                    audioOnly = !hasVideo,
                    separateAudioUrl = pairAudio,
                    masterUrl = pageUrl,
                    unsupportedReason = if (silent && pairAudio == null) "Bu biçim sessiz (yalnızca görüntü); sesli bir biçim seçin." else null,
                )
            }
            // Aynı çözünürlükten yalnızca en yüksek bit hızlısı kalsın (liste sade olsun).
            list.groupBy { it.resolution + "|" + it.audioOnly + "|" + it.protocol }.values.map { g -> g.maxByOrNull { it.bandwidthBps ?: 0 }!! }
        } catch (e: Exception) {
            Log.w("VideoFetcher", "yt-dlp çözümleme hatası: ${e.javaClass.simpleName}")
            // yt-dlp'nin kendi açıklaması (ör. "Sign in to confirm…", "Private video") kullanıcıya kısaca gösterilir
            val why = e.message?.lineSequence()?.firstOrNull { it.contains("ERROR", true) }?.substringAfter("ERROR:")?.trim()?.take(140)
            throw DownloadException(ErrorKind.Unsupported, "yt-dlp bu sayfadan video çıkaramadı" + (why?.let { ": $it" } ?: "."), e)
        }
    }
}
