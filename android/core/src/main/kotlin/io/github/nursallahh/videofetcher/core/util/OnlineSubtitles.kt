package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.readNBytesCompat
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * İnternetten altyazı (VLSub benzeri): sayfa başlığından dizi/film adı, sezon ve bölüm çıkarılır; IMDb kimliği
 * bulunur; OpenSubtitles (Stremio'nun herkese açık OpenSubtitles v3 eklentisi) ve Podnapisi aranır.
 * Masaüstündeki `OpenSubtitlesService` portu; başka bir istemcinin kimliğine bürünülmez (kendi User-Agent'ımız).
 *
 * Bulunan altyazılar `SubtitleTrack(format = "online")` olarak döner; indirirken zip/gz açılır ve
 * Türkçe dosyalardaki Windows-1254 kodlaması UTF-8'e çevrilir.
 */
class OnlineSubtitles(private val http: HttpFetcher) {
    data class Query(val title: String, val season: Int?, val episode: Int?, val year: Int? = null)

    /** Kullanıcının kendi (isteğe bağlı) API anahtarları; Ayarlar'dan gelir. Uygulamaya anahtar gömülmez, günlüğe yazılmaz. */
    data class Keys(val subdl: String? = null, val wyzie: String? = null)

    /**
     * [file] verilirse VLSub gibi dosyanın OpenSubtitles karması (boyut + ilk/son 64 KB) da gönderilir;
     * karmayla eşleşen altyazılar videoyla birebir aynı sürümden olduğu için zamanlaması tutar.
     */
    fun search(rawTitle: String, lang: String = "tr", limit: Int = 15, file: java.io.File? = null): List<SubtitleTrack> {
        val q = parse(rawTitle)
        if (q.title.isBlank()) return emptyList()
        val hash = file?.takeIf { it.isFile && it.length() > 128 * 1024 }?.let { f -> runCatching { movieHash(f) }.getOrNull()?.let { it to f.length() } }
        val ids = runCatching { imdbIds(q) }.getOrDefault(emptyList())
        val out = mutableListOf<SubtitleTrack>()
        // Aynı adlı birden çok yapım (ör. "The Final Table" 2018 / "Final Table" 2026): ilk kimlik sonuç vermezse ikincisi.
        for (imdb in ids.take(2)) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
            try {
                val jobs = listOf(
                    pool.submit<List<SubtitleTrack>> { runCatching { stremio(imdb, q, lang, hash) }.getOrDefault(emptyList()) },
                    pool.submit<List<SubtitleTrack>> { runCatching { subdl(imdb, q, lang) }.getOrDefault(emptyList()) },
                    pool.submit<List<SubtitleTrack>> { runCatching { wyzie(imdb, q, lang) }.getOrDefault(emptyList()) },
                )
                jobs.forEach { j -> out += runCatching { j.get(20, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
            } finally { pool.shutdownNow() }
            if (out.isNotEmpty()) break
        }
        out += runCatching { podnapisi(q, lang) }.getOrDefault(emptyList())
        return rank(out.distinctBy { it.url }, q).take(limit)
    }

    /** Yanlış bölümün altyazısı elenir; adında doğru SxxEyy geçenler öne alınır. */
    private fun rank(list: List<SubtitleTrack>, q: Query): List<SubtitleTrack> {
        if (q.episode == null) return list
        return list.mapIndexedNotNull { i, t ->
            val (s, e) = seOf(t.name)
            when {
                e != null && (e != q.episode || (s != null && q.season != null && s != q.season)) -> null
                e != null -> Triple(0, i, t)
                else -> Triple(1, i, t)
            }
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
    }

    /** İndirir; zip/gz açar, kodlamayı çözer ve metni döndürür (SRT ya da VTT). */
    fun download(track: SubtitleTrack): String {
        // "#ep=S01E03": sezon paketindeki (zip) doğru bölüm dosyası seçilsin.
        val want = track.url.substringAfter("#ep=", "").takeIf { it.isNotBlank() }?.let { seOf(it) }
        val url = track.url.substringBefore("#ep=")
        val bytes = http.open(url, mapOf("User-Agent" to UA)).use { r ->
            require(r.code in 200..299) { "HTTP ${r.code}" }
            r.body?.readNBytesCompat(8 * 1024 * 1024) ?: ByteArray(0)
        }
        val raw = when {
            bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte() -> GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
            bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> unzip(bytes, want)
            else -> bytes
        }
        return decode(raw, track.language)
    }

    private fun unzip(bytes: ByteArray, want: Pair<Int?, Int?>? = null): ByteArray {
        val we = want?.second; val ws = want?.first
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            var first: ByteArray? = null
            var firstSub: ByteArray? = null
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val data = z.readBytes()
                val n = e.name.lowercase()
                val isSub = n.endsWith(".srt") || n.endsWith(".vtt")
                if (isSub && we != null) {
                    val (s, ep) = seOf(e.name)
                    if (ep != null) {
                        if (ep == we && (s == null || ws == null || s == ws)) return data
                        continue // sezon paketinde başka bölüm
                    }
                }
                if (isSub && we == null) return data
                if (isSub && firstSub == null) firstSub = data
                if (first == null) first = data
            }
            return firstSub ?: first ?: error("Altyazı arşivi boş")
        }
    }

    companion object {
        const val UA = "VideoFetcher/0.11 (Android)"

        /** Ayarlardan güncellenir (uygulama açılışında ve ayar değişince). */
        @Volatile var keys: Keys = Keys()

        /** Addaki sezon/bölüm (S01E03, 1x03, "2. Sezon 7. Bölüm"); yoksa null'lar. */
        fun seOf(name: String): Pair<Int?, Int?> {
            val v = seRe.find(name)?.groupValues ?: return null to null
            return (v[1].ifBlank { v[3] }.ifBlank { v[5] }).toIntOrNull() to (v[2].ifBlank { v[4] }.ifBlank { v[6] }).toIntOrNull()
        }

        private val seRe = Regex("""(?i)S(\d{1,2})[\s:._-]*E(\d{1,3})|(\d+)\.\s*sezon\s*(\d+)\.\s*b[oö]l[uü]m|(\d{1,2})x(\d{1,3})""")
        private val webRe = Regex("""(?<![a-z])(web[ .-]?(dl|rip)?|nf|amzn|dsnp|hmax|atvp|hulu|max)(?![a-z])""")
        private val epOnlyRe = Regex("""(?i)(\d{1,4})\.\s*b[oö]l[uü]m|b[oö]l[uü]m\s*(\d{1,4})|episode\s*(\d{1,4})""")
        private val noise = Regex("""(?i)(?<![\p{L}\p{N}])([iİ]zle|türkçe|altyazılı|altyazi|dublaj|1080p|720p|480p|4k|full|hd|online|tek parça|anime|dizi|film)(?![\p{L}\p{N}])""")

        /** "Dizi Adı 2. Sezon 7. Bölüm İzle | Site" → ("Dizi Adı", 2, 7). Yalnızca bölüm yazıyorsa sezon 1 sayılır. */
        fun parse(raw: String): Query {
            // Sezon/bölüm " - " ayırmasından ÖNCE aranır: uygulamanın kendi dosya adı "Dexter - S01E03 [1080p]" biçimindedir.
            var base = raw.split('|', '–', '—')[0]
            var season: Int? = null; var episode: Int? = null
            seRe.find(base)?.let { m ->
                val g = m.groupValues
                season = (g[1].ifBlank { g[3] }.ifBlank { g[5] }).toIntOrNull()
                episode = (g[2].ifBlank { g[4] }.ifBlank { g[6] }).toIntOrNull()
                base = base.substring(0, m.range.first)
            } ?: epOnlyRe.find(base)?.let { m ->
                episode = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.toIntOrNull()
                season = 1
                base = base.substring(0, m.range.first)
            }
            base = base.split(" - ").first { it.isNotBlank() }.ifBlank { base }
            val year = Regex("""(?<!\d)(19[3-9]\d|20[0-4]\d)(?!\d)""").find(base)?.value?.toIntOrNull()
            if (year != null) base = base.replace(year.toString(), " ")
            val clean = noise.replace(base, " ").replace(Regex("""[^\p{L}\p{N}' ]"""), " ").replace(Regex("""\s+"""), " ").trim()
            return Query(clean, season, episode, year)
        }

        /** Türkçe altyazılarda sık görülen Windows-1254'ü UTF-8'den ayırt eder. */
        fun decode(raw: ByteArray, lang: String): String {
            val b = if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) raw.copyOfRange(3, raw.size) else raw
            return try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
            } catch (_: CharacterCodingException) {
                val cs = when (lang.lowercase().take(2)) { "tr" -> "windows-1254"; "ru" -> "windows-1251"; "ar" -> "windows-1256"; else -> "windows-1252" }
                String(b, runCatching { Charset.forName(cs) }.getOrDefault(Charsets.ISO_8859_1))
            }
        }

        /** OpenSubtitles karması: dosya boyutu + ilk ve son 64 KB'ın 64 bitlik küçük-sonlu toplamı (VLSub ile aynı). */
        fun movieHash(f: java.io.File): String {
            val chunk = 65_536L
            var h = f.length()
            java.io.RandomAccessFile(f, "r").use { raf ->
                fun sum(from: Long) {
                    val n = minOf(chunk, f.length() - from).toInt().coerceAtLeast(0)
                    val b = ByteArray(n); raf.seek(from); raf.readFully(b)
                    val bb = ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    while (bb.remaining() >= 8) h += bb.long
                }
                sum(0); sum(maxOf(0, f.length() - chunk))
            }
            return "%016x".format(h)
        }

        fun iso3(lang: String) = when (lang.lowercase().take(2)) {
            "tr" -> "tur"; "en" -> "eng"; "de" -> "ger"; "fr" -> "fre"; "es" -> "spa"; "ar" -> "ara"; "ru" -> "rus"; "it" -> "ita"; "pt" -> "por"; else -> "eng"
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    }

    private fun json(url: String): Any? = http.open(url, mapOf("User-Agent" to UA, "Accept" to "application/json")).use { r ->
        if (r.code !in 200..299) return null
        Json.decode(String(r.body?.readNBytesCompat(2 * 1024 * 1024) ?: return null, Charsets.UTF_8))
    }

    /**
     * IMDb öneri listesinden en uygun 1–2 kimlik: adı birebir tutan, türü uyan (bölüm varsa dizi) ve yılı tutan
     * puan alır. Olmazsa TVmaze.
     */
    fun imdbIds(q: Query): List<String> {
        val slug = q.title.lowercase().replace(Regex("""[^a-z0-9 ]"""), "").trim()
        val norm = MediaNamer.fold(q.title)
        val scored = mutableListOf<Pair<Int, String>>()
        if (slug.isNotBlank()) {
            val d = runCatching { (json("https://v3.sg.media-imdb.com/suggestion/${slug[0]}/${enc(slug)}.json") as? Map<*, *>)?.get("d") as? List<*> }.getOrNull()
            d?.mapNotNull { it as? Map<*, *> }?.forEachIndexed { i, m ->
                val id = m["id"] as? String ?: return@forEachIndexed
                if (!id.startsWith("tt")) return@forEachIndexed
                val l = MediaNamer.fold(m["l"] as? String ?: "")
                val qid = (m["qid"] as? String).orEmpty()
                val y = (m["y"] as? Number)?.toInt()
                var sc = 10 - i
                if (l == norm || l.removePrefix("the ") == norm.removePrefix("the ")) sc += 30
                else if (l.contains(norm) || norm.contains(l)) sc += 10
                val series = qid.startsWith("tv") && qid != "tvMovie"
                if (q.episode != null) sc += if (series) 20 else -40 else if (!series) sc += 10
                if (q.year != null && y != null) sc += if (y == q.year) 25 else if (kotlin.math.abs(y - q.year) <= 1) 10 else -15
                scored += sc to id
            }
        }
        val best = scored.sortedByDescending { it.first }.map { it.second }.distinct()
        if (best.isNotEmpty()) return best.take(2)
        // Yedekler: Stremio Cinemeta araması, sonra TVmaze.
        runCatching {
            val type = if (q.episode != null) "series" else "movie"
            val metas = (json("https://v3-cinemeta.strem.io/catalog/$type/top/search=${enc(q.title)}.json") as? Map<*, *>)?.get("metas") as? List<*>
            metas.orEmpty().mapNotNull { it as? Map<*, *> }.mapNotNull { m ->
                val id = (m["imdb_id"] as? String ?: m["id"] as? String)?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                val exact = MediaNamer.fold(m["name"] as? String ?: "") == norm
                (if (exact) 0 else 1) to id
            }.sortedBy { it.first }.map { it.second }.distinct().take(2)
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        val tv = json("https://api.tvmaze.com/singlesearch/shows?q=${enc(q.title)}") as? Map<*, *>
        return listOfNotNull(((tv?.get("externals") as? Map<*, *>)?.get("imdb") as? String)?.takeIf { it.startsWith("tt") })
    }

    /** SubDL (Subscene arşivini de içerir; Türkçe kapsamı geniş). Kullanıcının kendi anahtarıyla. */
    private fun subdl(imdb: String, q: Query, lang: String): List<SubtitleTrack> {
        val key = keys.subdl?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList()
        var url = "https://api.subdl.com/api/v1/subtitles?api_key=${enc(key)}&imdb_id=${enc(imdb)}&languages=${enc(lang.uppercase())}&subs_per_page=30"
        url += if (q.episode != null) "&type=tv&season_number=${q.season ?: 1}&episode_number=${q.episode}" else "&type=movie"
        val m = json(url) as? Map<*, *> ?: return emptyList()
        val tag = q.episode?.let { "#ep=S%02dE%02d".format(q.season ?: 1, it) } ?: ""
        return (m["subtitles"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.mapNotNull { e ->
            val path = e["url"] as? String ?: return@mapNotNull null
            val ep = (e["episode"] as? Number)?.toInt()
            if (q.episode != null && ep != null && ep != 0 && ep != q.episode && e["full_season"] != true) return@mapNotNull null
            val name = (e["release_name"] as? String).orEmpty().ifBlank { q.title }
            SubtitleTrack(lang, "SubDL · ${name.take(60)}", "https://dl.subdl.com" + (if (path.startsWith("/")) path else "/$path") + tag, "online")
        }.take(10)
    }

    /** Wyzie Subs (OpenSubtitles, SubDL, Podnapisi… toplayıcısı). Kullanıcının kendi ücretsiz anahtarıyla. */
    private fun wyzie(imdb: String, q: Query, lang: String): List<SubtitleTrack> {
        val key = keys.wyzie?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList()
        var url = "https://sub.wyzie.io/search?id=${enc(imdb)}&language=${enc(lang)}&format=srt&key=${enc(key)}"
        if (q.episode != null) url += "&season=${q.season ?: 1}&episode=${q.episode}"
        val list = json(url) as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? Map<*, *> }.mapNotNull { e ->
            val u = e["url"] as? String ?: return@mapNotNull null
            val rel = (e["release"] as? String ?: e["fileName"] as? String).orEmpty().ifBlank { q.title }
            val src = (e["source"] as? String).orEmpty()
            SubtitleTrack(lang, "Wyzie${if (src.isNotBlank()) "/$src" else ""} · ${rel.take(60)}", u, "online")
        }.take(10)
    }

    private fun stremio(imdb: String, q: Query, lang: String, hash: Pair<String, Long>?): List<SubtitleTrack> {
        val path = if (q.season != null && q.episode != null) "series/$imdb:${q.season}:${q.episode}" else "movie/$imdb"
        fun list(url: String) = ((json(url) as? Map<*, *>)?.get("subtitles") as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val want = setOf(lang.lowercase(), iso3(lang))
        fun mine(l: List<Map<*, *>>) = l.filter { (it["lang"] as? String)?.lowercase() in want }
        // Karma eşleşmeleri (videoyla birebir aynı sürüm) önde; ardından o bölümün tüm altyazıları.
        // Karma listesi başka dillerde sonuç verse bile normal liste de sorgulanır.
        val byHash = hash?.let { (h, size) -> runCatching { mine(list("https://opensubtitles-v3.strem.io/subtitles/$path/videoHash=$h&videoSize=$size.json")) }.getOrNull() }.orEmpty()
        val all = runCatching { mine(list("https://opensubtitles-v3.strem.io/subtitles/$path.json")) }.getOrDefault(emptyList())
        val hashIds = byHash.mapNotNull { it["id"]?.toString() }.toSet()
        val ordered = byHash + webFirst(all.filter { it["id"]?.toString() !in hashIds })
        return ordered.mapNotNull { m ->
            val url = m["url"] as? String ?: return@mapNotNull null
            val file = (m["subtitleFileName"] as? String)?.removeSuffix(".srt")?.takeIf { it.isNotBlank() }
                ?: (m["movieReleaseName"] as? String)?.takeIf { it.isNotBlank() }
                ?: (q.title + (q.episode?.let { " S%02dE%02d".format(q.season ?: 1, it) } ?: ""))
            val tag = if (m["id"]?.toString() in hashIds) " ✓ birebir" else ""
            SubtitleTrack(lang, "OpenSubtitles$tag · ${file.take(70)}", url, "online")
        }.take(15)
    }

    /** WEB-DL (Netflix, Amazon, Disney+, HBO…) sürümleri önde: sitelerdeki videolar çoğunlukla bunlardan alınır. */
    private fun webFirst(l: List<Map<*, *>>): List<Map<*, *>> = l.sortedBy { m ->
        val n = ((m["subtitleFileName"] as? String).orEmpty() + " " + (m["releaseFormat"] as? String).orEmpty()).lowercase()
        if (webRe.containsMatchIn(n)) 0 else 1
    }

    private fun podnapisi(q: Query, lang: String): List<SubtitleTrack> {
        var url = "https://www.podnapisi.net/subtitles/search/old?sXML=1&sK=${enc(q.title)}&sL=${enc(lang)}"
        q.season?.let { url += "&sTS=$it" }; q.episode?.let { url += "&sTE=$it" }
        val xml = http.open(url, mapOf("User-Agent" to UA)).use { r ->
            if (r.code !in 200..299) return emptyList()
            r.body?.readNBytesCompat(2 * 1024 * 1024) ?: return emptyList()
        }
        val f = DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }
        val doc = f.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val nodes = doc.getElementsByTagName("subtitle")
        val out = mutableListOf<Pair<Int, SubtitleTrack>>()
        for (i in 0 until minOf(nodes.length, 15)) {
            val e = nodes.item(i) as org.w3c.dom.Element
            fun t(tag: String) = e.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()
            val pid = t("pid")
            if (pid.isBlank()) continue
            val release = t("release").ifBlank { t("title") }.ifBlank { q.title }
            out += (t("downloads").toIntOrNull() ?: 0) to SubtitleTrack(lang, "Podnapisi · ${release.take(60)}", "https://www.podnapisi.net/subtitles/$pid/download", "online")
        }
        return out.sortedByDescending { it.first }.map { it.second }.take(10)
    }
}
