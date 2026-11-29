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

    override suspend fun extract(pageUrl: String, headers: Map<String, String>): List<MediaCandidate> = withContext(Dispatchers.IO) {
        try {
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
            info.formats.orEmpty().mapNotNull { f ->
                val url = f.url ?: return@mapNotNull null
                if (!url.startsWith("http")) return@mapNotNull null
                // Protokol URL'den belirlenir; parçalı DASH (yt-dlp'nin kendi birleştirdiği) biçimler atlanır.
                val proto = when (MediaClassifier.classify(url)) {
                    StreamProtocol.Hls -> StreamProtocol.Hls
                    StreamProtocol.Dash -> return@mapNotNull null
                    else -> StreamProtocol.DirectFile
                }
                val hasVideo = f.vcodec != null && f.vcodec != "none"
                val hasAudio = f.acodec != null && f.acodec != "none"
                if (!hasVideo && !hasAudio) return@mapNotNull null
                val res = if (f.height > 0 && f.width > 0) "${f.width}x${f.height}" else if (hasVideo) "Auto" else "Ses"
                val bw = (f.tbr * 1000).toLong().takeIf { it > 0 }
                MediaCandidate(
                    id = Ids.short(), url = url, title = title, protocol = proto,
                    videoCodec = f.vcodec ?: "", audioCodec = f.acodec ?: "", resolution = res, bandwidthBps = bw,
                    headers = headers + f.httpHeaders.orEmpty(), durationSeconds = duration,
                    relevanceScore = Relevance.score(duration, bw, url, res, isAdaptive = proto == StreamProtocol.Hls),
                    sizeBytes = Relevance.estimatedSizeBytes(duration, bw),
                    audioOnly = !hasVideo,
                    unsupportedReason = if (hasVideo && !hasAudio && proto == StreamProtocol.DirectFile) "Bu biçim sessiz (yalnızca görüntü); sesli bir biçim seçin." else null,
                )
            }
        } catch (e: Exception) {
            Log.w("VideoFetcher", "yt-dlp çözümleme hatası: ${e.javaClass.simpleName}")
            throw DownloadException(ErrorKind.Unsupported, "yt-dlp bu sayfadan video çıkaramadı.", e)
        }
    }
}
