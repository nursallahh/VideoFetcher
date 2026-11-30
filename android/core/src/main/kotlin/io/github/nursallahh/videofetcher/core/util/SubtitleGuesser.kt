package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.fetchText
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Sitenin oynatıcısı altyazıyı yalnızca kullanıcı seçince yüklüyorsa (ör. diziyou: `<track>` kapalı gelir) ağda
 * hiç istek görünmez. Bu sınıf akış adresinin yanındaki yaygın altyazı yollarını dener:
 *
 * - `/episodes/123/play.m3u8` → `/subtitles/123/tr.vtt`, `/episodes/123/tr.vtt`, `/episodes/123/subtitles/tr.vtt`
 * - `/video/abc/index.m3u8` → `/video/abc/abc_tr.vtt`, `/video/abc/tr.srt` …
 *
 * Yalnızca akışla aynı sunucuya, sayfa başlıklarıyla (Referer/Cookie) ve en çok [MAX] istekle gider; bulunan dosya
 * indirilip gerçekten altyazı olduğu ve dili metinden doğrulanır.
 */
class SubtitleGuesser(private val http: HttpFetcher) {

    /** [lang] ("tr"/"en") için doğrulanmış ilk altyazı; yoksa null. */
    fun find(streamUrl: String, headers: Map<String, String>, lang: String): SubtitleTrack? {
        val urls = candidates(streamUrl, lang)
        if (urls.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(8) { r -> Thread(r, "vf-subguess").apply { isDaemon = true } }
        try {
            val tasks = urls.map { u ->
                Callable {
                    val text = runCatching { http.fetchText(u, headers, maxBytes = 4 * 1024 * 1024) }.getOrNull() ?: return@Callable null
                    if (!looksLikeSubtitle(text) || SubtitleLang.looksLikeThumbnails(text)) return@Callable null
                    val cues = Subtitles.parse(text).takeIf { it.size >= 3 } ?: return@Callable null
                    val detected = SubtitleLang.detect(cues.take(200).joinToString(" ") { it.text })
                    if (detected != null && detected != lang) return@Callable null
                    SubtitleTrack(lang, "Sitenin altyazısı (${SubtitleLangNames.name(lang)})", u, if (u.substringBefore('?').endsWith(".srt", true)) "srt" else "vtt")
                }
            }
            // Sırayla en olası adaylar önde: ilk bulunan döner.
            val futures = tasks.map { pool.submit(it) }
            val deadline = System.currentTimeMillis() + 15_000
            for (f in futures) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val r = runCatching { f.get(left, TimeUnit.MILLISECONDS) }.getOrNull()
                if (r != null) { futures.forEach { it.cancel(true) }; return r }
            }
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        const val MAX = 40
        private val names = mapOf(
            "tr" to listOf("tr", "tur", "turkish", "turkce", "Turkish", "TR"),
            "en" to listOf("en", "eng", "english", "English", "EN"),
        )
        /** Video klasörü olduğu bilinen yol parçaları: yerine altyazı klasörü denenir. */
        private val videoSeg = Regex("""(?i)/(episodes?|videos?|movies?|films?|hls|streams?|media|vod|play|series|dizi|bolum)/""")
        private val quality = Regex("""(?i)^(\d{3,4}p?|hd|sd|fhd|uhd|high|low|med|medium|video|v\d)$""")
        private val genericStem = setOf("index", "master", "play", "playlist", "manifest", "video", "stream", "chunklist", "prog_index", "main")

        private fun looksLikeSubtitle(t: String): Boolean {
            val s = t.trimStart('﻿', ' ', '\r', '\n')
            return s.startsWith("WEBVTT") || Regex("""^\d+\s*\r?\n\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->""").containsMatchIn(s.take(300))
        }

        fun candidates(streamUrl: String, lang: String): List<String> {
            if (!streamUrl.startsWith("http")) return emptyList()
            val u = streamUrl.substringBefore('#').substringBefore('?')
            val origin = Regex("""^(https?://[^/]+)""").find(u)?.value ?: return emptyList()
            val path = u.removePrefix(origin)
            val dir0 = path.substringBeforeLast('/', "")
            val file = path.substringAfterLast('/')
            val stem = file.substringBeforeLast('.').takeIf { it.isNotBlank() && it.lowercase() !in genericStem }
            // Kalite klasörü (/1080p/) ya da genel ad ise bir üst klasör de denenir.
            val dirs = linkedSetOf<String>()
            fun addDir(d: String) { if (d.isNotEmpty()) dirs += d }
            addDir(dir0)
            val last = dir0.substringAfterLast('/')
            if (quality.matches(last)) addDir(dir0.substringBeforeLast('/', ""))
            val swaps = mutableListOf<String>()
            for (d in dirs.toList()) {
                videoSeg.findAll("$d/").forEach { m ->
                    for (rep in listOf("subtitles", "subs", "subtitle", "altyazi")) swaps += ("$d/").replaceRange(m.range, "/$rep/").trimEnd('/')
                }
            }
            val lns = names[lang] ?: listOf(lang)
            val out = linkedSetOf<String>()
            // 1) klasör takası (en olası: diziyou ve benzeri depolar)
            for (d in swaps) for (n in lns.take(3)) out += "$origin$d/$n.vtt"
            // 2) aynı klasör
            for (d in dirs) for (n in lns.take(3)) { out += "$origin$d/$n.vtt"; out += "$origin$d/$n.srt" }
            stem?.let { s -> for (d in dirs.take(1)) for (n in lns.take(3)) { out += "$origin$d/${s}_$n.vtt"; out += "$origin$d/$s.$n.vtt"; out += "$origin$d/${s}-$n.vtt" } }
            // 3) alt klasör
            for (d in dirs.take(1)) for (sub in listOf("subtitles", "subs")) for (n in lns.take(2)) { out += "$origin$d/$sub/$n.vtt"; out += "$origin$d/$sub/$n.srt" }
            for (d in swaps) for (n in lns.take(2)) out += "$origin$d/$n.srt"
            return out.toList().take(MAX)
        }
    }
}

internal object SubtitleLangNames {
    fun name(lang: String) = when (lang) { "tr" -> "Türkçe"; "en" -> "İngilizce"; else -> lang.uppercase() }
}
