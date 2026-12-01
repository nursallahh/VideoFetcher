import Foundation

/// WebVTT/SRT ayrıştırma ve SRT/VTT üretimi (bağımlılıksız).
public enum Subtitles {
    public struct Cue: Hashable, Codable, Sendable {
        public let startMs: Int64
        public let endMs: Int64
        public let text: String
        public init(_ startMs: Int64, _ endMs: Int64, _ text: String) { self.startMs = startMs; self.endMs = endMs; self.text = text }
    }

    static let timeRe = Rx(#"((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})"#)
    static let mpegTsMapRe = Rx(#"X-TIMESTAMP-MAP=.*?MPEGTS:(\d+).*?LOCAL:((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})"#)
    static let blankLineRe = Rx(#"\n\s*\n"#)

    public static func parseTime(_ s: String) -> Int64 {
        let parts = s.replacingOccurrences(of: ",", with: ".").components(separatedBy: ":")
        let (h, m, sec) = parts.count == 3 ? (parts[0], parts[1], parts[2]) : ("0", parts[0], parts.count > 1 ? parts[1] : "0")
        let secParts = sec.components(separatedBy: ".")
        let ms = secParts.count > 1 ? (Int64(secParts[1].padEnd(3, "0").take(3)) ?? 0) : 0
        let hh: Int64 = Int64(h) ?? 0
        let mm: Int64 = Int64(m) ?? 0
        let ss: Int64 = Int64(secParts[0]) ?? 0
        return hh * 3_600_000 + mm * 60_000 + ss * 1000 + ms
    }

    /// Birleştirilmiş WebVTT parçalarında (HLS) her başlığın X-TIMESTAMP-MAP ofseti yalnız o parçaya uygulanır; tekrarlar atılır.
    public static func parse(_ text: String) -> [Cue] {
        var seen = Set<Cue>()
        var out: [Cue] = []
        let normalized = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        var blocks: [String] = []
        var cur = normalized.startIndex
        for m in blankLineRe.findAll(normalized) { blocks.append(String(normalized[cur..<m.range.lowerBound])); cur = m.range.upperBound }
        blocks.append(String(normalized[cur...]))
        var offsetMs: Int64 = 0
        var firstMpegTs: Int64? = nil
        func add(_ lines: [String]) {
            guard let m = timeRe.find(lines[0]) else { return }
            let body = lines.dropFirst().map { stripTags($0) }.joined(separator: "\n").trimmed
            if body.isEmpty { return }
            let s = parseTime(m[1]) + offsetMs, e = parseTime(m[2]) + offsetMs
            if e > s && s >= 0 { let c = Cue(s, e, body); if seen.insert(c).inserted { out.append(c) } }
        }
        for block in blocks {
            let lines = block.components(separatedBy: "\n").map { $0.trimEnd(" ", "\t") }.filter { !$0.isEmpty }
            if lines.isEmpty { continue }
            if lines[0].hasPrefix("WEBVTT") || lines[0].hasPrefix("\u{FEFF}WEBVTT") {
                offsetMs = 0
                if let m = lines.lazy.compactMap({ mpegTsMapRe.find($0) }).first, let mpegTs = Int64(m[1]) {
                    let base = firstMpegTs ?? mpegTs
                    if firstMpegTs == nil { firstMpegTs = mpegTs }
                    offsetMs = (mpegTs - base) / 90 - parseTime(m[2])
                }
                if let idx = lines.firstIndex(where: { timeRe.contains($0) }) { add(Array(lines[idx...])) }
                continue
            }
            if lines[0].hasPrefix("NOTE") || lines[0].hasPrefix("STYLE") || lines[0].hasPrefix("REGION") { continue }
            if let idx = lines.firstIndex(where: { timeRe.contains($0) }) { add(Array(lines[idx...])) }
        }
        return out.enumerated().sorted { $0.element.startMs != $1.element.startMs ? $0.element.startMs < $1.element.startMs : $0.offset < $1.offset }.map { $0.element }
    }

    static let tagRe = Rx(#"</?(?:c|v|lang|ruby|rt)(?:[.\s][^>]*)?>"#)
    static func stripTags(_ s: String) -> String {
        tagRe.replace(s, with: "").replacingOccurrences(of: "&amp;", with: "&").replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">").replacingOccurrences(of: "&nbsp;", with: " ")
    }

    /// Kırpılmış videoya göre işaretleri kaydırır, aralık dışındakileri atar.
    public static func shift(_ cues: [Cue], _ trim: TimeRange) -> [Cue] {
        let start = Int64(trim.startSeconds * 1000)
        let end = trim.endSeconds.map { Int64($0 * 1000) } ?? Int64.max
        return cues.filter { $0.endMs > start && $0.startMs < end }.map { Cue(max(0, $0.startMs - start), min($0.endMs, end) - start, $0.text) }
    }

    /// Zamanlamayı `deltaMs` kadar kaydırır (+ geç, − erken); sıfırın altına düşenler atılır.
    public static func offset(_ cues: [Cue], _ deltaMs: Int64) -> [Cue] {
        if deltaMs == 0 { return cues }
        return cues.compactMap { c in let e = c.endMs + deltaMs; return e <= 0 ? nil : Cue(max(0, c.startMs + deltaMs), e, c.text) }
    }

    static let anyTagRe = Rx("<[^>]+>")
    /// `ms` anında görünen satır(lar).
    public static func at(_ cues: [Cue], _ ms: Int64) -> String? {
        let v = cues.filter { ms >= $0.startMs && ms < $0.endMs }
        return v.isEmpty ? nil : v.map { anyTagRe.replace($0.text, with: "") }.joined(separator: "\n")
    }

    public static func toVtt(_ cues: [Cue]) -> String {
        var s = "WEBVTT\n\n"
        for c in cues { s += fmt(c.startMs, ".") + " --> " + fmt(c.endMs, ".") + "\n" + c.text + "\n\n" }
        return s
    }

    public static func toSrt(_ cues: [Cue]) -> String {
        var s = ""
        for (i, c) in cues.enumerated() { s += "\(i + 1)\n" + fmt(c.startMs, ",") + " --> " + fmt(c.endMs, ",") + "\n" + c.text + "\n\n" }
        return s
    }

    static func fmt(_ ms: Int64, _ sep: String) -> String {
        padN(ms / 3_600_000, 2) + ":" + padN((ms / 60_000) % 60, 2) + ":" + padN((ms / 1000) % 60, 2) + sep + padN(ms % 1000, 3)
    }
}

/// Site içi altyazıyı (.vtt, .srt, data: adresi ya da WebVTT segmentli HLS) indirir.
public final class SubtitleFetcher: @unchecked Sendable {
    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }

    public func fetchText(_ track: SubtitleTrack, _ headers: [String: String]) async throws -> String {
        if track.url.hasPrefix("data:") { return Self.dataText(track.url) }
        switch track.format.lowercased() {
        case "hls": return try await fetchHlsSubtitle(track.url, headers)
        case "online": return try await OnlineSubtitles(http).download(track)
        default: return try await http.fetchText(track.url, headers, maxBytes: 4 << 20)
        }
    }

    public func downloadAsSrt(_ track: SubtitleTrack, _ headers: [String: String], _ out: URL, trim: TimeRange? = nil) async throws {
        var cues = Subtitles.parse(try await fetchText(track, headers))
        if cues.isEmpty { throw DownloadError(.Unsupported, "Altyazı dosyasında okunabilir satır bulunamadı.") }
        if let trim { cues = Subtitles.shift(cues, trim) }
        try FileIO.writeText(out, Subtitles.toSrt(cues))
    }

    /// "data:text/vtt;base64,…" ya da düz metin data: adresi.
    static func dataText(_ url: String) -> String {
        let meta = url.substringAfter("data:").substringBefore(",")
        let body = url.substringAfter(",")
        if meta.hasSuffix(";base64") { return Data(base64Encoded: body).map { String(decoding: $0, as: UTF8.self) } ?? "" }
        return body.removingPercentEncoding ?? body
    }

    private func fetchHlsSubtitle(_ url: String, _ headers: [String: String]) async throws -> String {
        let list = try HlsParser.parse(try await http.fetchText(url, headers), baseUrl: url, pageTitle: "", headers: headers)
        if list.isMaster { throw DownloadError(.Unsupported, "Altyazı listesi beklenirken ana liste geldi") }
        if list.isEncrypted { throw DownloadError(.Drm, "Altyazı akışı şifreli.") }
        if list.segments.count > 5000 { throw DownloadError(.Unsupported, "Çok fazla altyazı segmenti") }
        var parts: [String] = []
        for s in list.segments { parts.append(try await http.fetchText(s.url, headers, maxBytes: 1 << 20)) }
        return parts.joined(separator: "\n\n")
    }
}
