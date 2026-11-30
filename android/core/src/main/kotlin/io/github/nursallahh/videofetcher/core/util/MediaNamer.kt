package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.readNBytesCompat
import java.net.URLEncoder
import java.util.Locale

/**
 * İndirilen videoya anlamlı ad: sayfa başlığı, og:title, sayfadaki ilk başlık (h1) ve adresteki kısa addan
 * dizi/film adı, sezon ve bölüm çıkarılır; site adı ("AnimeciX - Anime Bilgi ve Paylaşım…") atılır.
 * İsteğe bağlı olarak TVmaze (diziler: resmî ad, yıl, bölüm adı) ve IMDb (filmler: resmî ad, yıl) ile düzeltilir.
 *
 * Çıktı: "Breaking Bad - S02E07 - Negro y Azul", film için "Inception (2010)".
 * Diziler "Dizi Adı/Sezon 02" alt klasörüne konur.
 */
object MediaNamer {
    data class Name(val title: String, val season: Int?, val episode: Int?, val year: Int? = null, val episodeTitle: String? = null) {
        val isSeries: Boolean get() = episode != null
        fun display(): String = if (isSeries) {
            "$title - " + "S%02dE%02d".format(Locale.ROOT, season ?: 1, episode) + (episodeTitle?.let { " - $it" } ?: "")
        } else title + (year?.let { " ($it)" } ?: "")
        fun folder(): String? = if (isSeries) "${FileNames.sanitize(title)}/Sezon %02d".format(Locale.ROOT, season ?: 1) else null
    }

    private val seRe = Regex("""(?i)S(\d{1,2})\s*[._ -]?\s*E(\d{1,4})|(\d{1,2})\.?[\s_-]*sezon[\s_-]*(\d{1,4})\.?[\s_-]*b[oö]l[uü]m|(\d{1,2})x(\d{1,4})|sezon[-_ ]?(\d{1,2})[-_ ]+b[oö]l[uü]m[-_ ]?(\d{1,4})|season[-_ ]?(\d{1,2})[-_ ]+episode[-_ ]?(\d{1,4})""")
    private val epRe = Regex("""(?i)(\d{1,4})\.?\s*b[oö]l[uü]m|b[oö]l[uü]m[-_ ]?(\d{1,4})|episode[-_ ]?(\d{1,4})|\bep[-_ ]?(\d{1,4})""")
    private val yearRe = Regex("""(?<!\d)(19[3-9]\d|20[0-4]\d)(?!\d)""")
    private val noise = Regex("""(?i)(?<![\p{L}\p{N}])([iİ]zle|watch|türkçe|altyazılı|altyazili|dublaj|1080p|720p|480p|4k|full|hd|online|tek parça|ücretsiz|free)(?![\p{L}\p{N}])""")
    private val generic = setOf("anime", "dizi", "film", "izle", "watch", "video", "player", "embed", "home", "ana sayfa", "anasayfa")

