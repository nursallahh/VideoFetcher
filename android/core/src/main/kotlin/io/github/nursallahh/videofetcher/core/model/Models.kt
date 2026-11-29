package io.github.nursallahh.videofetcher.core.model

/** Masaüstü `StreamProtocol` karşılığı. */
enum class StreamProtocol { DirectFile, Hls, Dash }

/** Masaüstü `JobState` karşılığı; Android akışı için `Cancelled` eklendi. */
enum class JobState { Queued, Preparing, Downloading, Merging, Saving, Done, Failed, Cancelled }

/**
 * Masaüstü `MediaStreamCandidate` karşılığı.
 * [unsupportedReason] doluysa aday listelenir ama indirme düğmesi gerekçesiyle devre dışı kalır.
 */
data class MediaCandidate(
    val id: String,
    val url: String,
    val title: String,
    val protocol: StreamProtocol,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val resolution: String = "",
    val bandwidthBps: Long? = null,
    val headers: Map<String, String> = emptyMap(),
    val durationSeconds: Double = 0.0,
    val relevanceScore: Int = 50,
    val separateAudioUrl: String? = null,
    val prefetchedManifest: String? = null,
    val masterUrl: String? = null,
    val sizeBytes: Long? = null,
    val unsupportedReason: String? = null,
)

/** [byteRange] doluysa segment, URL'nin yalnızca bu bayt aralığıdır (#EXT-X-BYTERANGE). */
data class HlsSegment(val index: Int, val url: String, val durationSeconds: Double, val byteRange: LongRange? = null)

data class HlsSubtitleTrack(val language: String, val name: String, val url: String)

data class HlsPlaylist(
    val isMaster: Boolean,
    val isEncrypted: Boolean,
    val keyMethod: String?,
    val variants: List<MediaCandidate>,
    val segments: List<HlsSegment>,
    val subtitles: List<HlsSubtitleTrack> = emptyList(),
    val isLive: Boolean = false,
) {
    val totalDurationSeconds: Double get() = segments.sumOf { it.durationSeconds }
}

data class DashRepresentation(
    val url: String,
    val codecs: String,
    val resolution: String,
    val bandwidthBps: Long?,
    /** Tek bir BaseURL dosyası mı (indirilebilir) yoksa SegmentTemplate/SegmentList mi. */
    val isSingleFile: Boolean,
)

data class DashManifest(
    val isDrmProtected: Boolean,
    val drmScheme: String?,
    val videoTracks: List<DashRepresentation>,
    val audioTracks: List<DashRepresentation>,
)

/**
 * İlerleme. [totalBytes] ya da [fraction] bilinmiyorsa UI belirsiz ilerleme göstergesi kullanır.
 */
data class DownloadProgress(
    val state: JobState,
    val fraction: Double?,
    val downloadedBytes: Long = 0,
    val totalBytes: Long? = null,
    val message: String = "",
)

fun interface ProgressListener {
    fun onProgress(progress: DownloadProgress)
}

enum class ErrorKind { InvalidInput, Network, Http, NotFound, Unsupported, Drm, Storage, Remux, Cancelled, Timeout }

/**
 * Kullanıcıya gösterilebilecek Türkçe mesaj taşır. Teknik ayrıntı yalnızca [cause] içinde kalır.
 * Mesajlarda URL sorgu parametreleri bulunmaz.
 */
class DownloadException(
    val kind: ErrorKind,
    override val message: String,
    cause: Throwable? = null,
    val httpCode: Int? = null,
) : Exception(message, cause)
