package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import io.github.nursallahh.videofetcher.core.net.httpError
import io.github.nursallahh.videofetcher.core.net.readNBytesCompat
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.Relevance
import io.github.nursallahh.videofetcher.core.util.Urls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface ResolveResult {
    data class Streams(val candidates: List<MediaCandidate>, val warnings: List<String> = emptyList()) : ResolveResult
    data class Protected(val system: String) : ResolveResult
    /** Bağlantı bir web sayfası; medya yakalamak için tarayıcıda açılmalı. */
    data class WebPage(val url: String) : ResolveResult
}

/**
 * Masaüstündeki `OnMediaDetected` (HLS/DASH genişletme, DRM engeli, süre ve alaka hesabı) portu.
 * Ek olarak: tarayıcı açmadan doğrudan bağlantı analizi ([analyzeLink]).
 */
class CandidateResolver(private val http: HttpFetcher) {

    suspend fun analyzeLink(input: String, extraHeaders: Map<String, String> = emptyMap()): ResolveResult = withContext(Dispatchers.IO) {
        val url = MediaClassifier.normalizeUserInput(input)
            ?: throw DownloadException(ErrorKind.InvalidInput, "Geçerli bir bağlantı girin (ör. https://ornek.com/video.m3u8).")
        if (!url.startsWith("http", true)) throw DownloadException(ErrorKind.InvalidInput, "Yalnızca http/https bağlantıları desteklenir.")
        val title = Urls.pathOnly(url).substringAfterLast('/').substringBeforeLast('.').ifBlank { Urls.hostOf(url) ?: "Video" }
        val byName = MediaClassifier.classify(url)
        // İçeriğe bak: uzantı yanıltıcı olabilir (masaüstündeki magic-byte kontrolü).
        val (sniffed, contentType, size, finalUrl) = http.open(url, extraHeaders, "GET", 0L..4095L).use { r ->
            if (r.code !in 200..299) throw httpError(r.code, url)
            val head = r.body?.readNBytesCompat(4096) ?: ByteArray(0)
            val total = r.contentRange?.third ?: r.contentLength.takeIf { r.code == 200 }
            Quad(MediaClassifier.sniff(head, head.size), r.contentType, total, r.finalUrl)
        }
        val raw = MediaCandidate(Ids.short(), finalUrl, Relevance.displayTitle(title), StreamProtocol.DirectFile, headers = extraHeaders, sizeBytes = size)
        when {
            sniffed == MediaClassifier.Sniffed.Hls || byName == StreamProtocol.Hls && sniffed != MediaClassifier.Sniffed.Html ->
                resolve(raw.copy(protocol = StreamProtocol.Hls, sizeBytes = null))
            sniffed == MediaClassifier.Sniffed.Dash || byName == StreamProtocol.Dash && sniffed != MediaClassifier.Sniffed.Html ->
                resolve(raw.copy(protocol = StreamProtocol.Dash, sizeBytes = null))
            sniffed == MediaClassifier.Sniffed.Mp4 || sniffed == MediaClassifier.Sniffed.WebM || contentType.startsWith("video/", true) || byName == StreamProtocol.DirectFile ->
                resolve(raw.copy(resolution = "MP4"))
            else -> ResolveResult.WebPage(url)
        }
    }

    suspend fun resolve(candidate: MediaCandidate): ResolveResult = withContext(Dispatchers.IO) {
        val title = Relevance.displayTitle(candidate.title)
        when (candidate.protocol) {
            StreamProtocol.Hls -> resolveHls(candidate, title)
            StreamProtocol.Dash -> resolveDash(candidate, title)
            StreamProtocol.DirectFile -> {
                val size = candidate.sizeBytes ?: runCatching { RangeDownloader(http).probe(candidate.url, candidate.headers).totalBytes }.getOrNull()
                ResolveResult.Streams(listOf(candidate.copy(
                    title = title, sizeBytes = size,
                    relevanceScore = Relevance.score(0.0, candidate.bandwidthBps, candidate.url, candidate.resolution, isAdaptive = false)
                        .let { if ((size ?: 0) >= 10L * 1024 * 1024) minOf(100, it + 10) else it },
                )))
            }
        }
    }

