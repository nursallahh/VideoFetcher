package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.hls.HlsParser
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import java.io.File
import java.util.Locale

/**
 * F4: site içi altyazıyı (.vtt, .srt ya da WebVTT segmentli HLS listesi) indirip SRT olarak kaydeder.
 * Masaüstündeki `<track>`/WEBVTT yakalama + `DownloadToSrtAsync` karşılığı. MediaMuxer altyazı izi
 * yazamadığı için Android'de altyazı videonun yanına aynı adla ayrı dosya olarak konur.
 */
class SubtitleFetcher(private val http: HttpFetcher) {
    /** Ham metin (dil tespiti ve küçük resim listesi ayıklaması için). */
    fun fetchText(track: SubtitleTrack, headers: Map<String, String>): String = if (track.url.startsWith("data:")) dataText(track.url) else when (track.format.lowercase(Locale.ROOT)) {
        "hls" -> fetchHlsSubtitle(track.url, headers)
        "online" -> OnlineSubtitles(http).download(track)
        else -> http.fetchText(track.url, headers, maxBytes = 4 * 1024 * 1024)
    }

    fun downloadAsSrt(track: SubtitleTrack, headers: Map<String, String>, out: File, trim: TimeRange? = null) {
        val text = fetchText(track, headers)
        var cues = Subtitles.parse(text)
        if (cues.isEmpty()) throw DownloadException(ErrorKind.Unsupported, "Altyazı dosyasında okunabilir satır bulunamadı.")
        if (trim != null) cues = Subtitles.shift(cues, trim)
        out.writeText(Subtitles.toSrt(cues), Charsets.UTF_8)
    }

    /** "data:text/vtt;base64,…" (sayfanın kendi ürettiği altyazı) ya da düz metin data: adresi. */
    private fun dataText(url: String): String {
        val meta = url.substringAfter("data:").substringBefore(',')
        val body = url.substringAfter(',')
        return if (meta.endsWith(";base64")) String(java.util.Base64.getDecoder().decode(body), Charsets.UTF_8)
        else java.net.URLDecoder.decode(body, "UTF-8")
    }

    private fun fetchHlsSubtitle(url: String, headers: Map<String, String>): String {
        val list = HlsParser.parse(http.fetchText(url, headers), url, "", headers)
        val mediaList = if (list.isMaster) error("Altyazı listesi beklenirken ana liste geldi") else list
        if (mediaList.isEncrypted) throw DownloadException(ErrorKind.Drm, "Altyazı akışı şifreli.")
        if (mediaList.segments.size > 5000) error("Çok fazla altyazı segmenti")
        return mediaList.segments.joinToString("\n\n") { http.fetchText(it.url, headers, maxBytes = 1024 * 1024) }
    }
}

