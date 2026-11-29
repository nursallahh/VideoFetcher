package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.dash.DashParser
import io.github.nursallahh.videofetcher.core.download.RangeDownloader
import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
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
            return ResolveResult.Streams(parsed.variants.map { v ->
                v.copy(
                    title = title, durationSeconds = duration, masterUrl = c.url,
                    relevanceScore = Relevance.score(duration, v.bandwidthBps, v.url, v.resolution),
                    sizeBytes = Relevance.estimatedSizeBytes(duration, v.bandwidthBps),
                )
            })
        }
        val warnings = if (parsed.isLive) listOf("Canlı yayın: yalnızca şu an listede bulunan bölüm indirilir.") else emptyList()
        val d = parsed.totalDurationSeconds
        return ResolveResult.Streams(listOf(c.copy(
            title = title, durationSeconds = d, resolution = c.resolution.ifBlank { "HLS" }, prefetchedManifest = text,
            relevanceScore = Relevance.score(d, c.bandwidthBps, c.url, c.resolution),
            sizeBytes = Relevance.estimatedSizeBytes(d, c.bandwidthBps),
        )), warnings)
    }

    private fun resolveDash(c: MediaCandidate, title: String): ResolveResult {
        val text = c.prefetchedManifest?.takeIf { it.contains("<MPD", true) } ?: http.fetchText(c.url, c.headers)
        val dash = try { DashParser.parse(text, c.url) } catch (e: Exception) {
            throw DownloadException(ErrorKind.Unsupported, "DASH (.mpd) listesi okunamadı.", e)
        }
        if (dash.isDrmProtected) return ResolveResult.Protected(dash.drmScheme ?: "DASH-EME")
        val audio = dash.audioTracks.firstOrNull { it.isSingleFile } ?: dash.audioTracks.firstOrNull()
        return ResolveResult.Streams(dash.videoTracks.map { v ->
            val reason = when {
                !v.isSingleFile -> "Bu DASH akışı segmentli (SegmentTemplate). Android sürümü şimdilik yalnızca tek dosyalı DASH akışlarını indirebiliyor."
                audio != null && !audio.isSingleFile -> "Bu DASH akışının sesi segmentli; şimdilik desteklenmiyor."
                else -> null
            }
            MediaCandidate(
                id = Ids.short(), url = v.url, title = title, protocol = StreamProtocol.Dash,
                videoCodec = v.codecs, audioCodec = audio?.codecs ?: "none", resolution = v.resolution,
                bandwidthBps = v.bandwidthBps, headers = c.headers, separateAudioUrl = audio?.url, masterUrl = c.url,
                relevanceScore = Relevance.score(0.0, v.bandwidthBps, c.url, v.resolution),
                unsupportedReason = reason,
            )
        })
    }

    private data class Quad(val a: MediaClassifier.Sniffed, val b: String, val c: Long?, val d: String)
}

/** Masaüstündeki `AddCandidateToTab` tekilleştirme ve birincil/diğer ayrımı (eşik 40). */
class CandidateBook {
    val primary = mutableListOf<MediaCandidate>()
    val other = mutableListOf<MediaCandidate>()

    /** true: liste değişti. */
    fun add(c: MediaCandidate): Boolean {
        primary.firstOrNull { it.url == c.url && it.resolution == "HLS" && c.resolution != "HLS" }?.let { primary.remove(it) }
        val dup = primary.any { it.url == c.url || (it.protocol == StreamProtocol.DirectFile && c.protocol == StreamProtocol.DirectFile && Urls.pathOnly(it.url) == Urls.pathOnly(c.url)) } ||
            other.any { it.url == c.url }
        if (dup) return false
        if (c.relevanceScore >= 40) {
            primary += c
            primary.sortWith(compareByDescending<MediaCandidate> { it.relevanceScore }.thenByDescending { it.bandwidthBps ?: 0 })
        } else other += c
        return true
    }

    fun clear() { primary.clear(); other.clear() }
}