    private fun resolveHls(c: MediaCandidate, title: String): ResolveResult {
        val text = c.prefetchedManifest?.takeIf { HlsParser.looksLikeHls(it) } ?: http.fetchText(c.url, c.headers)
        if (!HlsParser.looksLikeHls(text)) throw DownloadException(ErrorKind.Unsupported, "Bağlantı geçerli bir HLS (.m3u8) listesi döndürmedi.")
        val parsed = HlsParser.parse(text, c.url, title, c.headers)
        if (parsed.isEncrypted) return ResolveResult.Protected(parsed.keyMethod ?: "HLS-AES")
        if (parsed.isMaster && parsed.variants.isNotEmpty()) {
            var duration = 0.0
            runCatching {
                val sub = HlsParser.parse(http.fetchText(parsed.variants[0].url, c.headers), parsed.variants[0].url, title, c.headers)
                if (sub.isEncrypted) return ResolveResult.Protected(sub.keyMethod ?: "HLS-AES")
                duration = sub.totalDurationSeconds
            }
            val subs = parsed.subtitles.map { SubtitleTrack(it.language, it.name, it.url, "hls") } + c.subtitles
            val videos = parsed.variants.map { v ->
                v.copy(
                    title = title, durationSeconds = duration, masterUrl = c.url, subtitles = subs,
                    relevanceScore = Relevance.score(duration, v.bandwidthBps, v.url, v.resolution),
                    sizeBytes = Relevance.estimatedSizeBytes(duration, v.bandwidthBps),
                )
            }
            return ResolveResult.Streams(videos + listOfNotNull(audioOnlyFrom(videos, duration)))
        }
        val warnings = if (parsed.isLive) listOf("Canlı yayın: yalnızca şu an listede bulunan bölüm indirilir.") else emptyList()
        val d = parsed.totalDurationSeconds
        val main = c.copy(
            title = title, durationSeconds = d, resolution = c.resolution.ifBlank { "HLS" }, prefetchedManifest = text,
            relevanceScore = Relevance.score(d, c.bandwidthBps, c.url, c.resolution),
            sizeBytes = Relevance.estimatedSizeBytes(d, c.bandwidthBps),
        )
        return ResolveResult.Streams(listOfNotNull(main, audioOnlyFrom(listOf(main), d)), warnings)
    }

    /**
     * F2: yalnızca ses adayı. Ayrı ses grubu varsa yalnızca o indirilir; yoksa en düşük bant genişlikli
     * video indirilip ses izi ayıklanır (indirme boyutu videoyla aynıdır, bu durum etikette belirtilir).
     */
    private fun audioOnlyFrom(videos: List<MediaCandidate>, duration: Double): MediaCandidate? {
        if (videos.isEmpty()) return null
        val withSep = videos.firstOrNull { it.separateAudioUrl != null }
        val lowest = videos.minByOrNull { it.bandwidthBps ?: Long.MAX_VALUE }!!
        val top = videos.maxOf { it.relevanceScore }
        return if (withSep != null) {
            withSep.copy(
                id = Ids.short(), url = withSep.separateAudioUrl!!, separateAudioUrl = null, audioOnly = true,
                resolution = "Ses", videoCodec = "none", bandwidthBps = 128_000, prefetchedManifest = null,
                sizeBytes = Relevance.estimatedSizeBytes(duration, 128_000), relevanceScore = maxOf(40, top - 1),
            )
        } else {
            lowest.copy(
                id = Ids.short(), audioOnly = true, resolution = "Ses", videoCodec = "none",
                relevanceScore = maxOf(40, top - 1),
            )
        }
    }

