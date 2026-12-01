import Foundation

public enum Ids {
    public static func short() -> String { String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(8)) }
}

public enum Urls {
    /// Göreli adresi taban adrese göre çözer; mutlak adresler olduğu gibi döner.
    public static func resolve(_ base: String, _ ref: String) -> String {
        let r = ref.replacingOccurrences(of: " ", with: "%20")
        if let u = URL(string: r), u.scheme != nil { return u.absoluteString }
        guard let b = URL(string: base), let u = URL(string: r, relativeTo: b) else { return ref }
        return u.absoluteString
    }

    /// Günlük ve kullanıcı metni için: sorgu ve parça atılır, yol kısaltılır (token sızıntısı olmasın).
    public static func redact(_ url: String?) -> String {
        guard let url, !url.isBlank else { return "" }
        guard let c = URLComponents(string: url), let host = c.host, let scheme = c.scheme else { return "[url]" }
        var path = c.percentEncodedPath
        if path.count > 48 { path = "…" + path.takeLast(40) }
        let q = c.percentEncodedQuery != nil ? "?…" : ""
        return "\(scheme)://\(host)\(path)\(q)"
    }

    /// Kayıt edilebilir alan adı yaklaşığı (eTLD+1): "player.dizi.com.tr" → "dizi.com.tr", "a.b.example.org" → "example.org".
    public static func siteOf(_ host: String?) -> String? {
        guard var h = host?.lowercased().trimmed, !h.isEmpty else { return nil }
        if h.hasPrefix("www.") { h = String(h.dropFirst(4)) }
        if h.allSatisfy({ $0.isNumber || $0 == "." }) || h.contains(":") { return h }
        let parts = h.split(separator: ".").map(String.init)
        guard parts.count > 2 else { return h }
        let last2 = parts.suffix(2).joined(separator: ".")
        let multi: Set<String> = ["com.tr", "net.tr", "org.tr", "gen.tr", "biz.tr", "info.tr", "web.tr", "tv.tr", "co.uk", "org.uk", "ac.uk",
                                  "com.br", "com.au", "co.jp", "co.kr", "com.cn", "com.ru", "co.in", "com.mx", "com.ar", "co.nz", "com.sg", "com.ua"]
        return multi.contains(last2) ? parts.suffix(3).joined(separator: ".") : last2
    }

    public static func pathOnly(_ url: String) -> String { url.substringBefore("#").substringBefore("?") }

    public static func hostOf(_ url: String) -> String? {
        guard let h = URLComponents(string: url)?.host, !h.isEmpty else { return nil }
        return h
    }
}

