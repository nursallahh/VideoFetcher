import Foundation

/// Kullanıcıya gösterilen kısa adlar ("1080p", "Ses", "HLS → MP4", "Türkçe").
public enum Labels {
    public static func height(_ c: MediaCandidate) -> Int? {
        if c.audioOnly { return nil }
        let q = Relevance.qualityLabel(c.resolution, c.url, c.protocol.rawValue)
        return Rx(#"(\d{3,4})p"#).find(q).flatMap { Int($0[1]) }
    }

    public static func quality(_ c: MediaCandidate) -> String {
        if c.audioOnly { return "Ses" }
        switch height(c) {
        case nil: return "Video"
        case 2160: return "4K"
        case 1440: return "2K"
        case let h?: return "\(h)p"
        }
    }

    /// Çözünürlüğü bilinmeyen birden çok aday boyuta göre "Yüksek / Orta / Düşük" (4+ ise "Seçenek n") adlanır.
    public static func qualities(_ list: [MediaCandidate]) -> [String: String] {
        var out: [String: String] = [:]
        let unknown = list.filter { !$0.audioOnly && height($0) == nil }
            .sorted { ($0.sizeBytes ?? $0.bandwidthBps ?? 0) > ($1.sizeBytes ?? $1.bandwidthBps ?? 0) }
        let names: [String]
        switch unknown.count {
        case 0, 1: names = ["Video"]
        case 2: names = ["Yüksek", "Düşük"]
        case 3: names = ["Yüksek", "Orta", "Düşük"]
        default: names = unknown.indices.map { "Seçenek \($0 + 1)" }
        }
        for (i, c) in unknown.enumerated() { out[c.id] = names[i] }
        for c in list where out[c.id] == nil { out[c.id] = quality(c) }
        return out
    }

    public static func format(_ c: MediaCandidate) -> String {
        if c.audioOnly { return "M4A" }
        if c.protocol == .Hls { return "HLS → MP4" }
        if c.protocol == .Dash { return "DASH → MP4" }
        return Rx(#"(?i)\.(mp4|m4v|webm|mkv|mov|3gp)$"#).find(Urls.pathOnly(c.url)).map { $0[1].uppercased() } ?? "MP4"
    }

    /// Dil kodunun Türkçe adı ("tr" → "Türkçe", "en" → "İngilizce").
    public static func languageName(_ code: String) -> String? {
        let tr = Locale(identifier: "tr_TR")
        guard let n = tr.localizedString(forLanguageCode: code), !n.isBlank, !n.eqIC(code) else {
            // Bazı platformlarda yerel ad verisi eksik olabilir: en sık diller elle.
            switch code { case "tr": return "Türkçe"; case "en": return "İngilizce"; case "de": return "Almanca"
            case "fr": return "Fransızca"; case "es": return "İspanyolca"; case "ar": return "Arapça"; case "ru": return "Rusça"
            case "it": return "İtalyanca"; case "ja": return "Japonca"; case "ko": return "Korece"; default: return nil }
        }
        return n.capitalizedFirstTR
    }

    public static func subtitle(_ t: SubtitleTrack, _ index: Int) -> String {
        let code = t.language.trimmed.lowercased()
        let lang = (code.isBlank || code == "und" || code == "unknown") ? nil : languageName(code)
        let n = t.name.trimmed
        let name: String? = (!n.isBlank && !n.eqIC(code) && !n.eqIC("und") && !(lang.map { n.eqIC($0) } ?? false)) ? n : nil
        if let lang, let name { return "\(lang) · \(name)" }
        if let lang { return lang }
        if let name { return name }
        return "Altyazı \(index + 1)"
    }
}
