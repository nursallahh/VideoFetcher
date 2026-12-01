import Foundation

/// Altyazı dili ve "gerçekten altyazı mı" kararları (etiket/adres ipucu, sonra metnin kendisi).
public enum SubtitleLang {
    public static func normalize(_ raw: String?) -> String {
        var s = (raw ?? "").trimmed.lowercased()
        for (a, b) in [("ı", "i"), ("ç", "c"), ("ü", "u"), ("ş", "s"), ("ö", "o"), ("ğ", "g")] { s = s.replacingOccurrences(of: a, with: b) }
        if s.isBlank { return "und" }
        let head = s.substringBefore("-").substringBefore("_")
        if ["tr", "tur", "turkish", "turkce", "turk"].contains(head) || s.hasPrefix("turk") { return "tr" }
        if ["en", "eng", "english", "ingilizce"].contains(head) || s.hasPrefix("english") || s.hasPrefix("ingiliz") { return "en" }
        if ["und", "unknown", "undefined", "mul", "zxx", "altyazi", "subtitle", "subtitles", "default"].contains(head) { return "und" }
        let az = head.allSatisfy { $0 >= "a" && $0 <= "z" }
        if head.count == 2 && az { return head }
        if head.count == 3 && az { return iso3to2[head] ?? "und" }
        return "und"
    }

    static let iso3to2 = ["ger": "de", "deu": "de", "fre": "fr", "fra": "fr", "spa": "es", "ara": "ar", "rus": "ru", "ita": "it",
                          "por": "pt", "jpn": "ja", "kor": "ko", "chi": "zh", "zho": "zh"]

    public static func iso3(_ lang: String) -> String {
        switch lang {
        case "tr": return "tur"; case "en": return "eng"; case "und": return "und"
        default: return iso3to2.first { $0.value == lang }?.key ?? "und"
        }
    }

