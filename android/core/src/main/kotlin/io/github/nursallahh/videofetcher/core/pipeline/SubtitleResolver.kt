package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import io.github.nursallahh.videofetcher.core.util.SubtitleFetcher
import io.github.nursallahh.videofetcher.core.util.SubtitleLang
import io.github.nursallahh.videofetcher.core.util.Subtitles
import java.io.File

/**
 * VLSub benzeri altyazı bulucu. İstenen dilde altyazıyı şu sırayla arar:
 * 1. Sitedeki altyazılar: önce dili o olarak işaretlenenler, sonra dili yazılmamış ("und") olanlar.
 *    Her aday indirilip metninden dil doğrulanır; küçük resim listeleri ve yanlış dildekiler elenir.
 * 2. İndirilen videonun içindeki altyazı izleri.
 * 3. İnternet (izin varsa): videonun adı/sezon/bölümü ve dosya karmasıyla OpenSubtitles + Podnapisi.
 */
class SubtitleResolver(
    private val fetcher: SubtitleFetcher,
    private val embedded: EmbeddedSubtitleReader?,
    private val online: OnlineSubtitles,
    private val guesser: io.github.nursallahh.videofetcher.core.util.SubtitleGuesser? = null,
) {
    enum class Source { Site, Embedded, Online }
    data class Found(val cues: List<Subtitles.Cue>, val lang: String, val source: Source, val label: String)

    fun resolve(c: MediaCandidate, file: File?, lang: String, allowOnline: Boolean): Found? {
        site(c, lang)?.let { return it }
        if (file != null) embedded(file, lang)?.let { return it }
        if (allowOnline) online(c.title, file, lang, c.durationSeconds)?.let { return it }
        return null
    }

    fun site(c: MediaCandidate, lang: String): Found? {
        val tracks = SubtitleLang.consolidate(c.subtitles.filter { it.format != "online" })
        val ordered = tracks.filter { it.language == lang } + tracks.filter { it.language == "und" }
        for (t in ordered.take(8)) {
            val text = runCatching { fetcher.fetchText(t, c.headers) }.getOrNull() ?: continue
            if (SubtitleLang.looksLikeThumbnails(text)) continue
            val cues = Subtitles.parse(text).takeIf { it.size >= 3 } ?: continue
            val detected = SubtitleLang.detect(cues.take(200).joinToString(" ") { it.text })
            val ok = if (t.language == lang) detected == null || detected == lang else detected == lang
            if (ok) return Found(cues, lang, Source.Site, "Sitenin altyazısı")
        }
        // Oynatıcı altyazıyı yüklemediyse (seçilince yükleniyor) akışın yanındaki yaygın yollar denenir.
        if (guesser != null && c.url.startsWith("http")) {
            val gs = guesser
            val g = runCatching { gs.find(c.url, c.headers, lang) }.getOrNull()
            if (g != null) {
                val cues = runCatching { Subtitles.parse(fetcher.fetchText(g, c.headers)) }.getOrNull()?.takeIf { it.size >= 3 }
                if (cues != null) return Found(cues, lang, Source.Site, "Sitenin altyazısı")
            }
        }
        return null
    }

    fun embedded(file: File, lang: String): Found? {
        val tracks = runCatching { embedded?.readTracks(file) }.getOrNull().orEmpty().filter { it.second.size >= 3 }
        val pick = tracks.firstOrNull { SubtitleLang.normalize(it.first) == lang }
            ?: tracks.firstOrNull { SubtitleLang.normalize(it.first) == "und" && SubtitleLang.detect(it.second.take(200).joinToString(" ") { c -> c.text }) == lang }
            ?: return null
        return Found(pick.second, lang, Source.Embedded, "Videonun içindeki altyazı")
    }

    fun online(title: String, file: File?, lang: String, durationSec: Double = 0.0): Found? {
        val hits = runCatching { online.search(title, lang, limit = 8, file = file) }.getOrNull().orEmpty()
        for (h in hits.take(5)) {
            val text = runCatching { online.download(h) }.getOrNull() ?: continue
            val cues = Subtitles.parse(text).takeIf { it.size >= 3 } ?: continue
            val detected = SubtitleLang.detect(cues.take(200).joinToString(" ") { it.text })
            if (detected != null && detected != lang) continue
            if (!fitsDuration(cues, durationSec)) continue // başka bölümün / yapımın altyazısı
            return Found(cues, lang, Source.Online, h.name)
        }
        return null
    }

    companion object {
        /**
         * Altyazı süresi videoyla uyumlu mu: video bitiminden 90 sn'den fazla sonra biten ya da videonun %55'inden
         * önce biten altyazı yanlış bölüm / yanlış yapımdır. Süre bilinmiyorsa (0) kabul edilir.
         */
        fun fitsDuration(cues: List<Subtitles.Cue>, durationSec: Double): Boolean {
            if (durationSec < 120 || cues.isEmpty()) return true
            val endSec = cues.maxOf { it.endMs } / 1000.0
            return endSec <= durationSec + 90 && endSec >= durationSec * 0.55
        }

        fun langName(lang: String): String = lang.split(',').map { it.trim() }.filter { it.isNotBlank() }.joinToString(" / ") { l ->
            when (l) { "tr" -> "Türkçe"; "en" -> "İngilizce"; else -> l.uppercase() }
        }
    }
}

/** Seçim ekranı için: sitede istenen dilde (ipucuna göre) altyazı var mı? Ağa çıkmaz. */
fun List<SubtitleTrack>.siteHasLanguage(lang: String) = SubtitleLang.consolidate(this).any { it.language == lang }