/** WebVTT/SRT ayrıştırma ve SRT üretimi (bağımlılıksız). */
object Subtitles {
    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    private val timeRe = Regex("""((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val mpegTsMapRe = Regex("""X-TIMESTAMP-MAP=.*?MPEGTS:(\d+).*?LOCAL:((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")

    fun parseTime(s: String): Long {
        val parts = s.replace(',', '.').split(':')
        val (h, m, sec) = when (parts.size) { 3 -> Triple(parts[0], parts[1], parts[2]); else -> Triple("0", parts[0], parts[1]) }
        val secParts = sec.split('.')
        val ms = secParts.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLong() ?: 0L
        return h.toLong() * 3_600_000 + m.toLong() * 60_000 + secParts[0].toLong() * 1000 + ms
    }

    /**
     * Birden çok WebVTT parçası (HLS segmentleri) birleştirilmiş olabilir: her `WEBVTT` başlığındaki
     * X-TIMESTAMP-MAP (MPEGTS 90 kHz) ofseti yalnızca o parçanın işaretlerine uygulanır. Tekrarlanan işaretler atılır.
     */
    fun parse(text: String): List<Cue> {
        val out = LinkedHashSet<Cue>()
        val blocks = text.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n\\s*\n"))
        var offsetMs = 0L
        var firstMpegTs: Long? = null
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines[0].startsWith("WEBVTT")) {
                offsetMs = 0
                lines.firstNotNullOfOrNull { mpegTsMapRe.find(it) }?.let { m ->
                    val mpegTs = m.groupValues[1].toLong()
                    val base = firstMpegTs ?: mpegTs.also { firstMpegTs = it }
                    offsetMs = (mpegTs - base) / 90 - parseTime(m.groupValues[2])
                }
                // Başlıktan sonra aynı blokta işaret olabilir
                val idx = lines.indexOfFirst { timeRe.containsMatchIn(it) }
                if (idx < 0) continue
                addCue(out, lines.drop(idx), offsetMs)
                continue
            }
            if (lines[0].startsWith("NOTE") || lines[0].startsWith("STYLE") || lines[0].startsWith("REGION")) continue
            val idx = lines.indexOfFirst { timeRe.containsMatchIn(it) }
            if (idx < 0) continue
            addCue(out, lines.drop(idx), offsetMs)
        }
        return out.sortedBy { it.startMs }
    }

    private fun addCue(out: MutableSet<Cue>, lines: List<String>, offsetMs: Long) {
        val m = timeRe.find(lines[0]) ?: return
        val body = lines.drop(1).joinToString("\n") { stripTags(it) }.trim()
        if (body.isEmpty()) return
        val s = parseTime(m.groupValues[1]) + offsetMs
        val e = parseTime(m.groupValues[2]) + offsetMs
        if (e > s && s >= 0) out += Cue(s, e, body)
    }

    private fun stripTags(s: String): String = s.replace(Regex("""</?(?:c|v|lang|ruby|rt)(?:[.\s][^>]*)?>"""), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")

    /** Kırpılmış videoya göre işaretleri kaydırır ve aralık dışındakileri atar. */
    fun shift(cues: List<Cue>, trim: TimeRange): List<Cue> {
        val start = (trim.startSeconds * 1000).toLong()
        val end = trim.endSeconds?.let { (it * 1000).toLong() } ?: Long.MAX_VALUE
        return cues.filter { it.endMs > start && it.startMs < end }
            .map { Cue((it.startMs - start).coerceAtLeast(0), minOf(it.endMs, end) - start, it.text) }
    }

    /** Altyazı zamanlamasını [deltaMs] kadar kaydırır (+ geç, − erken); sıfırın altına düşen satırlar atılır. */
    fun offset(cues: List<Cue>, deltaMs: Long): List<Cue> = if (deltaMs == 0L) cues else
        cues.mapNotNull { c -> val e = c.endMs + deltaMs; if (e <= 0) null else Cue((c.startMs + deltaMs).coerceAtLeast(0), e, c.text) }

    /** [ms] anında görünen satır(lar). */
    fun at(cues: List<Cue>, ms: Long): String? = cues.filter { ms >= it.startMs && ms < it.endMs }.takeIf { it.isNotEmpty() }
        ?.joinToString("\n") { it.text.replace(Regex("<[^>]+>"), "") }

    /** WebVTT (TV'ye yansıtırken Chromecast'in istediği biçim). */
    fun toVtt(cues: List<Cue>): String = buildString {
        append("WEBVTT\n\n")
        cues.forEach { c -> append(fmt(c.startMs).replace(',', '.')).append(" --> ").append(fmt(c.endMs).replace(',', '.')).append('\n').append(c.text).append("\n\n") }
    }

    fun toSrt(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { i, c ->
            append(i + 1).append('\n')
            append(fmt(c.startMs)).append(" --> ").append(fmt(c.endMs)).append('\n')
            append(c.text).append("\n\n")
        }
    }

    private fun fmt(ms: Long): String = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000)
}
