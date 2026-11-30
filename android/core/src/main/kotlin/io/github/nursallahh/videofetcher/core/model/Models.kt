package io.github.nursallahh.videofetcher.core.model

/** Masaüstü `StreamProtocol` karşılığı. */
enum class StreamProtocol { DirectFile, Hls, Dash }

/** Masaüstü `JobState` karşılığı; Android akışı için `Cancelled` ve (F5) `Paused` eklendi. */
enum class JobState { Queued, Preparing, Downloading, Merging, Saving, Done, Failed, Cancelled, Paused }

/** F4: altyazı kaynağı. [format] "vtt", "srt" ya da "hls" (WebVTT segmentlerinden oluşan HLS listesi). */
data class SubtitleTrack(val language: String, val name: String, val url: String, val format: String)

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
    /** F2: yalnızca ses çıkarılır (.m4a). */
    val audioOnly: Boolean = false,
    /** F4: bu akışla ilişkili altyazılar (HLS master listesi ya da sayfada yakalananlar). */
    val subtitles: List<SubtitleTrack> = emptyList(),
    /** F6: segmentli DASH için MPD içindeki Representation kimlikleri; MPD metni [prefetchedManifest]'te. */
    val dashVideoRepId: String? = null,
    val dashAudioRepId: String? = null,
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
    val id: String = "",
    /** F6: segmentli temsilin açılmış segment listesi (ilk eleman init segmenti olabilir). Çözülemediyse null. */
    val segments: List<HlsSegment>? = null,
    val durationSeconds: Double = 0.0,
)

data class DashManifest(
    val isDrmProtected: Boolean,
    val drmScheme: String?,
    val videoTracks: List<DashRepresentation>,
    val audioTracks: List<DashRepresentation>,
    val periodCount: Int = 1,
    val isLive: Boolean = false,
    /** MPD içindeki metin izleri (tek dosyalı WebVTT/SRT). */
    val subtitles: List<SubtitleTrack> = emptyList(),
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

/** F9: kırpma aralığı (saniye). [endSeconds] null ise sona kadar. */
data class TimeRange(val startSeconds: Double, val endSeconds: Double?) {
    init { require(startSeconds >= 0 && (endSeconds == null || endSeconds > startSeconds)) { "Geçersiz zaman aralığı" } }
}

/** F12: yeniden kodlama gerektiren görüntü işlemleri. */
/** Shrink: H.265 ile yeniden kodlayıp boyutu ~%60 küçültür (görüntü neredeyse aynı). */
enum class VideoEffect { None, HdrToSdr, Cinema, Shrink }

/** İş başına seçenekler (B2 ekranı). */
data class DownloadOptions(
    val trim: TimeRange? = null,
    val effect: VideoEffect = VideoEffect.None,
    /** F4: indirilip videonun yanına .srt olarak kaydedilecek altyazı. */
    val subtitle: SubtitleTrack? = null,
    /** F5: hata/iptalde ara dosyaları koru; sonraki çalıştırmada kaldığı yerden devam et. */
    val resumable: Boolean = true,
    /** Altyazıyı görüntüye yak (yeniden kodlar; her oynatıcıda görünür). [subtitle] gerekir. */
    val burnSubtitles: Boolean = false,
    /**
     * Sayfada ve dosyanın içinde altyazı yoksa bu dilde internetten (OpenSubtitles/Podnapisi) aranır; null: aranmaz.
     */
    val onlineSubtitleLang: String? = null,
    /**
     * İstenen altyazı dili ("tr", "en"; null: altyazısız). Sıra: sitedeki altyazılar (dili metinden doğrulanır) →
     * videonun içindeki iz → internet (yalnız [onlineSubtitleLang] doluysa). [subtitle] elle seçildiyse doğrudan o kullanılır.
     */
    val subtitleLang: String? = null,
    /** Bulunan altyazıyı MP4'ün içine açılıp kapatılabilir iz olarak göm (olmazsa yanına .srt). */
    val embedSubtitles: Boolean = true,
    /** İnternetten gelen altyazıyı sese göre otomatik eşitle (kayık altyazı düzeltmesi). */
    val autoSyncSubtitles: Boolean = true,
)