    static let hintRe = Rx(#"(?i)(?:^|[^a-z])(tr|tur|turkish|turkce|türkçe|en|eng|english|ingilizce)(?:[^a-z]|$)"#)

    public static func fromHints(_ t: SubtitleTrack) -> String {
        let a = normalize(t.language); if a != "und" { return a }
        let b = normalize(t.name); if b != "und" { return b }
        if let m = hintRe.find(t.name) { return normalize(m[1]) }
        if !t.url.hasPrefix("data:"), let m = hintRe.find(Urls.pathOnly(t.url)) { return normalize(m[1]) }
        return "und"
    }

    static let trWords: Set<String> = ["ve", "bir", "bu", "ne", "için", "değil", "ben", "sen", "çok", "mi", "mı", "da", "de", "ama", "şey", "var", "yok",
                                       "evet", "hayır", "neden", "nasıl", "gibi", "olarak", "bana", "seni", "beni", "onu", "şimdi", "tamam"]
    static let enWords: Set<String> = ["the", "you", "and", "is", "to", "what", "that", "it", "of", "i'm", "don't", "are", "this", "have", "not", "we",
                                       "your", "for", "with", "was", "just", "know", "yeah", "okay", "right", "me"]
    static let wordSplit = Rx(#"[^\p{L}']+"#)

    /// Metnin dili: "tr", "en" ya da emin değilse nil.
    public static func detect(_ text: String) -> String? {
        let lower = text.lowercased()
        var words: [String] = []
        var cur = lower.startIndex
        for m in wordSplit.findAll(lower) { let w = String(lower[cur..<m.range.lowerBound]); if !w.isBlank { words.append(w) }; cur = m.range.upperBound }
        let tail = String(lower[cur...]); if !tail.isBlank { words.append(tail) }
        if words.count < 8 { return nil }
        let tr = words.countWhere({ trWords.contains($0) }) + text.countWhere({ "ğşıĞŞİ".contains($0) }) / 2
        let en = words.countWhere({ enWords.contains($0) })
        if tr >= 4 && Double(tr) > Double(en) * 1.5 { return "tr" }
        if en >= 4 && Double(en) > Double(tr) * 1.5 { return "en" }
        return nil
    }

    static let imgRe = Rx(#"\.(jpe?g|png|webp)(\?|#|\s|$)"#)
    /// Önizleme küçük resim listesi (storyboard VTT).
    public static func looksLikeThumbnails(_ text: String) -> Bool {
        let head = text.take(4000).lowercased()
        return head.contains("#xywh=") || imgRe.findAll(head).count >= 3
    }

    static let thumbUrlRe = Rx(#"(?i)(thumb|sprite|storyboard|preview|seek|trickplay|poster)"#)
    public static func isThumbnailUrl(_ url: String) -> Bool { !url.hasPrefix("data:") && thumbUrlRe.contains(Urls.pathOnly(url)) }

    static let segNumRe = Rx(#"\d+(?=[^/\d]*$)"#)
    /// "…/sub_tr_00012.vtt" → "…/sub_tr_#.vtt".
    public static func segmentKey(_ url: String) -> String {
        url.hasPrefix("data:") ? String(url.hashValue) : segNumRe.replace(Urls.pathOnly(url), with: "#")
    }

    /// Küçük resim listeleri ve HLS altyazı segmentleri atılır, aynı adresler birleşir, dil ipucu doldurulur.
    public static func consolidate(_ tracks: [SubtitleTrack]) -> [SubtitleTrack] {
        let unique = tracks.distinctBy { $0.url }.filter { !($0.format != "online" && $0.format != "hls" && isThumbnailUrl($0.url)) }
        var groups: [String: [SubtitleTrack]] = [:]
        for t in unique where t.format == "vtt" || t.format == "srt" { groups[segmentKey(t.url), default: []].append(t) }
        let segments = Set(groups.values.filter { $0.count >= 3 }.flatMap { $0 }.map { $0.url })
        return unique.filter { !segments.contains($0.url) }.map { t in var c = t; c.language = fromHints(t); return c }
    }

    public static func langName(_ lang: String) -> String {
        lang.components(separatedBy: ",").map { $0.trimmed }.filter { !$0.isBlank }.map { l in
            switch l { case "tr": return "Türkçe"; case "en": return "İngilizce"; default: return l.uppercased() }
        }.joined(separator: " / ")
    }
}

/// Oynatıcı altyazıyı yalnızca seçilince yüklüyorsa akış adresinin yanındaki yaygın altyazı yolları denenir
/// (yalnız aynı sunucu, en çok 40 istek; bulunan dosyanın altyazı olduğu ve dili doğrulanır).
public final class SubtitleGuesser: @unchecked Sendable {
    public static let MAX = 40
    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }

    static let names: [String: [String]] = ["tr": ["tr", "tur", "turkish", "turkce", "Turkish", "TR"], "en": ["en", "eng", "english", "English", "EN"]]
    static let videoSeg = Rx(#"(?i)/(episodes?|videos?|movies?|films?|hls|streams?|media|vod|play|series|dizi|bolum)/"#)
    static let quality = Rx(#"(?i)^(\d{3,4}p?|hd|sd|fhd|uhd|high|low|med|medium|video|v\d)$"#)
    static let genericStem: Set<String> = ["index", "master", "play", "playlist", "manifest", "video", "stream", "chunklist", "prog_index", "main"]
    static let srtStart = Rx(#"^\d+\s*\r?\n\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->"#)

    static func looksLikeSubtitle(_ t: String) -> Bool {
        let s = t.trimStart("\u{FEFF}", " ", "\r", "\n", "\r\n")
        return s.hasPrefix("WEBVTT") || srtStart.contains(s.take(300))
    }

    /// `lang` için doğrulanmış ilk altyazı; yoksa nil. Adaylar 8'li gruplar hâlinde, olası sırayla denenir.
    public func find(_ streamUrl: String, _ headers: [String: String], _ lang: String) async -> SubtitleTrack? {
        let urls = Self.candidates(streamUrl, lang)
        if urls.isEmpty { return nil }
        let deadline = nowMs() + 15_000
        var i = 0
        while i < urls.count && nowMs() < deadline {
            let batch = Array(urls[i..<min(i + 8, urls.count)])
            i += 8
            let results: [(Int, SubtitleTrack?)] = await withTaskGroup(of: (Int, SubtitleTrack?).self) { g in
                for (k, u) in batch.enumerated() { g.addTask { (k, await self.check(u, headers, lang)) } }
                var out: [(Int, SubtitleTrack?)] = []
                for await r in g { out.append(r) }
                return out
            }
            if let hit = results.filter({ $0.1 != nil }).min(by: { $0.0 < $1.0 })?.1 { return hit }
        }
        return nil
    }

    private func check(_ u: String, _ headers: [String: String], _ lang: String) async -> SubtitleTrack? {
        guard let text = try? await http.fetchText(u, headers, maxBytes: 4 << 20) else { return nil }
        if !Self.looksLikeSubtitle(text) || SubtitleLang.looksLikeThumbnails(text) { return nil }
        let cues = Subtitles.parse(text)
        if cues.count < 3 { return nil }
        if let d = SubtitleLang.detect(cues.prefix(200).map { $0.text }.joined(separator: " ")), d != lang { return nil }
        return SubtitleTrack(language: lang, name: "Sitenin altyazısı (\(SubtitleLang.langName(lang)))", url: u,
                             format: u.substringBefore("?").endsWithIC(".srt") ? "srt" : "vtt")
    }

    public static func candidates(_ streamUrl: String, _ lang: String) -> [String] {
        guard streamUrl.hasPrefix("http") else { return [] }
        let u = streamUrl.substringBefore("#").substringBefore("?")
        guard let origin = Rx(#"^(https?://[^/]+)"#).find(u)?.value else { return [] }
        let path = u.removingPrefix(origin)
        let dir0 = path.substringBeforeLast("/", "")
        let file = path.substringAfterLast("/")
        let stemRaw = file.substringBeforeLast(".")
        let stem: String? = (!stemRaw.isBlank && !genericStem.contains(stemRaw.lowercased())) ? stemRaw : nil
        var dirs: [String] = []
        func addDir(_ d: String) { if !d.isEmpty && !dirs.contains(d) { dirs.append(d) } }
        addDir(dir0)
        let last = dir0.substringAfterLast("/")
        if quality.matchesWhole(last) { addDir(dir0.substringBeforeLast("/", "")) }
        var swaps: [String] = []
        for d in dirs {
            let withSlash = d + "/"
            for m in videoSeg.findAll(withSlash) {
                for rep in ["subtitles", "subs", "subtitle", "altyazi"] {
                    var s = withSlash; s.replaceSubrange(m.range, with: "/\(rep)/")
                    swaps.append(s.trimEnd("/"))
                }
            }
        }
        let lns = names[lang] ?? [lang]
        var out: [String] = []
        func add(_ s: String) { if !out.contains(s) { out.append(s) } }
        for d in swaps { for n in lns.prefix(3) { add("\(origin)\(d)/\(n).vtt") } }
        for d in dirs { for n in lns.prefix(3) { add("\(origin)\(d)/\(n).vtt"); add("\(origin)\(d)/\(n).srt") } }
        if let s = stem { for d in dirs.prefix(1) { for n in lns.prefix(3) { add("\(origin)\(d)/\(s)_\(n).vtt"); add("\(origin)\(d)/\(s).\(n).vtt"); add("\(origin)\(d)/\(s)-\(n).vtt") } } }
        for d in dirs.prefix(1) { for sub in ["subtitles", "subs"] { for n in lns.prefix(2) { add("\(origin)\(d)/\(sub)/\(n).vtt"); add("\(origin)\(d)/\(sub)/\(n).srt") } } }
        for d in swaps { for n in lns.prefix(2) { add("\(origin)\(d)/\(n).srt") } }
        return Array(out.prefix(MAX))
    }
}