public enum FileNames {
    private static let invalid = Rx(#"[\\/:*?"<>|\u0000-\u001F]"#)
    private static let spaces = Rx(#"\s+"#)
    private static let unders = Rx("_{2,}")
    private static let reserved: Set<String> = {
        var s: Set<String> = ["CON", "PRN", "AUX", "NUL"]
        for i in 1...9 { s.insert("COM\(i)"); s.insert("LPT\(i)") }
        return s
    }()

    /// Geçersiz karakterleri `_` yapar, Türkçe harfleri korur (NFC), UTF-8'de 120 baytla sınırlar.
    public static func sanitize(_ raw: String, _ fallback: String = "video") -> String {
        var s = raw.precomposedStringWithCanonicalMapping
        s = invalid.replace(s, with: "_")
        s = spaces.replace(s, with: " ").trimmed.trim(".", " ")
        s = unders.replace(s, with: "_")
        if s.isBlank || reserved.contains(s.uppercased()) { s = fallback }
        while s.utf8.count > 120 { s.removeLast() }
        return s.trimEnd(".", " ")
    }

    public static func buildOutputName(_ title: String, _ resolutionTag: String, _ timeTag: String, _ ext: String) -> String {
        let base = sanitize(title)
        let h = Rx(#"\d+x(\d+)"#).find(resolutionTag)?[1]
        let res = h != nil ? "\(h!)p" : sanitize(resolutionTag, "Video")
        return "\(base)_\(res)_\(timeTag).\(ext.trimStart("."))"
    }

    /// "ad.mp4" → "ad (2).mp4" …
    public static func uniqueName(_ name: String, _ exists: (String) -> Bool) -> String {
        if !exists(name) { return name }
        let ns = name as NSString
        let ext = ns.pathExtension.isEmpty ? "" : "." + ns.pathExtension
        let stem = ext.isEmpty ? name : String(name.dropLast(ext.count))
        var i = 2
        while exists("\(stem) (\(i))\(ext)") { i += 1 }
        return "\(stem) (\(i))\(ext)"
    }
}

/// Masaüstü `FormatDisplayTitle` / `FormatQualityLabel` / `CalculateRelevance` portları.
public enum Relevance {
    private static let adPatterns = ["/ads/", "/ad/", "doubleclick", "googlesyndication", "preroll", "vast", "trailer", "teaser", "preview", "/promo/"]

    public static func score(_ durationSeconds: Double, _ bandwidthBps: Int64?, _ url: String, _ resolution: String = "", isAdaptive: Bool = true) -> Int {
        var score = 45
        if durationSeconds >= 1800 { score += 35 } else if durationSeconds >= 600 { score += 25 }
        else if durationSeconds >= 120 { score += 10 } else if durationSeconds > 0 { score -= 35 }
        if resolution.contains("2160") || resolution.contains("1080") { score += 15 }
        else if resolution.contains("720") { score += 10 }
        else if resolution.contains("360") || resolution.contains("240") { score -= 10 }
        if (bandwidthBps ?? 0) >= 2_000_000 { score += 10 }
        if isAdaptive { score += 5 }
        if adPatterns.contains(where: { url.containsIC($0) }) { score -= 45 }
        return score.clamped(0, 100)
    }

    private static let seasonEpRe = Rx(#"(?i)(\d+)\.\s*sezon\s*(\d+)\.\s*b[oö]l[uü]m"#)
    private static let noiseRe = Rx(#"(?i)(?<![\p{L}\p{N}])([iİ]zle|türkçe|altyazılı|dublaj|full|hd)(?![\p{L}\p{N}])"#)

    public static func displayTitle(_ raw: String) -> String {
        var s = raw.components(separatedBy: "|")[0].trimmed
        s = seasonEpRe.replace(s) { m in "S" + pad2(Int(m[1]) ?? 0) + "E" + pad2(Int(m[2]) ?? 0) }
        s = noiseRe.replace(s, with: " ")
        s = Rx(#"\s+"#).replace(s, with: " ").trimmed
        return s.isBlank ? "Video" : s
    }

    private static let urlResRe = Rx(#"(?i)(?:^|[/_.-])(2160|1440|1080|720|480|360|240)p?(?:[/_.-]|$)"#)
    private static let generic: Set<String> = ["HLS", "DASH", "MP4", "Auto", ""]

    public static func qualityLabel(_ resolution: String, _ url: String, _ protocolName: String) -> String {
        var res = resolution
        if generic.contains(res), let m = urlResRe.find(Urls.pathOnly(url)) { res = m[1] + "p" }
        let height = Rx(#"\d+x(\d+)"#).find(res)?[1]
        let key = height ?? res
        if key.contains("2160") { return "4K (2160p)" }
        if key.contains("1440") { return "2K (1440p)" }
        if key.contains("1080") { return "1080p Full HD" }
        if key.contains("720") { return "720p HD" }
        if key.contains("480") { return "480p" }
        if key.contains("360") { return "360p" }
        if key.contains("240") { return "240p" }
        if let height { return "\(height)p" }
        if generic.contains(res) { return "Otomatik (\(protocolName.uppercased()))" }
        return res
    }

    public static func estimatedSizeBytes(_ durationSeconds: Double, _ bandwidthBps: Int64?) -> Int64? {
        guard durationSeconds > 0, let b = bandwidthBps, b > 0 else { return nil }
        return Int64(durationSeconds * Double(b) / 8.0)
    }
}

public enum Format {
    public static func bytes(_ b: Int64?) -> String {
        guard let b, b >= 0 else { return "?" }
        let mb = Double(b) / (1024 * 1024)
        if mb >= 1024 { return String(format: "%.2f GB", mb / 1024) }
        if mb >= 1 { return String(format: "%.1f MB", mb) }
        return "\(b / 1024) KB"
    }

    public static func duration(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds > 0 else { return "" }
        let t = Int64(seconds)
        let h = t / 3600, m = (t % 3600) / 60, s = t % 60
        return h > 0 ? "\(h):\(pad2(Int(m))):\(pad2(Int(s)))" : "\(pad2(Int(m))):\(pad2(Int(s)))"
    }
}

/// İki haneli sıfır dolgulu sayı ("7" → "07"); String(format:) tam sayı biçimleri platformlar arasında farklı davranabildiği için.
public func pad2(_ n: Int) -> String { n < 10 && n >= 0 ? "0\(n)" : "\(n)" }
public func padN(_ n: Int64, _ width: Int) -> String { String(n).padStart(width, "0") }
