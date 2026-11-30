package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.readNBytesCompat
import java.net.URLEncoder

/** Bir bölümün atlanacak bölgeleri (ms). [source]: nereden bulunduğu ("AniSkip", "SkipDB", "Ses parmak izi", "Altyazı"). */
data class SkipInfo(
    val introStartMs: Long? = null, val introEndMs: Long? = null,
    val creditsStartMs: Long? = null, val creditsEndMs: Long? = null,
    val recapStartMs: Long? = null, val recapEndMs: Long? = null,
    val source: String = "",
) {
    val hasIntro get() = introStartMs != null && introEndMs != null && introEndMs > introStartMs
    val hasCredits get() = creditsStartMs != null

    fun encode(): Map<String, Any?> = mapOf("is" to introStartMs, "ie" to introEndMs, "cs" to creditsStartMs, "ce" to creditsEndMs,
        "rs" to recapStartMs, "re" to recapEndMs, "src" to source)

    /** Oynatıcılar için bölüm listesi (VLC "sonraki bölüm" ile atlar). */
    fun chapters(durationMs: Long): List<Pair<Long, String>> {
        val out = mutableListOf(0L to "Başlangıç")
        if (recapStartMs != null && recapEndMs != null) { out += recapStartMs to "Önceki bölümlerde"; out += recapEndMs to "Bölüm" }
        if (hasIntro) { out += introStartMs!! to "Giriş"; out += introEndMs!! to "Bölüm" }
        creditsStartMs?.let { out += it to "Jenerik" }
        creditsEndMs?.takeIf { it < durationMs - 5_000 }?.let { out += it to "Sahne sonu" }
        return out.sortedBy { it.first }.distinctBy { it.first }.filter { it.first < durationMs }
            .fold(mutableListOf()) { acc, c -> if (acc.isNotEmpty() && acc.last().second == c.second) acc else acc.apply { add(c) } }
    }

    companion object {
        fun decode(m: Map<*, *>): SkipInfo {
            fun l(k: String) = (m[k] as? Number)?.toLong()
            return SkipInfo(l("is"), l("ie"), l("cs"), l("ce"), l("rs"), l("re"), m["src"] as? String ?: "")
        }
    }
}

/**
 * Topluluk veritabanları:
 * - AniSkip (anime açılış/kapanış; MyAnimeList kimliği Jikan ile bulunur)
 * - SkipDB (diziler; IMDb kimliği + sezon + bölüm + süre)
 * Ad birebir tutmazsa sonuç kullanılmaz (yanlış yapımın süreleri yerine hiç atlama daha iyi).
 */
class SkipSources(private val http: HttpFetcher) {
    private val ua = mapOf("User-Agent" to OnlineSubtitles.UA, "Accept" to "application/json")

    private fun json(url: String): Any? = http.open(url, ua).use { r ->
        if (r.code !in 200..299) return null
        Json.decode(String(r.body?.readNBytesCompat(2 * 1024 * 1024) ?: return null, Charsets.UTF_8))
    }

    fun find(title: String, season: Int?, episode: Int, durationMs: Long): SkipInfo? =
        runCatching { aniSkip(title, season, episode, durationMs) }.getOrNull()
            ?: runCatching { skipDb(title, season ?: 1, episode, durationMs) }.getOrNull()

    /** Jikan ile MAL kimliği (ad birebir), ardından AniSkip. 2+. sezonlar MAL'da ayrı kayıt: "Ad Season N" de denenir. */
    fun aniSkip(title: String, season: Int?, episode: Int, durationMs: Long): SkipInfo? {
        val queries = buildList { if (season != null && season > 1) { add("$title Season $season"); add("$title $season") }; add(title) }
        for (q in queries) {
            val mal = malId(q) ?: continue
            val sec = durationMs / 1000
            val url = "https://api.aniskip.com/v2/skip-times/$mal/$episode?types[]=op&types[]=ed&types[]=recap&types[]=mixed-op&types[]=mixed-ed&episodeLength=$sec"
            val m = json(url) as? Map<*, *> ?: continue
            if (m["found"] != true) continue
            var info = SkipInfo(source = "AniSkip")
            (m["results"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.forEach { r ->
                val iv = r["interval"] as? Map<*, *> ?: return@forEach
                val s = ((iv["startTime"] as? Number)?.toDouble() ?: return@forEach) * 1000
                val e = ((iv["endTime"] as? Number)?.toDouble() ?: return@forEach) * 1000
                when (r["skipType"]) {
                    "op", "mixed-op" -> if (info.introStartMs == null) info = info.copy(introStartMs = s.toLong(), introEndMs = e.toLong())
                    "ed", "mixed-ed" -> if (info.creditsStartMs == null) info = info.copy(creditsStartMs = s.toLong(), creditsEndMs = e.toLong())
                    "recap" -> info = info.copy(recapStartMs = s.toLong(), recapEndMs = e.toLong())
                }
            }
            if (info.hasIntro || info.hasCredits) return info
        }
        return null
    }

    private fun malId(q: String): Int? {
        val want = MediaNamer.fold(q)
        val data = (json("https://api.jikan.moe/v4/anime?q=${enc(q)}&limit=8") as? Map<*, *>)?.get("data") as? List<*> ?: return null
        return data.mapNotNull { it as? Map<*, *> }.firstOrNull { a ->
            val names = buildList {
                (a["title"] as? String)?.let(::add); (a["title_english"] as? String)?.let(::add)
                (a["titles"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("title") as? String }.forEach(::add)
                (a["title_synonyms"] as? List<*>).orEmpty().mapNotNull { it as? String }.forEach(::add)
            }
            names.any { MediaNamer.fold(it) == want }
        }?.let { (it["mal_id"] as? Number)?.toInt() }
    }

    /** SkipDB: herkese açık okuma (yazma anahtar ister; biz yalnızca okuruz). */
    fun skipDb(title: String, season: Int, episode: Int, durationMs: Long): SkipInfo? {
        val imdb = OnlineSubtitles(http).imdbIds(OnlineSubtitles.Query(title, season, episode)).firstOrNull() ?: return null
        val m = json("https://api.skipdb.tv/api/segments?imdb_id=$imdb&season=$season&episode=$episode&duration=${durationMs / 1000}") as? Map<*, *> ?: return null
        val seg = m["segments"] as? Map<*, *> ?: return null
        fun range(k: String): Pair<Long, Long>? {
            val x = seg[k] as? Map<*, *> ?: return null
            val s = (x["start_ms"] as? Number)?.toLong() ?: return null
            val e = (x["end_ms"] as? Number)?.toLong() ?: return null
            return (s to e).takeIf { e > s }
        }
        val intro = range("intro"); val recap = range("recap"); val credits = range("credits") ?: range("outro")
        if (intro == null && credits == null) return null
        return SkipInfo(intro?.first, intro?.second, credits?.first, credits?.second, recap?.first, recap?.second, "SkipDB")
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
