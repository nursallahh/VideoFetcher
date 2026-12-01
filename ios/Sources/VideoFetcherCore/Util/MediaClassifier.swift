import Foundation

/// `WebView2CdpSniffer.cs` içindeki URL/MIME/magic-byte sınıflandırma portu.
public enum MediaClassifier {
    public static let ignoredStaticExtensions = [".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
                                                 ".woff", ".woff2", ".ttf", ".eot", ".html", ".htm"]

    public static let blockedAdDomains = [
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google",
        "popads.net", "popcash.net", "exoclick.com", "juicyads.com", "propellerads.com",
        "adsterra.com", "histats.com", "mc.yandex.ru", "googletagmanager.com", "adnxs.com",
        "onclickads.net", "onclkds.com", "clickadu.com", "hilltopads.net", "a-ads.com", "mgid.com", "taboola.com", "outbrain.com",
        "trafficjunky.net", "trafficstars.com", "ad-maven.com", "admaven", "monetag.com", "galaksion.com", "richads.com", "pushground.com",
        "popmyads.com", "adcash.com", "bidvertiser.com", "revcontent.com", "zeropark.com", "evadav.com", "realsrv.com", "tsyndicate.com",
        "imasdk.googleapis.com", "pubmatic.com", "rubiconproject.com", "openx.net", "criteo.com", "amazon-adsystem.com", "smartadserver.com",
        "spotxchange.com", "springserve.com", "vidoomy.com", "aniview.com", "adform.net", "yandex.ru/ads", "an.yandex.ru", "adsco.re",
        "highperformanceformat.com", "profitableratecpm.com", "displaycontentnetwork.com", "dolohen.com", "acint.net", "betterads",
    ]

    /// "a.b.ornek.com.tr" → "ornek.com.tr" (yaklaşık kayıtlı alan adı).
    public static func siteOf(_ host: String?) -> String? {
        guard let host else { return nil }
        let parts = host.lowercased().removingPrefix("www.").components(separatedBy: ".").filter { !$0.isBlank }
        if parts.count <= 2 { return parts.joined(separator: ".") }
        let second = parts[parts.count - 2]
        let take = (parts.last!.count == 2 && ["com", "net", "org", "gov", "edu", "co", "gen", "bel", "web", "av"].contains(second)) ? 3 : 2
        return parts.suffix(take).joined(separator: ".")
    }

    public static func isBlockedAdHost(_ host: String?) -> Bool {
        guard let host else { return false }
        return blockedAdDomains.contains { host.containsIC($0) }
    }

    public static func isSubtitle(_ url: String, _ mime: String = "") -> Bool {
        let p = Urls.pathOnly(url).lowercased()
        return p.hasSuffix(".vtt") || p.hasSuffix(".srt") || p.hasSuffix(".ass") || mime.containsIC("text/vtt") || mime.containsIC("subrip")
    }

    /// nil: medya değil.
    public static func classify(_ url: String, _ mime: String = "") -> StreamProtocol? {
        let p = Urls.pathOnly(url).lowercased()
        if mime.containsIC("mpegurl") || p.hasSuffix(".m3u8") || p.contains(".m3u8/") { return .Hls }
        if mime.containsIC("dash+xml") || p.hasSuffix(".mpd") { return .Dash }
        let isTs = p.hasSuffix(".ts") || p.hasSuffix(".m4s") || mime.containsIC("mp2t")
        let isDirect = mime.startsWithIC("video/") || p.hasSuffix(".mp4") || p.hasSuffix(".webm") || p.hasSuffix(".mkv") || p.hasSuffix(".mov") || p.hasSuffix(".m4v")
        return isDirect && !isTs ? .DirectFile : nil
    }

    public enum Sniffed: String, Sendable { case Hls, Dash, Mp4, WebM, Html, Unknown }

    /// İlk baytlara bakarak içerik türü.
    public static func sniff(_ head: [UInt8]) -> Sniffed {
        let len = head.count
        if len >= 8 && head[4] == 0x66 && head[5] == 0x74 && head[6] == 0x79 && head[7] == 0x70 { return .Mp4 } // ftyp
        if len >= 4 && head[0] == 0x1A && head[1] == 0x45 && head[2] == 0xDF && head[3] == 0xA3 { return .WebM }
        let text = String(decoding: head, as: UTF8.self).trimStart("\u{FEFF}", " ", "\t", "\r", "\n", "\r\n")
        if text.hasPrefix("#EXTM3U") { return .Hls }
        if text.containsIC("<MPD") { return .Dash }
        if text.startsWithIC("<!doctype html") || text.startsWithIC("<html") || text.containsIC("<head") { return .Html }
        return .Unknown
    }
    public static func sniff(_ head: Data) -> Sniffed { sniff([UInt8](head)) }

    /// Kullanıcının yazdığını adrese çevirir (boşluk yok ve nokta varsa adres sayılır); arama metni için nil.
    public static func normalizeUserInput(_ input: String) -> String? {
        let s = input.trimmed
        if s.isEmpty { return nil }
        if s.startsWithIC("http://") || s.startsWithIC("https://") { return Urls.hostOf(s) != nil ? s : nil }
        if !s.contains(" ") && s.contains(".") { let u = "https://" + s; return Urls.hostOf(u) != nil ? u : nil }
        return nil
    }
}
