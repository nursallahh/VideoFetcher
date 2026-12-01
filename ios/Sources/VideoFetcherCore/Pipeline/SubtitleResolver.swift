import Foundation

/// VLSub benzeri altyazı bulucu. Sıra: 1) sitedeki altyazılar (dil metinden doğrulanır) → yanındaki yaygın yollar,
/// 2) videonun içindeki izler, 3) internet (izin varsa; süre denetimiyle).
public final class SubtitleResolver: @unchecked Sendable {
    public enum Source: Sendable { case Site, Embedded, Online }
    public struct Found: Sendable {
        public let cues: [Subtitles.Cue]
        public let lang: String
        public let source: Source
        public let label: String
    }

    let fetcher: SubtitleFetcher
    let embedded: EmbeddedSubtitleReader?
    let online: OnlineSubtitles
    let guesser: SubtitleGuesser?

    public init(_ fetcher: SubtitleFetcher, _ embedded: EmbeddedSubtitleReader?, _ online: OnlineSubtitles, _ guesser: SubtitleGuesser? = nil) {
        self.fetcher = fetcher; self.embedded = embedded; self.online = online; self.guesser = guesser
    }

    public func resolve(_ c: MediaCandidate, _ file: URL?, _ lang: String, allowOnline: Bool) async -> Found? {
        if let f = await site(c, lang) { return f }
        if let file, let f = await embedded(file, lang) { return f }
        if allowOnline, let f = await online(c.title, file, lang, c.durationSeconds) { return f }
        return nil
    }

    static func textOf(_ cues: [Subtitles.Cue]) -> String { cues.prefix(200).map { $0.text }.joined(separator: " ") }

    public func site(_ c: MediaCandidate, _ lang: String) async -> Found? {
        let tracks = SubtitleLang.consolidate(c.subtitles.filter { $0.format != "online" })
        let ordered = tracks.filter { $0.language == lang } + tracks.filter { $0.language == "und" }
        for t in ordered.prefix(8) {
            guard let text = try? await fetcher.fetchText(t, c.headers) else { continue }
            if SubtitleLang.looksLikeThumbnails(text) { continue }
            let cues = Subtitles.parse(text)
            if cues.count < 3 { continue }
            let detected = SubtitleLang.detect(Self.textOf(cues))
            let ok = t.language == lang ? (detected == nil || detected == lang) : detected == lang
            if ok { return Found(cues: cues, lang: lang, source: .Site, label: "Sitenin altyazısı") }
        }
        if let g = guesser, c.url.hasPrefix("http"), let hit = await g.find(c.url, c.headers, lang),
           let text = try? await fetcher.fetchText(hit, c.headers) {
            let cues = Subtitles.parse(text)
            if cues.count >= 3 { return Found(cues: cues, lang: lang, source: .Site, label: "Sitenin altyazısı") }
        }
        return nil
    }

    public func embedded(_ file: URL, _ lang: String) async -> Found? {
        guard let embedded else { return nil }
        let tracks = await embedded.readTracks(file).filter { $0.1.count >= 3 }
        let pick = tracks.first { SubtitleLang.normalize($0.0) == lang }
            ?? tracks.first { SubtitleLang.normalize($0.0) == "und" && SubtitleLang.detect(Self.textOf($0.1)) == lang }
        guard let pick else { return nil }
        return Found(cues: pick.1, lang: lang, source: .Embedded, label: "Videonun içindeki altyazı")
    }

    public func online(_ title: String, _ file: URL?, _ lang: String, _ durationSec: Double = 0) async -> Found? {
        let hits = await online.search(title, lang: lang, limit: 8, file: file)
        for h in hits.prefix(5) {
            guard let text = try? await online.download(h) else { continue }
            let cues = Subtitles.parse(text)
            if cues.count < 3 { continue }
            if let d = SubtitleLang.detect(Self.textOf(cues)), d != lang { continue }
            if !Self.fitsDuration(cues, durationSec) { continue }
            return Found(cues: cues, lang: lang, source: .Online, label: h.name)
        }
        return nil
    }

    /// Video bitiminden 90 sn'den fazla sonra ya da videonun %55'inden önce biten altyazı yanlış bölüm/yapımdır.
    public static func fitsDuration(_ cues: [Subtitles.Cue], _ durationSec: Double) -> Bool {
        if durationSec < 120 || cues.isEmpty { return true }
        let endSec = Double(cues.map { $0.endMs }.max()!) / 1000
        return endSec <= durationSec + 90 && endSec >= durationSec * 0.55
    }
}

public extension Array where Element == SubtitleTrack {
    /// Sitede istenen dilde (ipucuna göre) altyazı var mı? Ağa çıkmaz.
    func siteHasLanguage(_ lang: String) -> Bool { SubtitleLang.consolidate(self).contains { $0.language == lang } }
}
