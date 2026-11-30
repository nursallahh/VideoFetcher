package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.SubtitleTrack

/**
 * Altyazı dili ve "gerçekten altyazı mı" kararları.
 * Siteler dili çoğu zaman yazmaz ("und"); bu yüzden dil önce etiket/adres ipucundan, sonra metnin kendisinden çıkarılır.
 * Önizleme küçük resimlerinin .vtt listesi (storyboard) ve HLS altyazısının tek tek segmentleri altyazı sayılmaz.
 */
object SubtitleLang {
    /** "tur", "Türkçe", "turkish" → "tr"; "eng", "English", "ingilizce" → "en"; bilinmiyorsa "und". */
    fun normalize(raw: String?): String {
        val s = raw?.trim()?.lowercase().orEmpty().replace('ı', 'i').replace('ç', 'c').replace('ü', 'u').replace('ş', 's').replace('ö', 'o').replace('ğ', 'g')
        if (s.isBlank()) return "und"
        val head = s.substringBefore('-').substringBefore('_')
        return when {
            head in setOf("tr", "tur", "turkish", "turkce", "turk") || s.startsWith("turk") -> "tr"
            head in setOf("en", "eng", "english", "ingilizce") || s.startsWith("english") || s.startsWith("ingiliz") -> "en"
            head in setOf("und", "unknown", "undefined", "mul", "zxx", "altyazi", "subtitle", "subtitles", "default") -> "und"
            head.length == 2 && head.all { it in 'a'..'z' } -> head
            head.length == 3 && head.all { it in 'a'..'z' } -> iso3to2[head] ?: "und"
            else -> "und"
        }
    }

    private val iso3to2 = mapOf("ger" to "de", "deu" to "de", "fre" to "fr", "fra" to "fr", "spa" to "es", "ara" to "ar", "rus" to "ru", "ita" to "it", "por" to "pt", "jpn" to "ja", "kor" to "ko", "chi" to "zh", "zho" to "zh")

    fun iso3(lang: String): String = when (lang) { "tr" -> "tur"; "en" -> "eng"; "und" -> "und"; else -> iso3to2.entries.firstOrNull { it.value == lang }?.key ?: "und" }

    private val hintRe = Regex("""(?i)(?:^|[^a-z])(tr|tur|turkish|turkce|türkçe|en|eng|english|ingilizce)(?:[^a-z]|$)""")

    /** Etiket ve adresten dil ipucu ("…/subs/tr/…", "Türkçe", "eng.vtt"). */
    fun fromHints(t: SubtitleTrack): String {
        normalize(t.language).takeIf { it != "und" }?.let { return it }
        normalize(t.name).takeIf { it != "und" }?.let { return it }
        hintRe.find(t.name)?.let { return normalize(it.groupValues[1]) }
        if (!t.url.startsWith("data:")) hintRe.find(Urls.pathOnly(t.url))?.let { return normalize(it.groupValues[1]) }
        return "und"
    }

    private val trWords = setOf("ve", "bir", "bu", "ne", "için", "değil", "ben", "sen", "çok", "mi", "mı", "da", "de", "ama", "şey", "var", "yok", "evet", "hayır", "neden", "nasıl", "gibi", "olarak", "bana", "seni", "beni", "onu", "şimdi", "tamam")
    private val enWords = setOf("the", "you", "and", "is", "to", "what", "that", "it", "of", "i'm", "don't", "are", "this", "have", "not", "we", "your", "for", "with", "was", "just", "know", "yeah", "okay", "right", "me")

    /** Metnin dili: "tr", "en" ya da emin değilse null. */
    fun detect(text: String): String? {
        val words = text.lowercase().split(Regex("""[^\p{L}']+""")).filter { it.isNotBlank() }
        if (words.size < 8) return null
        val tr = words.count { it in trWords } + text.count { it in "ğşıĞŞİ" } / 2
        val en = words.count { it in enWords }
        return when {
            tr >= 4 && tr > en * 1.5 -> "tr"
            en >= 4 && en > tr * 1.5 -> "en"
            else -> null
        }
    }

    /** Önizleme küçük resim listesi (storyboard VTT): satırlar resim adresi ve `#xywh=` içerir. */
    fun looksLikeThumbnails(text: String): Boolean {
        val head = text.take(4000).lowercase()
        return "#xywh=" in head || Regex("""\.(jpe?g|png|webp)(\?|#|\s|$)""").findAll(head).count() >= 3
    }

    private val thumbUrlRe = Regex("""(?i)(thumb|sprite|storyboard|preview|seek|trickplay|poster)""")

    /** Adresten belli olan küçük resim listesi. */
    fun isThumbnailUrl(url: String) = !url.startsWith("data:") && thumbUrlRe.containsMatchIn(Urls.pathOnly(url))

    /** "…/sub_tr_00012.vtt" → "…/sub_tr_#.vtt": aynı altyazı akışının segmentleri tek grupta toplanır. */
    fun segmentKey(url: String): String = if (url.startsWith("data:")) url.hashCode().toString() else Urls.pathOnly(url).replace(Regex("""\d+(?=[^/\d]*$)"""), "#")

    /**
     * Sayfada yakalanan altyazıları sadeleştirir: küçük resim listeleri ve HLS altyazı segmentleri (aynı adın
     * yalnızca sayısı değişen 3+ kopyası) atılır, adresi aynı olanlar birleşir, dil ipucu doldurulur.
     */
    fun consolidate(tracks: List<SubtitleTrack>): List<SubtitleTrack> {
        val unique = tracks.distinctBy { it.url }.filterNot { it.format != "online" && it.format != "hls" && isThumbnailUrl(it.url) }
        val groups = unique.filter { it.format == "vtt" || it.format == "srt" }.groupBy { segmentKey(it.url) }
        val segments = groups.filterValues { it.size >= 3 }.values.flatten().map { it.url }.toSet()
        return unique.filter { it.url !in segments }.map { t -> t.copy(language = fromHints(t)) }
    }
}
