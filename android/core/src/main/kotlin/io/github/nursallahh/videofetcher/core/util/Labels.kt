package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import java.util.Locale

/**
 * Kullanıcıya gösterilen kısa adlar. 0.2'deki "Otomatik (DIRECTFILE)", "Alaka %55", "Altyazı (und) (und)"
 * gibi teknik etiketlerin yerini alır.
 */
object Labels {
    private val TR = Locale.forLanguageTag("tr-TR")

    /** "1080p", "720p", "4K", "Ses"; çözünürlük bilinmiyorsa null. */
    fun height(c: MediaCandidate): Int? {
        if (c.audioOnly) return null
        val q = Relevance.qualityLabel(c.resolution, c.url, c.protocol.name)
        return Regex("""(\d{3,4})p""").find(q)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun quality(c: MediaCandidate): String = when {
        c.audioOnly -> "Ses"
        else -> when (val h = height(c)) {
            null -> "Video"
            2160 -> "4K"
            1440 -> "2K"
            else -> "${h}p"
        }
    }

    /**
     * Bir listedeki adaylar için kısa ad. Çözünürlüğü bilinmeyen birden fazla aday varsa boyuta göre
     * "Yüksek / Orta / Düşük" (4+ ise "Seçenek n") verilir; böylece listede üç kez "Video" görünmez.
     */
    fun qualities(list: List<MediaCandidate>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val unknown = list.filter { !it.audioOnly && height(it) == null }.sortedByDescending { it.sizeBytes ?: it.bandwidthBps ?: 0L }
        val names = when (unknown.size) {
            0, 1 -> listOf("Video")
            2 -> listOf("Yüksek", "Düşük")
            3 -> listOf("Yüksek", "Orta", "Düşük")
            else -> unknown.indices.map { "Seçenek ${it + 1}" }
        }
        unknown.forEachIndexed { i, c -> out[c.id] = names[i] }
        list.forEach { c -> if (c.id !in out) out[c.id] = quality(c) }
        return out
    }

    /** Çıktı biçimi: "MP4", "WEBM", "HLS → MP4", "M4A". */
    fun format(c: MediaCandidate): String = when {
        c.audioOnly -> "M4A"
        c.protocol == StreamProtocol.Hls -> "HLS → MP4"
        c.protocol == StreamProtocol.Dash -> "DASH → MP4"
        else -> Regex("""\.(mp4|m4v|webm|mkv|mov|3gp)$""", RegexOption.IGNORE_CASE).find(Urls.pathOnly(c.url))
            ?.groupValues?.get(1)?.uppercase() ?: "MP4"
    }

    /** "Türkçe", "English"; dil kodu yoksa ya da "und" ise adı, o da yoksa "Altyazı n". */
    fun subtitle(t: SubtitleTrack, index: Int): String {
        val code = t.language.trim().lowercase()
        val lang = if (code.isBlank() || code == "und" || code == "unknown") null
            else Locale.forLanguageTag(code).getDisplayLanguage(TR).takeIf { it.isNotBlank() && !it.equals(code, true) }
                ?.replaceFirstChar { it.titlecase(TR) }
        val name = t.name.trim().takeIf { it.isNotBlank() && !it.equals(code, true) && !it.equals("und", true) && !it.equals(lang, true) }
        return when {
            lang != null && name != null -> "$lang · $name"
            lang != null -> lang
            name != null -> name
            else -> "Altyazı ${index + 1}"
        }
    }
}