    private fun resolveDash(c: MediaCandidate, title: String): ResolveResult {
        val text = c.prefetchedManifest?.takeIf { it.contains("<MPD", true) } ?: http.fetchText(c.url, c.headers)
        val dash = try { DashParser.parse(text, c.url) } catch (e: Exception) {
            throw DownloadException(ErrorKind.Unsupported, "DASH (.mpd) listesi okunamadı.", e)
        }
        if (dash.isDrmProtected) return ResolveResult.Protected(dash.drmScheme ?: "DASH-EME")
        val warnings = mutableListOf<String>()
        if (dash.periodCount > 1) warnings += "Bu DASH listesi ${dash.periodCount} bölümden (periyot) oluşuyor; yalnızca ilk bölüm indirilir."
        fun usable(r: io.github.nursallahh.videofetcher.core.model.DashRepresentation) = r.isSingleFile || r.segments != null
        val audio = dash.audioTracks.firstOrNull { usable(it) } ?: dash.audioTracks.firstOrNull()
        val videos = dash.videoTracks.map { v ->
            val reason = when {
                dash.isLive -> "Canlı (dinamik) DASH yayınları desteklenmiyor."
                !usable(v) -> "Bu DASH akışının segment listesi çözülemedi."
                audio != null && !usable(audio) -> "Bu DASH akışının ses segmentleri çözülemedi."
                else -> null
            }
            MediaCandidate(
                id = Ids.short(), url = v.url, title = title, protocol = StreamProtocol.Dash,
                videoCodec = v.codecs, audioCodec = audio?.codecs ?: "none", resolution = v.resolution,
                bandwidthBps = v.bandwidthBps, headers = c.headers, separateAudioUrl = audio?.url, masterUrl = c.url,
                durationSeconds = v.durationSeconds, prefetchedManifest = text,
                dashVideoRepId = v.id, dashAudioRepId = audio?.id,
                relevanceScore = Relevance.score(v.durationSeconds, v.bandwidthBps, c.url, v.resolution),
                sizeBytes = Relevance.estimatedSizeBytes(v.durationSeconds, v.bandwidthBps),
                unsupportedReason = reason, subtitles = (c.subtitles + dash.subtitles).distinctBy { it.url },
            )
        }
        val audioOnly = audio?.takeIf { usable(it) && !dash.isLive }?.let { a ->
            MediaCandidate(
                id = Ids.short(), url = a.url, title = title, protocol = StreamProtocol.Dash, videoCodec = "none",
                audioCodec = a.codecs, resolution = "Ses", bandwidthBps = a.bandwidthBps, headers = c.headers, masterUrl = c.url,
                durationSeconds = a.durationSeconds, prefetchedManifest = text, dashAudioRepId = a.id, audioOnly = true,
                relevanceScore = maxOf(40, (videos.maxOfOrNull { it.relevanceScore } ?: 50) - 1),
                sizeBytes = Relevance.estimatedSizeBytes(a.durationSeconds, a.bandwidthBps),
            )
        }
        return ResolveResult.Streams(videos + listOfNotNull(audioOnly), warnings)
    }

    private data class Quad(val a: MediaClassifier.Sniffed, val b: String, val c: Long?, val d: String)
}

/** Masaüstündeki `AddCandidateToTab` tekilleştirme ve birincil/diğer ayrımı (eşik 40). */
class CandidateBook {
    val primary = mutableListOf<MediaCandidate>()
    val other = mutableListOf<MediaCandidate>()

    /** true: liste değişti. Aynı URL'nin "yalnızca ses" hali ayrı aday sayılır. */
    fun add(c: MediaCandidate): Boolean {
        primary.firstOrNull { it.url == c.url && it.resolution == "HLS" && c.resolution != "HLS" && !c.audioOnly }?.let { primary.remove(it) }
        fun same(a: MediaCandidate) = a.audioOnly == c.audioOnly &&
            (a.url == c.url || (a.protocol == StreamProtocol.DirectFile && c.protocol == StreamProtocol.DirectFile && Urls.pathOnly(a.url) == Urls.pathOnly(c.url)))
        if (primary.any(::same) || other.any(::same)) return false
        if (c.relevanceScore >= 40) {
            primary += c
            primary.sortWith(compareBy<MediaCandidate> { it.audioOnly }.thenByDescending { it.relevanceScore }.thenByDescending { it.bandwidthBps ?: 0 })
        } else other += c
        return true
    }

    fun clear() { primary.clear(); other.clear() }

    /** F2/F4: bir sayfada yakalanan altyazıyı tüm adaylara iliştirir. */
    fun attachSubtitle(t: SubtitleTrack): Boolean {
        var changed = false
        for (list in listOf(primary, other)) for (i in list.indices) {
            if (list[i].subtitles.none { it.url == t.url }) { list[i] = list[i].copy(subtitles = list[i].subtitles + t); changed = true }
        }
        return changed
    }
}