    /** Sayfadan gelen bilgilerden ad tahmini (ağ gerektirmez). */
    fun guess(pageTitle: String?, ogTitle: String?, h1: String?, url: String?): Name {
        val host = url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        val siteWord = MediaClassifier.siteOf(host)?.substringBefore('.')?.lowercase()
        // og:title ve sayfa başlığı h1'den güvenilir (h1 çoğu sitede logo, "Benzer filmler" gibi bir başlık olabiliyor).
        val sources = listOfNotNull(ogTitle, pageTitle, h1, url?.let(::slug)).map { it.trim() }.filter { it.isNotBlank() }
        val pieces = sources.map { clean(it, siteWord) }.filter { it.isNotBlank() }
        // Adres her zaman o anki sayfanındır; başlık (özellikle tek sayfalı sitelerde ve arka planda açılan bölüm
        // sayfalarında) bir önceki bölümden kalmış olabilir. Adreste sezon/bölüm varsa numara adresten alınır.
        val urlSe: Pair<Int, Int>? = url?.let(::slug)?.let { clean(it, siteWord) }?.let { u ->
            seRe.find(u)?.groupValues?.drop(1)?.filter { it.isNotBlank() }?.let { g -> g[0].toInt() to g[1].toInt() }
                ?: epRe.find(u)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.let { 1 to it.toInt() }
        }
        // 1) Sezon/bölüm içeren ilk kaynak
        for (p in pieces) {
            seRe.find(p)?.let { m ->
                val g = m.groupValues.drop(1).filter { it.isNotBlank() }
                val t = tidy(p.substring(0, m.range.first)).ifBlank { pieces.firstNotNullOfOrNull { other -> tidy(stripEpisode(other)).ifBlank { null } } ?: "" }
                if (t.isNotBlank()) {
                    val (s, e) = urlSe?.takeIf { it != (g[0].toInt() to g[1].toInt()) } ?: (g[0].toInt() to g[1].toInt())
                    return Name(titleCase(t), s, e)
                }
            }
        }
        for (p in pieces) {
            epRe.find(p)?.let { m ->
                val ep = m.groupValues.drop(1).first { it.isNotBlank() }.toInt()
                val t = tidy(p.substring(0, m.range.first)).ifBlank { pieces.firstNotNullOfOrNull { other -> tidy(stripEpisode(other)).ifBlank { null } } ?: "" }
                if (t.isNotBlank()) {
                    val (s, e) = urlSe?.takeIf { it.second != ep } ?: (1 to ep)
                    return Name(titleCase(t), s, e)
                }
            }
        }
        // 2) Film: kaynakların çoğunun üzerinde anlaştığı parça (og, başlık, adres, h1 birbirini doğrular), varsa yıl
        val tidied = pieces.map(::tidy).filter { it.length >= 2 && it.lowercase() !in generic && !isJunk(it) }
        val best = tidied.withIndex().maxByOrNull { (i, t) ->
            val agree = tidied.withIndex().count { (j, o) -> j != i && similarity(t, o) >= 0.5 }
            agree * 10 + (tidied.size - i) // eşitlikte öncelik sırası
        }?.value ?: pieces.map(::tidy).firstOrNull { it.length >= 2 } ?: "Video"
        val year = yearRe.find(best)?.value?.toIntOrNull()
        val t = if (year != null) tidy(best.replace(yearRe, " ").replace("()", " ")) else best
        return Name(titleCase(t.ifBlank { best }), null, null, year)
    }

    /** "Dizi - S01E07 - Ad" gibi kendi ürettiğimiz addan geri okuma. */
    fun parse(display: String): Name {
        seRe.find(display)?.let { m ->
            val g = m.groupValues.drop(1).filter { it.isNotBlank() }
            val title = tidy(display.substring(0, m.range.first))
            val epTitle = display.substring(m.range.last + 1).trim().trimStart('-').trim().ifBlank { null }
            return Name(title.ifBlank { "Video" }, g[0].toInt(), g[1].toInt(), episodeTitle = epTitle)
        }
        val year = Regex("""\((\d{4})\)\s*$""").find(display)?.groupValues?.get(1)?.toIntOrNull()
        return Name(display.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim(), null, null, year)
    }

    private fun clean(s: String, siteWord: String?): String {
        // Site adını içeren parçalar atılır: "Dizi 7. Bölüm | SiteAdı" / "SiteAdı - Anime Bilgi ve Paylaşım".
        val parts = s.split(" | ", " – ", " — ", " - ", " · ", " :: ", "|").map { it.trim() }.filter { it.isNotBlank() }
        val kept = parts.filterNot { p -> siteWord != null && siteWord.length >= 3 && p.lowercase().replace(" ", "").contains(siteWord) }
        // Kalanlardan sezon/bölüm içeren ya da ilk olan
        val pick = kept.firstOrNull { seRe.containsMatchIn(it) || epRe.containsMatchIn(it) } ?: kept.firstOrNull() ?: ""
        return noise.replace(pick, " ")
    }

    private val junkRe = Regex("""(?i)\b(giriş|giris|üye ol|kayıt|yorum|benzer|önerilen|kategori|tür|türler|fragman|reklam|player|oynatıcı|sayfa bulunamadı|404|error|loading|yükleniyor)\b""")
    private fun isJunk(s: String) = junkRe.containsMatchIn(s) && s.split(' ').size <= 4

    /** Türkçe harfler sadeleştirilmiş, küçük harf, yalnız harf/rakam ve boşluk. */
    fun fold(s: String): String = s.lowercase(Locale.forLanguageTag("tr"))
        .replace('ı', 'i').replace('ğ', 'g').replace('ü', 'u').replace('ş', 's').replace('ö', 'o').replace('ç', 'c').replace('â', 'a').replace('î', 'i').replace('û', 'u')
        .replace(Regex("""[^a-z0-9 ]"""), " ").replace(Regex("""\s+"""), " ").trim()

