package io.github.nursallahh.videofetcher.core.util

/**
 * Dizi bölümlerini bulma: aynı adres kalıbında yalnızca bölüm numarası değişen bağlantılar
 * (`/dizi/bolum-7` → `/dizi/bolum-8`, `?ep=07` → `?ep=08`).
 */
object Episodes {
    data class Episode(val url: String, val number: Int, val title: String)

    /** Bölüm numarasını taşıyan sayı: "bölüm/bolum/episode/ep/e/part" sözcüğünden sonra; yoksa yoldaki son sayı. */
    private val keyed = Regex("""(?i)(b[öo]l[üu]m|bolum|episode|ep|e|part|chapter|bl)([-_./= ]?)(\d{1,4})(?!\d)""")
    private val trailing = Regex("""(?<=[-_/=])(\d{1,4})(?=(?:[-_/.?#&]|$))""")

    private data class Slot(val range: IntRange, val number: Int, val digits: Int)

    private fun slot(url: String): Slot? {
        val cut = url.substringBefore('#')
        keyed.findAll(cut).lastOrNull()?.let { m ->
            val g = m.groups[3]!!
            return Slot(g.range, g.value.toInt(), g.value.length)
        }
        val path = Urls.pathOnly(cut)
        val m = trailing.findAll(path).lastOrNull() ?: return null
        return Slot(m.range, m.value.toInt(), m.value.length)
    }

    /** Numara yerine `{n}` konmuş kalıp; aynı kalıptaki bağlantılar aynı dizinin bölümleridir. */
    private fun template(url: String, s: Slot): String = url.substringBefore('#').replaceRange(s.range, "{n}").lowercase()

    fun numberOf(url: String): Int? = slot(url)?.number

    /** Sayfadaki bağlantılardan [current] ile aynı dizinin bölümleri, numara sırasıyla. */
    fun fromLinks(current: String, links: List<Pair<String, String>>): List<Episode> {
        val cs = slot(current) ?: return emptyList()
        val tpl = template(current, cs)
        val found = LinkedHashMap<Int, Episode>()
        found[cs.number] = Episode(current, cs.number, "Bölüm ${cs.number}")
        links.forEach { (url, text) ->
            val s = slot(url) ?: return@forEach
            if (template(url, s) == tpl && s.number !in found) {
                found[s.number] = Episode(url, s.number, text.trim().take(60).ifBlank { "Bölüm ${s.number}" })
            }
        }
        return found.values.sortedBy { it.number }
    }

    /** Numarayı bir artırarak tahmin edilen sonraki bölüm adresi (sıfır dolgusu korunur). */
    fun guessNext(current: String): String? {
        val s = slot(current) ?: return null
        val next = (s.number + 1).toString().padStart(s.digits, '0')
        return current.replaceRange(s.range, next)
    }

    /** Sonraki bölüm: önce sayfadaki bağlantılarda, yoksa tahmin. */
    fun next(current: String, links: List<Pair<String, String>>): Episode? {
        val n = numberOf(current) ?: return null
        fromLinks(current, links).firstOrNull { it.number > n }?.let { return it }
        return guessNext(current)?.let { Episode(it, n + 1, "Bölüm ${n + 1}") }
    }
}
