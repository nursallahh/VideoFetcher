import Foundation
import VideoFetcherCore

/// Dizi/animede giriş ve jenerik bulucu (Android `IntroAnalyzer` portu). Sıra:
/// 1. AniSkip / SkipDB (kesin zamanlar)  2. Aynı dizinin diğer bölümleriyle ses parmak izi karşılaştırması.
/// Sonuçlar skips.json'a, parmak izleri fp/ klasörüne kaydedilir; MP4'e bölüm işareti yazılır (VLC "sonraki bölüm").
actor IntroAnalyzer {
    struct Entry: Codable { var key: String; var path: String; var series: String; var season: Int?; var episode: Int?; var info: SkipInfo }

    static let shared = IntroAnalyzer()
    private var entries: [String: Entry] = [:]
    private var loaded = false
    private let http = URLSessionFetcher()

    static let extRe = Rx(#"(?i)\.(mp4|m4v|mkv|webm|ts|mov|avi)$"#)
    static func keyOf(_ name: String) -> String { MediaNamer.fold(extRe.replace(name.trimmed, with: "")) }
    static func stripExt(_ name: String) -> String { extRe.replace(name, with: "") }

    private func ensureLoaded() {
        if loaded { return }
        loaded = true
        if let d = StateFile.read("skips.json"), let list = try? JSONDecoder().decode([Entry].self, from: d) {
            for e in list { entries[e.key] = e }
        }
    }
    private func save(_ e: Entry) {
        entries[e.key] = e
        if let d = try? JSONEncoder().encode(Array(entries.values)) { StateFile.write("skips.json", d) }
    }

    private func entryFor(_ file: URL?, _ title: String?) -> Entry? {
        ensureLoaded()
        if let f = file { let rel = Paths.relative(f); if let e = entries.values.first(where: { $0.path == rel }) { return e } }
        if let t = title { return entries[Self.keyOf(t)] }
        return nil
    }

    func lookup(_ file: URL?, _ title: String?) -> SkipInfo? {
        guard let i = entryFor(file, title)?.info, i.hasIntro || i.hasCredits else { return nil }
        return i
    }

    /// Dosyalarım için kısa durum: "Giriş 1:05–2:35 · Jenerik 41:20".
    func describe(_ file: URL) -> String? {
        guard let i = entryFor(file, file.lastPathComponent)?.info else { return nil }
        func t(_ ms: Int64) -> String { "\(ms / 60_000):" + pad2(Int(ms / 1000 % 60)) }
        var parts: [String] = []
        if i.hasIntro { parts.append("Giriş \(t(i.introStartMs!))–\(t(i.introEndMs!))") }
        if let c = i.creditsStartMs { parts.append("Jenerik \(t(c))") }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    static let trustedSources: Set<String> = ["Elle", "Ses parmak izi", "SkipDB", "AniSkip", "IntroDB"]
    /// Dosyanın kendisinden gelen (elle ya da ses ölçümü): veritabanı bunların üzerine yazmaz.
    static let measuredSources: Set<String> = ["Elle", "Ses parmak izi"]

    /// Veritabanı kaydının bu dosyaya uyup uymadığı: giriş ilk %35'te, 5 sn–3 dk; jenerik son %30'da ve süreden önce.
    static func sane(_ i: SkipInfo, _ durMs: Int64) -> SkipInfo? {
        var o = i
        if let a = o.introStartMs, let b = o.introEndMs {
            let len = b - a
            if !(len >= 5_000 && len <= 180_000 && b <= durMs * 35 / 100 && a >= 0) { o.introStartMs = nil; o.introEndMs = nil }
        }
        if let c = o.creditsStartMs, !(c >= durMs * 70 / 100 && c < durMs - 5_000) { o.creditsStartMs = nil; o.creditsEndMs = nil }
        if let r = o.recapEndMs, r > durMs / 4 { o.recapStartMs = nil; o.recapEndMs = nil }
        return o.hasIntro || o.hasCredits ? o : nil
    }

    /// Topluluk veritabanlarından (AniSkip, SkipDB, IntroDB) giriş/jenerik: oynatıcı açılırken çağrılır, sonuç kaydedilir.
    /// Elle işaretlenmiş ya da daha önce veritabanından gelmiş bilgi varsa ağa çıkılmaz (`force` hariç).
    func fetchOnline(_ file: URL, force: Bool = false) async -> SkipInfo? {
        let display = file.lastPathComponent
        let name = MediaNamer.parse(Self.stripExt(display))
        guard let ep = name.episode else { return nil }
        let old = entryFor(file, display)
        if !force, let e = old, Self.trustedSources.contains(e.info.source), e.info.hasIntro || e.info.hasCredits { return e.info }
        let dur = await AudioDecode.durationMs(file)
        guard dur > 60_000, let raw = await SkipSources(http).find(name.title, name.season, ep, dur), let db = Self.sane(raw, dur) else { return nil }
        // Ölçülmüş giriş/jenerik korunur; veritabanı yalnızca eksiği tamamlar.
        var info = old.map { Self.measuredSources.contains($0.info.source) ? $0.info : SkipInfo(source: db.source) } ?? SkipInfo(source: db.source)
        if !info.hasIntro && db.hasIntro { info.introStartMs = db.introStartMs; info.introEndMs = db.introEndMs }
        if !info.hasCredits, let c = db.creditsStartMs { info.creditsStartMs = c; info.creditsEndMs = db.creditsEndMs }
        if info.recapEndMs == nil { info.recapStartMs = db.recapStartMs; info.recapEndMs = db.recapEndMs }
        save(Entry(key: old?.key ?? Self.keyOf(display), path: Paths.relative(file), series: MediaNamer.fold(name.title), season: name.season, episode: ep, info: info))
        await writeChapters(file, info)
        return info
    }

    private func seriesDir(_ series: String) -> URL { Paths.fingerprints.appendingPathComponent(FileNames.sanitize(series).ifBlank("dizi")) }

    /// Oynatıcıdan elle işaretleme: bu bölüme kaydedilir ve aynı dizinin taranmış diğer bölümlerinde aranır.
    func mark(_ file: URL, _ start: Int64, _ end: Int64) async -> Int {
        if end - start < 3_000 { return 0 }
        let display = file.lastPathComponent
        let name = MediaNamer.parse(Self.stripExt(display))
        let key = Self.keyOf(display)
        let series = MediaNamer.fold(name.title)
        let old = entryFor(file, display)
        var info = old?.info ?? SkipInfo(); info.introStartMs = start; info.introEndMs = end; info.source = "Elle"
        save(Entry(key: old?.key ?? key, path: Paths.relative(file), series: series, season: name.season, episode: name.episode, info: info))
        await writeChapters(file, info)
        if !name.isSeries { return 0 }
        let dir = seriesDir(series)
        let myFp = dir.appendingPathComponent(FileNames.sanitize(old?.key ?? key) + ".fp")
        var ref: AudioFingerprint.Print? = EpisodePrints.load(myFp)?.intro.flatMap { slice($0, start, end) }
        if ref == nil { ref = try? await IOSFingerprinter.print(file, fromMs: start, toMs: end) }
        guard let ref else { return 0 }
        let len = end - start
        var applied = 0
        for of in FileIO.listFiles(dir) where of.pathExtension == "fp" && of != myFp {
            guard let other = EpisodePrints.load(of)?.intro else { continue }
            let otherKey = of.deletingPathExtension().lastPathComponent
            guard var oe = entries.values.first(where: { FileNames.sanitize($0.key) == otherKey }) else { continue }
            if oe.info.hasIntro && oe.info.source != "Elle (dizi)" { continue }
            guard let s = IntroDetector.match(ref, other, minMs: Int64(Double(len) * 0.6).clamped(5_000, 60_000), maxMs: len + 10_000) else { continue }
            let bStart = max(0, s.bStartMs - (s.aStartMs - ref.startMs))
            oe.info.introStartMs = bStart; oe.info.introEndMs = bStart + len; oe.info.source = "Elle (dizi)"
            save(oe)
            await writeChapters(Paths.library.appendingPathComponent(oe.path), oe.info)
            applied += 1
        }
        return applied
    }

    private func slice(_ p: AudioFingerprint.Print, _ from: Int64, _ to: Int64) -> AudioFingerprint.Print? {
        let hop = AudioFingerprint.HOP_MS
        let i = Int((from - p.startMs) / hop), j = Int((to - p.startMs) / hop)
        if i < 0 || j > p.size || j - i < 50 { return nil }
        return AudioFingerprint.Print(p.startMs + Int64(i) * hop, Array(p.hashes[i..<j]), Array(p.silent[i..<j]))
    }

    /// İndirme bitince arka planda çağrılır. Dönen: bu bölüm için bulunan noktalar.
    @discardableResult
    func analyze(_ file: URL) async -> SkipInfo? {
        let display = file.lastPathComponent
        let name = MediaNamer.parse(Self.stripExt(display))
        guard name.isSeries, let ep = name.episode else { return nil }
        let key = Self.keyOf(display)
        let series = MediaNamer.fold(name.title)
        let dur = await AudioDecode.durationMs(file)
        if dur <= 60_000 { return nil }
        ensureLoaded()
        if let e = entries[key], e.info.hasIntro { return e.info }

        let online = await SkipSources(http).find(name.title, name.season, ep, dur)
        let (iFrom, iTo) = IntroDetector.introWindow(dur)
        let (cFrom, cTo) = IntroDetector.creditsWindow(dur)
        let introPrint = try? await IOSFingerprinter.print(file, fromMs: iFrom, toMs: iTo)
        let creditsPrint = try? await IOSFingerprinter.print(file, fromMs: cFrom, toMs: cTo)
        let prints = EpisodePrints(dur, introPrint, creditsPrint)
        let dir = seriesDir(series); FileIO.mkdirs(dir)
        let myFp = dir.appendingPathComponent(FileNames.sanitize(key) + ".fp")
        if prints.intro != nil || prints.credits != nil { try? prints.save(myFp) }

        // Öncelik: bu dosyanın sesinden ölçülen (bölümler arası parmak izi) > veritabanı. Veritabanı kaydı başka bir
        // kesimden (özetli, reklamlı, farklı süre) olabilir; yalnızca ölçülemeyen kısmı tamamlar ve akla yatkınsa kullanılır.
        var info = SkipInfo(source: "Ses parmak izi")
        do {
            let others = FileIO.listFiles(dir).filter { $0.pathExtension == "fp" && $0 != myFp }
                .sorted { Self.mtime($0) > Self.mtime($1) }
                .prefix(4)
            for of in others {
                guard let other = EpisodePrints.load(of) else { continue }
                let otherKey = of.deletingPathExtension().lastPathComponent
                var otherEntry = entries.values.first { FileNames.sanitize($0.key) == otherKey }
                if !info.hasIntro, let a = prints.intro, let b = other.intro, let s = IntroDetector.match(a, b) {
                    info.introStartMs = s.aStartMs < 3_000 ? 0 : s.aStartMs; info.introEndMs = s.aEndMs
                    if var o = otherEntry, !o.info.hasIntro {
                        o.info.introStartMs = s.bStartMs < 3_000 ? 0 : s.bStartMs; o.info.introEndMs = s.bEndMs
                        if o.info.source.isBlank { o.info.source = "Ses parmak izi" }
                        otherEntry = o
                    }
                }
                if !info.hasCredits, let a = prints.credits, let b = other.credits, let s = IntroDetector.match(a, b, minMs: 20_000, maxMs: 240_000) {
                    info.creditsStartMs = s.aStartMs
                    info.creditsEndMs = dur - s.aEndMs > 15_000 ? s.aEndMs : nil
                    if var o = otherEntry, !o.info.hasCredits { o.info.creditsStartMs = s.bStartMs; otherEntry = o }
                }
                if let o = otherEntry { save(o); await writeChapters(Paths.library.appendingPathComponent(o.path), o.info) }
                if info.hasIntro && info.hasCredits { break }
            }
        }
        if let o = online.flatMap({ Self.sane($0, dur) }) {
            if !info.hasIntro && o.hasIntro { info.introStartMs = o.introStartMs; info.introEndMs = o.introEndMs; info.source = o.source }
            if !info.hasCredits, let c = o.creditsStartMs { info.creditsStartMs = c; info.creditsEndMs = o.creditsEndMs; if !info.hasIntro { info.source = o.source } }
            if info.recapEndMs == nil { info.recapStartMs = o.recapStartMs; info.recapEndMs = o.recapEndMs }
        }
        save(Entry(key: key, path: Paths.relative(file), series: series, season: name.season, episode: ep, info: info))
        if !info.hasIntro && !info.hasCredits { return nil }
        await writeChapters(file, info)
        return info
    }

    static func mtime(_ u: URL) -> Date {
        let rv = try? u.resourceValues(forKeys: [.contentModificationDateKey])
        return rv?.contentModificationDate ?? .distantPast
    }

    private func writeChapters(_ file: URL, _ info: SkipInfo) async {
        guard FileIO.isFile(file), ["mp4", "m4v", "mov"].contains(file.pathExtension.lowercased()) else { return }
        let dur = await AudioDecode.durationMs(file)
        let ch = info.chapters(dur)
        if dur <= 0 || ch.count < 2 { return }
        _ = try? Mp4SubtitleEmbedder.addChaptersInPlace(file, ch, dur)
    }
}
