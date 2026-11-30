package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** F1: paylaşılan metinden (ör. "Şuna bak: https://… #etiket") ilk http(s) bağlantısını ayıklar. */
object LinkExtractor {
    private val urlRe = Regex("""https?://[^\s<>"'`]+""", RegexOption.IGNORE_CASE)

    fun firstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = urlRe.find(text) ?: return MediaClassifier.normalizeUserInput(text.trim().takeIf { !it.contains(' ') } ?: return null)
        // Cümle sonu noktalamasını ve eşleşmeyen kapanış parantezini at.
        var u = m.value.trimEnd('.', ',', ';', ':', '!', '?', '»', '”', '’')
        if (u.endsWith(')') && u.count { it == '(' } < u.count { it == ')' }) u = u.dropLast(1)
        return u.takeIf { Urls.hostOf(it) != null }
    }
}

/**
 * F8: dosya adı şablonu. Desteklenen alanlar (Türkçe ya da İngilizce):
 * {başlık}/{title}, {kalite}/{quality}, {tarih}/{date} (yyyy-MM-dd), {saat}/{time} (HHmmss), {site}/{host}.
 * Sonuç [FileNames.sanitize]'dan geçer; boş kalırsa "video" olur.
 */
object FileNameTemplate {
    /** "Breaking Bad - S02E07 - Negro y Azul [1080p]". Aynı ad varsa sistem "(1)" ekler; tarih/saat gerekmez. */
    const val DEFAULT = "{başlık} [{kalite}]"
    /** 0.4 ve öncesinin varsayılanı: kayıtlı ayarda bu varsa yenisine geçilir. */
    const val LEGACY_DEFAULT = "{başlık}_{kalite}_{tarih}_{saat}"

    fun render(template: String, title: String, quality: String, host: String?, now: LocalDateTime = LocalDateTime.now()): String {
        val vars = mapOf(
            "başlık" to title, "baslik" to title, "title" to title,
            "kalite" to quality, "quality" to quality,
            "tarih" to now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)), "date" to now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)),
            "saat" to now.format(DateTimeFormatter.ofPattern("HHmmss", Locale.ROOT)), "time" to now.format(DateTimeFormatter.ofPattern("HHmmss", Locale.ROOT)),
            "site" to (host ?: ""), "host" to (host ?: ""),
        )
        val raw = Regex("""\{([^{}]+)\}""").replace(template.ifBlank { DEFAULT }) { m -> vars[m.groupValues[1].lowercase(Locale.forLanguageTag("tr"))] ?: m.value }
        // Boş alanların bıraktığı "__" ve fazla boşlukları sadeleştir; " - " gibi bilinçli ayraçlara dokunma.
        val cleaned = raw.replace("[]", "").replace(Regex("_{2,}"), "_").replace(Regex("[ \t]{2,}"), " ").trim('_', '-', ' ')
        return FileNames.sanitize(cleaned)
    }

    /** Kalite etiketi: "1920x1080" → "1080p", ses → "Ses". */
    fun qualityTag(c: MediaCandidate): String = when {
        c.audioOnly -> "Ses"
        else -> Regex("""\d+x(\d+)""").find(c.resolution)?.let { "${it.groupValues[1]}p" } ?: c.resolution.ifBlank { "Video" }
    }
}

/** F7: kalite ön ayarı; mobil veride ayrı tercih tutulabilir. */
enum class QualityPreset(val label: String, val maxHeight: Int?) {
    Ask("Her seferinde sor", null), Best("En yüksek", null), P1080("1080p", 1080), P720("720p", 720), P480("480p", 480), AudioOnly("Yalnızca ses", null);