    /** Kelime örtüşmesi (Dice): 1 = aynı, 0 = ortak kelime yok. */
    fun similarity(a: String, b: String): Double {
        val x = fold(a).split(' ').filter { it.isNotBlank() }.toSet()
        val y = fold(b).split(' ').filter { it.isNotBlank() }.toSet()
        if (x.isEmpty() || y.isEmpty()) return 0.0
        return 2.0 * x.intersect(y).size / (x.size + y.size)
    }

    private fun stripEpisode(s: String) = s.replace(seRe, " ").replace(epRe, " ")

    private fun tidy(s: String) = s.replace(Regex("""[\[\](){}_]"""), " ").replace(Regex("""[^\p{L}\p{N}'&!?.,: ]"""), " ")
        .replace(Regex("""\s+"""), " ").trim().trim('-', '.', ',', ':', ' ')

    /** Adresin son anlamlı parçası: /izle/one-piece-1050-bolum → "one piece 1050 bolum". */
    private fun slug(url: String): String? {
        val segs = Urls.pathOnly(url).split('/').map { it.substringBeforeLast('.') }.filter { it.isNotBlank() }
        val s = segs.lastOrNull { seg -> seg.any { it.isLetter() } && seg.lowercase() !in generic && seg.length > 3 } ?: return null
        return runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s).replace('-', ' ').replace('_', ' ')
    }

    private fun titleCase(s: String): String {
        if (s.any { it.isUpperCase() }) return s // sitenin yazımını koru
        val tr = Locale.forLanguageTag("tr")
        return s.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(tr) } }
    }

    // ---------- İnternetten düzeltme ----------

    /** TVmaze / IMDb ile resmî ad, yıl ve bölüm adı. Ağ hatasında [n] olduğu gibi döner. */
    fun refine(http: HttpFetcher, n: Name): Name = runCatching {
        // Yalnız gerçekten aynı ad bulunursa düzeltilir: eskiden ilk sonuç körü körüne alınıyor, alakasız adlar çıkıyordu.
        fun close(found: String) = similarity(n.title, found) >= 0.75 || fold(found) == fold(n.title)
        if (n.isSeries) {
            val list = json(http, "https://api.tvmaze.com/search/shows?q=${enc(n.title)}") as? List<*> ?: return n
            val show = list.mapNotNull { (it as? Map<*, *>)?.get("show") as? Map<*, *> }.firstOrNull { close(it["name"] as? String ?: "") } ?: return n
            val name = show["name"] as? String ?: n.title
            val year = (show["premiered"] as? String)?.take(4)?.toIntOrNull()
            val id = (show["id"] as? Number)?.toInt()
            val ep = id?.let { json(http, "https://api.tvmaze.com/shows/$it/episodebynumber?season=${n.season ?: 1}&number=${n.episode}") as? Map<*, *> }
            n.copy(title = name, year = year, episodeTitle = (ep?.get("name") as? String)?.takeIf { it.isNotBlank() && !it.matches(Regex("""(?i)(episode|bölüm)\s*\d+""")) })
        } else {
            val slug = fold(n.title)
            if (slug.isBlank()) return n
            val d = (json(http, "https://v3.sg.media-imdb.com/suggestion/${slug[0]}/${enc(slug)}.json") as? Map<*, *>)?.get("d") as? List<*>
            val hit = d?.mapNotNull { it as? Map<*, *> }?.firstOrNull {
                (it["id"] as? String)?.startsWith("tt") == true && close(it["l"] as? String ?: "") && (n.year == null || (it["y"] as? Number)?.toInt() == n.year)
            } ?: return n
            // Türkçe ad korunur (IMDb İngilizce ad döndürebilir); yalnız yıl eklenir, ad yazımı birebir aynıysa düzeltilir.
            n.copy(title = if (fold(hit["l"] as? String ?: "") == fold(n.title)) hit["l"] as String else n.title, year = (hit["y"] as? Number)?.toInt() ?: n.year)
        }
    }.getOrDefault(n)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun json(http: HttpFetcher, url: String): Any? = http.open(url, mapOf("User-Agent" to OnlineSubtitles.UA, "Accept" to "application/json")).use { r ->
        if (r.code !in 200..299) return null
        Json.decode(String(r.body?.readNBytesCompat(1024 * 1024) ?: return null, Charsets.UTF_8))
    }
}
