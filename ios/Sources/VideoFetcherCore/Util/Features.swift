import Foundation

/// Paylaşılan metinden ilk http(s) bağlantısı.
public enum LinkExtractor {
    private static let urlRe = Rx(#"(?i)https?://[^\s<>"'`]+"#)

    public static func firstUrl(_ text: String?) -> String? {
        guard let text, !text.isBlank else { return nil }
        guard let m = urlRe.find(text) else {
            let t = text.trimmed
            return t.contains(" ") ? nil : MediaClassifier.normalizeUserInput(t)
        }
        var u = m.value.trimEnd(".", ",", ";", ":", "!", "?", "»", "”", "’")
        if u.hasSuffix(")") && u.filter({ $0 == "(" }).count < u.filter({ $0 == ")" }).count { u.removeLast() }
        return Urls.hostOf(u) != nil ? u : nil
    }
}

/// Dosya adı şablonu: {başlık}/{title}, {kalite}/{quality}, {tarih}/{date}, {saat}/{time}, {site}/{host}.
public enum FileNameTemplate {
    public static let DEFAULT = "{başlık} [{kalite}]"
    public static let LEGACY_DEFAULT = "{başlık}_{kalite}_{tarih}_{saat}"

    public static func render(_ template: String, title: String, quality: String, host: String?, now: Date = Date()) -> String {
        let df = DateFormatter(); df.locale = Locale(identifier: "en_US_POSIX"); df.timeZone = .current
        df.dateFormat = "yyyy-MM-dd"; let date = df.string(from: now)
        df.dateFormat = "HHmmss"; let time = df.string(from: now)
        let vars: [String: String] = [
            "başlık": title, "baslik": title, "title": title, "kalite": quality, "quality": quality,
            "tarih": date, "date": date, "saat": time, "time": time, "site": host ?? "", "host": host ?? "",
        ]
        let tpl = template.isBlank ? DEFAULT : template
        let raw = Rx(#"\{([^{}]+)\}"#).replace(tpl) { m in vars[m[1].lowercasedTR] ?? m.value }
        let cleaned = Rx("[ \t]{2,}").replace(Rx("_{2,}").replace(raw.replacingOccurrences(of: "[]", with: ""), with: "_"), with: " ").trim("_", "-", " ")
        return FileNames.sanitize(cleaned)
    }

    public static func qualityTag(_ c: MediaCandidate) -> String {
        if c.audioOnly { return "Ses" }
        if let h = Rx(#"\d+x(\d+)"#).find(c.resolution)?[1] { return "\(h)p" }
        return c.resolution.isBlank ? "Video" : c.resolution
    }
}

/// Kalite ön ayarı.
public enum QualityPreset: String, Codable, CaseIterable, Sendable {
    case Ask, Best, P1080, P720, P480, AudioOnly

    public var label: String {
        switch self {
        case .Ask: return "Her seferinde sor"; case .Best: return "En yüksek"; case .P1080: return "1080p"
        case .P720: return "720p"; case .P480: return "480p"; case .AudioOnly: return "Yalnızca ses"
        }
    }
    public var maxHeight: Int? {
        switch self { case .P1080: return 1080; case .P720: return 720; case .P480: return 480; default: return nil }
    }

    public static func height(_ c: MediaCandidate) -> Int? {
        if let h = Rx(#"\d+x(\d+)"#).find(c.resolution).flatMap({ Int($0[1]) }) { return h }
        return Rx(#"(\d{3,4})p"#).find(c.resolution).flatMap { Int($0[1]) }
    }

    /// İndirilebilir adaylardan ön ayarın tavanını aşmayan en yüksek kalite; yoksa en düşük. `.Ask` nil döner.
    public static func pick(_ candidates: [MediaCandidate], _ preset: QualityPreset) -> MediaCandidate? {
        let ok = candidates.filter { $0.unsupportedReason == nil }
        if preset == .Ask || ok.isEmpty { return nil }
        if preset == .AudioOnly { return ok.first { $0.audioOnly } }
        let videos = ok.filter { !$0.audioOnly }.sorted {
            let a = height($0) ?? 0, b = height($1) ?? 0
            return a != b ? a > b : ($0.bandwidthBps ?? 0) > ($1.bandwidthBps ?? 0)
        }
        guard !videos.isEmpty else { return nil }
        guard let cap = preset.maxHeight else { return videos.first }
        return videos.first { let h = height($0) ?? 0; return h >= 1 && h <= cap } ?? videos.last
    }
}

/// "83", "1:23", "01:02:03", "1:23.5" → saniye.
public enum Clock {
    public static func parse(_ s: String?) -> Double? {
        guard let t0 = s?.trimmed.replacingOccurrences(of: ",", with: "."), !t0.isEmpty else { return nil }
        let parts = t0.components(separatedBy: ":")
        if parts.count > 3 || parts.contains(where: { $0.isEmpty }) { return nil }
        var nums: [Double] = []
        for p in parts { guard let d = Double(p) else { return nil }; nums.append(d) }
        if nums.contains(where: { $0 < 0 }) || nums.dropLast().contains(where: { $0.truncatingRemainder(dividingBy: 1) != 0 }) { return nil }
        if parts.count > 1 && nums.dropFirst().contains(where: { $0 >= 60 }) { return nil }
        return nums.reduce(0) { $0 * 60 + $1 }
    }

    public static func format(_ seconds: Double) -> String { Format.duration(seconds).ifBlank("00:00") }
}