    companion object {
        fun height(c: MediaCandidate): Int? = Regex("""\d+x(\d+)""").find(c.resolution)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""(\d{3,4})p""").find(c.resolution)?.groupValues?.get(1)?.toIntOrNull()

        /**
         * Önerilen adayı seçer: indirilebilir (unsupportedReason=null) adaylar arasından ön ayarın tavanını aşmayan
         * en yüksek kalite; tavanın altında yoksa en düşük kalite. [Ask] null döndürür (kullanıcı seçer).
         */
        fun pick(candidates: List<MediaCandidate>, preset: QualityPreset): MediaCandidate? {
            val ok = candidates.filter { it.unsupportedReason == null }
            if (preset == Ask || ok.isEmpty()) return null
            if (preset == AudioOnly) return ok.firstOrNull { it.audioOnly }
            val videos = ok.filter { !it.audioOnly }.sortedWith(compareByDescending<MediaCandidate> { height(it) ?: 0 }.thenByDescending { it.bandwidthBps ?: 0 })
            if (videos.isEmpty()) return null
            val cap = preset.maxHeight ?: return videos.first()
            return videos.firstOrNull { (height(it) ?: 0) in 1..cap } ?: videos.last()
        }
    }
}

/**
 * Bağımlılıksız, küçük JSON kodlayıcı/çözücü (kalıcı sıra, ayarlar, tarayıcı durumu için).
 * Desteklenen değerler: null, Boolean, Number, String, List, Map<String, *>.
 */
object Json {
    fun encode(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v.toString())
            is Number -> { val d = v.toDouble(); sb.append(if (d.isFinite()) d.toString() else "null") }
            is String -> quote(sb, v)
            is Map<*, *> -> { sb.append('{'); var first = true; for ((k, x) in v) { if (!first) sb.append(','); first = false; quote(sb, k.toString()); sb.append(':'); write(sb, x) }; sb.append('}') }
            is Iterable<*> -> { sb.append('['); var first = true; for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }; sb.append(']') }
            is Enum<*> -> quote(sb, v.name)
            else -> quote(sb, v.toString())
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) when (ch) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (ch < ' ') sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else sb.append(ch)
        }
        sb.append('"')
    }

    fun decode(s: String): Any? = Parser(s).run { val v = value(); ws(); require(i == s.length) { "JSON sonunda fazladan veri" }; v }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            require(i < s.length) { "Beklenmeyen JSON sonu" }
            return when (val c = s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else error("Geçersiz JSON karakteri '$c' @$i")
            }
        }
        fun lit(w: String, v: Any?): Any? { require(s.startsWith(w, i)) { "Geçersiz JSON" }; i += w.length; return v }
        fun num(): Any {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(st, i)
            return t.toLongOrNull() ?: t.toDouble()
        }
        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                require(i < s.length) { "Kapanmamış JSON dizgesi" }
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                        'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun arr(): List<Any?> {
            i++; val out = mutableListOf<Any?>(); ws()
            if (s[i] == ']') { i++; return out }
            while (true) { out += value(); ws(); when (s[i++]) { ',' -> continue; ']' -> return out; else -> error("JSON dizisi bozuk") } }
        }
        fun obj(): Map<String, Any?> {
            i++; val out = LinkedHashMap<String, Any?>(); ws()
            if (s[i] == '}') { i++; return out }
            while (true) {
                ws(); val k = str(); ws(); require(s[i++] == ':') { "JSON nesnesi bozuk" }
                out[k] = value(); ws()
                when (s[i++]) { ',' -> continue; '}' -> return out; else -> error("JSON nesnesi bozuk") }
            }
        }
    }
}

/** F9: "83", "1:23", "01:02:03", "1:23.5" → saniye. Geçersizse null. */
object Clock {
    fun parse(s: String?): Double? {
        val t = s?.trim()?.replace(',', '.') ?: return null
        if (t.isEmpty()) return null
        val parts = t.split(':')
        if (parts.size > 3 || parts.any { it.isEmpty() }) return null
        val nums = parts.map { it.toDoubleOrNull() ?: return null }
        if (nums.any { it < 0 } || nums.dropLast(1).any { it % 1.0 != 0.0 }) return null
        if (parts.size > 1 && nums.drop(1).any { it >= 60 }) return null
        return nums.fold(0.0) { acc, v -> acc * 60 + v }
    }

    fun format(seconds: Double): String = Format.duration(seconds).ifBlank { "00:00" }
}
