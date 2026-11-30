package io.github.nursallahh.videofetcher.core.util

import java.net.URI
import java.text.Normalizer
import java.util.UUID

object Ids {
    fun short(): String = UUID.randomUUID().toString().replace("-", "").take(8)
}

object Urls {
    /** `new Uri(baseUri, relative)` karşılığı. Mutlak URL'ler olduğu gibi döner. */
    fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(URI(ref.replace(" ", "%20"))).toString()
    } catch (_: Exception) {
        ref
    }

    /**
     * Log ve kullanıcı metinleri için: sorgu dizesini ve parçayı atar, yolu kısaltır.
     * Masaüstündeki TB-10 (teknik günlükte token sızıntısı) düzeltmesi.
     */
    fun redact(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return try {
            val u = URI(url)
            val host = u.host ?: return "[url]"
            val path = (u.rawPath ?: "").let { if (it.length > 48) "…" + it.takeLast(40) else it }
            val q = if (u.rawQuery != null) "?…" else ""
            "${u.scheme}://$host$path$q"
        } catch (_: Exception) {
            "[url]"
        }
    }

    fun pathOnly(url: String): String = url.substringBefore('#').substringBefore('?')

    fun hostOf(url: String): String? = try { URI(url).host } catch (_: Exception) { null }
}

object FileNames {
    private val invalid = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
    private val reservedWindows = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

    /**
     * Geçersiz karakterleri `_` yapar; Türkçe karakterleri korur (NFC'ye normalize eder),
     * baştaki/sondaki nokta ve boşlukları atar, UTF-8 olarak 120 baytla sınırlar.
     */
    fun sanitize(raw: String, fallback: String = "video"): String {
        var s = Normalizer.normalize(raw, Normalizer.Form.NFC)
        s = invalid.replace(s, "_")
        s = Regex("""\s+""").replace(s, " ").trim().trim('.', ' ')
        s = Regex("_{2,}").replace(s, "_")
        if (s.isBlank() || s.uppercase() in reservedWindows) s = fallback
        while (s.toByteArray(Charsets.UTF_8).size > 120) s = s.dropLast(1)
        return s.trimEnd('.', ' ')
    }

    /** Masaüstündeki `{başlık}_{çözünürlük}_{HHmmss}.mp4` kalıbı. Çakışma kontrolü kayıt katmanında. */
    fun buildOutputName(title: String, resolutionTag: String, timeTag: String, extension: String): String {
        val base = sanitize(title)
        // Masaüstü "1280x720" → "1280p720" üretiyordu; Android'de yükseklik etiketi kullanılır ("720p").
        val h = Regex("""\d+x(\d+)""").find(resolutionTag)?.groupValues?.get(1)
        val res = if (h != null) "${h}p" else sanitize(resolutionTag, "Video")
        return "${base}_${res}_$timeTag.${extension.trimStart('.')}"
    }

    /** "ad.mp4" → "ad (2).mp4" … ; [exists] true döndükçe sayaç artar. */
    fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (exists("$stem ($i)$ext")) i++
        return "$stem ($i)$ext"
    }
}

/** `MainWindow.xaml.cs` içindeki FormatDisplayTitle / FormatQualityLabel / CalculateRelevance portları. */
object Relevance {
    private val adPatterns = listOf("/ads/", "/ad/", "doubleclick", "googlesyndication", "preroll", "vast", "trailer", "teaser", "preview", "/promo/")

    fun score(durationSeconds: Double, bandwidthBps: Long?, url: String, resolution: String = "", isAdaptive: Boolean = true): Int {
        var score = 45
        score += when {
            durationSeconds >= 1800 -> 35
            durationSeconds >= 600 -> 25
            durationSeconds >= 120 -> 10
            durationSeconds > 0 -> -35
            else -> 0
        }
        score += when {
            "2160" in resolution || "1080" in resolution -> 15
            "720" in resolution -> 10
            "360" in resolution || "240" in resolution -> -10
            else -> 0
        }
        if ((bandwidthBps ?: 0) >= 2_000_000) score += 10
        if (isAdaptive) score += 5
        if (adPatterns.any { url.contains(it, ignoreCase = true) }) score -= 45
        return score.coerceIn(0, 100)
    }

    fun displayTitle(raw: String): String {
        var s = raw.split('|')[0].trim()
        s = Regex("""(?i)(\d+)\.\s*sezon\s*(\d+)\.\s*b[oö]l[uü]m""").replace(s) {
            "S%02dE%02d".format(it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
        s = Regex("""(?i)(?<![\p{L}\p{N}])([iİ]zle|türkçe|altyazılı|dublaj|full|hd)(?![\p{L}\p{N}])""").replace(s, " ")
        s = Regex("""\s+""").replace(s, " ").trim()
        return s.ifBlank { "Video" }
    }

    private val urlResRe = Regex("""(?i)(?:^|[/_.-])(2160|1440|1080|720|480|360|240)p?(?:[/_.-]|$)""")

    fun qualityLabel(resolution: String, url: String, protocolName: String): String {
        var res = resolution
        val generic = res in setOf("HLS", "DASH", "MP4", "Auto", "")
        if (generic) urlResRe.find(Urls.pathOnly(url))?.let { res = it.groupValues[1] + "p" }
        val heightMatch = Regex("""\d+x(\d+)""").find(res)
        val height = heightMatch?.groupValues?.get(1)
        return when {
            "2160" in (height ?: res) -> "4K (2160p)"
            "1440" in (height ?: res) -> "2K (1440p)"
            "1080" in (height ?: res) -> "1080p Full HD"
            "720" in (height ?: res) -> "720p HD"
            "480" in (height ?: res) -> "480p"
            "360" in (height ?: res) -> "360p"
            "240" in (height ?: res) -> "240p"
            height != null -> "${height}p"
            res in setOf("HLS", "DASH", "MP4", "Auto", "") -> "Otomatik (${protocolName.uppercase()})"
            else -> res
        }
    }

    fun estimatedSizeBytes(durationSeconds: Double, bandwidthBps: Long?): Long? =
        if (durationSeconds > 0 && (bandwidthBps ?: 0) > 0) (durationSeconds * bandwidthBps!! / 8.0).toLong() else null
}

object Format {
    fun bytes(b: Long?): String {
        if (b == null || b < 0) return "?"
        val mb = b / (1024.0 * 1024.0)
        return when {
            mb >= 1024 -> String.format(java.util.Locale.ROOT, "%.2f GB", mb / 1024)
            mb >= 1 -> String.format(java.util.Locale.ROOT, "%.1f MB", mb)
            else -> String.format(java.util.Locale.ROOT, "%d KB", b / 1024)
        }
    }

    fun duration(seconds: Double): String {
        if (!seconds.isFinite() || seconds <= 0) return ""
        val t = seconds.toLong()
        val h = t / 3600; val m = (t % 3600) / 60; val s = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
