package io.github.nursallahh.videofetcher.core.util

import io.github.nursallahh.videofetcher.core.model.StreamProtocol

/** `WebView2CdpSniffer.cs` içindeki URL/MIME/magic-byte sınıflandırma portu. */
object MediaClassifier {
    val ignoredStaticExtensions = listOf(
        ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".eot", ".html", ".htm",
    )

    /** Masaüstündeki `BlockedAdDomains` listesi. */
    val blockedAdDomains = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google",
        "popads.net", "popcash.net", "exoclick.com", "juicyads.com", "propellerads.com",
        "adsterra.com", "histats.com", "mc.yandex.ru", "googletagmanager.com", "adnxs.com",
        // Açılır pencere / yönlendirme ve video reklam ağları
        "onclickads.net", "onclkds.com", "clickadu.com", "hilltopads.net", "a-ads.com", "mgid.com", "taboola.com", "outbrain.com",
        "trafficjunky.net", "trafficstars.com", "ad-maven.com", "admaven", "monetag.com", "galaksion.com", "richads.com", "pushground.com",
        "popmyads.com", "adcash.com", "bidvertiser.com", "revcontent.com", "zeropark.com", "evadav.com", "realsrv.com", "tsyndicate.com",
        "imasdk.googleapis.com", "pubmatic.com", "rubiconproject.com", "openx.net", "criteo.com", "amazon-adsystem.com", "smartadserver.com",
        "spotxchange.com", "springserve.com", "vidoomy.com", "aniview.com", "adform.net", "yandex.ru/ads", "an.yandex.ru", "adsco.re",
        "highperformanceformat.com", "profitableratecpm.com", "displaycontentnetwork.com", "dolohen.com", "acint.net", "betterads",
    )

    /** "a.b.ornek.com.tr" → "ornek.com.tr": aynı site mi karşılaştırması için kayıtlı alan adı (yaklaşık). */
    fun siteOf(host: String?): String? {
        val parts = host?.lowercase()?.removePrefix("www.")?.split('.')?.filter { it.isNotBlank() } ?: return null
        if (parts.size <= 2) return parts.joinToString(".")
        val second = parts[parts.size - 2]
        val take = if (parts.last().length == 2 && second in setOf("com", "net", "org", "gov", "edu", "co", "gen", "bel", "web", "av")) 3 else 2
        return parts.takeLast(take).joinToString(".")
    }

    fun isBlockedAdHost(host: String?): Boolean = host != null && blockedAdDomains.any { host.contains(it, ignoreCase = true) }

    fun isSubtitle(url: String, mime: String = ""): Boolean {
        val p = Urls.pathOnly(url).lowercase()
        return p.endsWith(".vtt") || p.endsWith(".srt") || p.endsWith(".ass") ||
            mime.contains("text/vtt", true) || mime.contains("subrip", true)
    }

    /** null: medya değil. */
    fun classify(url: String, mime: String = ""): StreamProtocol? {
        val p = Urls.pathOnly(url).lowercase()
        if (mime.contains("mpegurl", true) || p.endsWith(".m3u8") || p.contains(".m3u8/")) return StreamProtocol.Hls
        if (mime.contains("dash+xml", true) || p.endsWith(".mpd")) return StreamProtocol.Dash
        val isTs = p.endsWith(".ts") || p.endsWith(".m4s") || mime.contains("mp2t", true)
        val isDirect = mime.startsWith("video/", true) || p.endsWith(".mp4") || p.endsWith(".webm") || p.endsWith(".mkv") || p.endsWith(".mov") || p.endsWith(".m4v")
        return if (isDirect && !isTs) StreamProtocol.DirectFile else null
    }

    enum class Sniffed { Hls, Dash, Mp4, WebM, Html, Unknown }

    /** İlk baytlara bakarak içerik türü (masaüstündeki magic-byte kontrolleri + HTML). */
    fun sniff(head: ByteArray, len: Int = head.size): Sniffed {
        if (len >= 8 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() && head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()) return Sniffed.Mp4
        if (len >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()) return Sniffed.WebM
        val text = String(head, 0, minOf(len, head.size), Charsets.UTF_8).trimStart('﻿', ' ', '\t', '\r', '\n')
        if (text.startsWith("#EXTM3U")) return Sniffed.Hls
        if (text.contains("<MPD", ignoreCase = true)) return Sniffed.Dash
        if (text.startsWith("<!doctype html", true) || text.startsWith("<html", true) || text.contains("<head", true)) return Sniffed.Html
        return Sniffed.Unknown
    }

    /**
     * Kullanıcının yazdığı metni URL'ye çevirir (masaüstündeki `OnAddressKeyDown` kuralı:
     * boşluk yoksa ve nokta varsa adres sayılır). Arama metni için null döner.
     */
    fun normalizeUserInput(input: String): String? {
        val s = input.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("http://", true) || s.startsWith("https://", true)) return s.takeIf { Urls.hostOf(it) != null }
        if (!s.contains(' ') && s.contains('.')) return ("https://$s").takeIf { Urls.hostOf(it) != null }
        return null
    }
}
