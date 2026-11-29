package io.github.nursallahh.videofetcher.core.hls

import io.github.nursallahh.videofetcher.core.model.HlsPlaylist
import io.github.nursallahh.videofetcher.core.model.HlsSegment
import io.github.nursallahh.videofetcher.core.model.HlsSubtitleTrack
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.Urls

/**
 * `src/VideoFetcher.Core/Services/HlsManifestParser.cs` portu.
 * Eklenenler: #EXT-X-BYTERANGE (TB-14), MAP BYTERANGE, canlı yayın (ENDLIST yok) tespiti.
 * Davranış korundu: METHOD=NONE dışındaki her #EXT-X-KEY "şifreli" sayılır ve indirme engellenir.
 */
object HlsParser {
    private val bandwidthRe = Regex("""(?:^|[,:])BANDWIDTH=(\d+)""")
    private val resolutionRe = Regex("""RESOLUTION=(\d+x\d+)""")
    private val codecsRe = Regex("""CODECS="([^"]+)"""")
    private val keyMethodRe = Regex("""METHOD=([A-Z0-9\-]+)""")
    private val groupIdRe = Regex("""GROUP-ID=["']?([^"',\s]+)["']?""")
    private val uriRe = Regex("""URI=["']?([^"',\s]+)["']?""")
    private val audioGroupRe = Regex("""AUDIO=["']?([^"',\s]+)["']?""")
    private val languageRe = Regex("""LANGUAGE="([^"]+)"""")
    private val nameRe = Regex("""NAME="([^"]+)"""")
    private val mapByteRangeRe = Regex("""BYTERANGE="(\d+)(?:@(\d+))?"""")

    fun looksLikeHls(text: String?): Boolean = text?.trimStart('﻿', ' ', '\t', '\r', '\n')?.startsWith("#EXTM3U") == true

    fun parse(content: String, baseUrl: String, pageTitle: String, headers: Map<String, String>): HlsPlaylist {
        require(content.isNotBlank()) { "Boş manifest" }
        val lines = content.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) }

        var keyMethod: String? = null
        var isEncrypted = false
        for (line in lines.filter { it.startsWith("#EXT-X-KEY:", ignoreCase = true) || it.startsWith("#EXT-X-SESSION-KEY:", ignoreCase = true) }) {
            val m = keyMethodRe.find(line) ?: continue
            if (!m.groupValues[1].equals("NONE", ignoreCase = true)) {
                isEncrypted = true
                keyMethod = m.groupValues[1]
                break
            }
        }

        if (isMaster) return parseMaster(lines, baseUrl, pageTitle, headers, isEncrypted, keyMethod)

        val segments = mutableListOf<HlsSegment>()
        var nextDuration = 0.0
        var index = 0
        var pendingRange: Pair<Long, Long?>? = null
        val lastEndByUrl = mutableMapOf<String, Long>()
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val u = uriRe.find(line) ?: continue
                    val url = Urls.resolve(baseUrl, u.groupValues[1])
                    val br = mapByteRangeRe.find(line)?.let {
                        val len = it.groupValues[1].toLong()
                        val off = it.groupValues[2].takeIf { s -> s.isNotEmpty() }?.toLong() ?: 0L
                        off until off + len
                    }
                    segments += HlsSegment(index++, url, 0.0, br)
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    nextDuration = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    val spec = line.substringAfter(':').trim()
                    val len = spec.substringBefore('@').toLongOrNull()
                    val off = if (spec.contains('@')) spec.substringAfter('@').toLongOrNull() else null
                    if (len != null) pendingRange = len to off
                }
                line.startsWith("#") -> Unit
                else -> {
                    val url = Urls.resolve(baseUrl, line)
                    val range = pendingRange?.let { (len, off) ->
                        val start = off ?: lastEndByUrl[url] ?: 0L
                        lastEndByUrl[url] = start + len
                        start until start + len
                    }
                    segments += HlsSegment(index++, url, nextDuration, range)
                    nextDuration = 0.0
                    pendingRange = null
                }
            }
        }
        val isLive = lines.none { it.startsWith("#EXT-X-ENDLIST", ignoreCase = true) } &&
            lines.none { it.contains("PLAYLIST-TYPE:VOD", ignoreCase = true) }
        return HlsPlaylist(false, isEncrypted, keyMethod, emptyList(), segments, isLive = isLive)
    }

    private fun parseMaster(
        lines: List<String>, baseUrl: String, pageTitle: String, headers: Map<String, String>,
        isEncrypted: Boolean, keyMethod: String?,
    ): HlsPlaylist {
        val audioGroups = LinkedHashMap<String, String>()
        lines.filter { it.startsWith("#EXT-X-MEDIA:", true) && it.contains("TYPE=AUDIO", true) }
            .sortedWith(compareByDescending<String> { it.contains("DEFAULT=YES", true) }.thenByDescending { it.contains("AUTOSELECT=YES", true) })
            .forEach { line ->
                val g = groupIdRe.find(line)
                val u = uriRe.find(line)
                if (g != null && u != null && !audioGroups.containsKey(g.groupValues[1])) {
                    audioGroups[g.groupValues[1]] = Urls.resolve(baseUrl, u.groupValues[1])
                }
            }

        val subs = lines.filter { it.startsWith("#EXT-X-MEDIA:", true) && it.contains("TYPE=SUBTITLES", true) }.mapNotNull { line ->
            val u = uriRe.find(line) ?: return@mapNotNull null
            val lang = languageRe.find(line)?.groupValues?.get(1) ?: "tr"
            val name = nameRe.find(line)?.groupValues?.get(1) ?: "HLS Altyazı ($lang)"
            HlsSubtitleTrack(lang, name, Urls.resolve(baseUrl, u.groupValues[1]))
        }

        val variants = mutableListOf<MediaCandidate>()
        for (i in 0 until lines.size - 1) {
            val info = lines[i]
            if (!info.startsWith("#EXT-X-STREAM-INF:", true)) continue
            val streamLine = lines[i + 1]
            if (streamLine.startsWith("#")) continue
            val audioAttr = audioGroupRe.find(info)?.groupValues?.get(1)
            val sepAudio = audioAttr?.let { audioGroups[it] } ?: audioGroups.values.firstOrNull()
            val (v, a) = splitCodecs(codecsRe.find(info)?.groupValues?.get(1) ?: "avc1,mp4a")
            variants += MediaCandidate(
                id = Ids.short(),
                url = Urls.resolve(baseUrl, streamLine),
                title = pageTitle,
                protocol = StreamProtocol.Hls,
                videoCodec = v,
                audioCodec = a,
                resolution = resolutionRe.find(info)?.groupValues?.get(1) ?: "Auto",
                bandwidthBps = bandwidthRe.find(info)?.groupValues?.get(1)?.toLongOrNull(),
                headers = headers,
                separateAudioUrl = sepAudio,
            )
        }
        return HlsPlaylist(
            isMaster = true, isEncrypted = isEncrypted, keyMethod = keyMethod,
            variants = variants.sortedByDescending { it.bandwidthBps ?: 0 },
            segments = emptyList(), subtitles = subs,
        )
    }

    internal fun splitCodecs(raw: String): Pair<String, String> {
        val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val v = parts.firstOrNull { p -> listOf("avc", "hev", "hvc", "vp09", "av01").any { p.startsWith(it) } } ?: "h264"
        val a = parts.firstOrNull { p -> listOf("mp4a", "opus", "ac-3", "ec-3").any { p.startsWith(it) } } ?: "aac"
        return v to a
    }
}
