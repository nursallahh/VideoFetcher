import Foundation

/// İndirilen videoya anlamlı ad: sayfa başlığı, og:title, h1 ve adresten dizi/film adı, sezon, bölüm; site adı atılır.
/// İsteğe bağlı TVmaze (diziler) ve IMDb (filmler) ile düzeltilir. Çıktı: "Breaking Bad - S02E07 - Negro y Azul", "Inception (2010)".
public enum MediaNamer {
    public struct Name: Equatable, Sendable {
        public var title: String
        public var season: Int?
        public var episode: Int?
        public var year: Int? = nil
        public var episodeTitle: String? = nil
        public init(_ title: String, _ season: Int?, _ episode: Int?, year: Int? = nil, episodeTitle: String? = nil) {
            self.title = title; self.season = season; self.episode = episode; self.year = year; self.episodeTitle = episodeTitle
        }
        public var isSeries: Bool { episode != nil }
        public func display() -> String {
            if let e = episode { return "\(title) - S" + pad2(season ?? 1) + "E" + pad2(e) + (episodeTitle.map { " - \($0)" } ?? "") }
            return title + (year.map { " (\($0))" } ?? "")
        }
        public func folder() -> String? { isSeries ? "\(FileNames.sanitize(title))/Sezon " + pad2(season ?? 1) : nil }
    }

    static let seRe = Rx(#"(?i)S(\d{1,2})\s*[._ ·•:|,/-]?\s*E(\d{1,4})|(\d{1,2})\.?[\s_-]*sezon[\s_-]*(\d{1,4})\.?[\s_-]*b[oö]l[uü]m|(\d{1,2})x(\d{1,4})|sezon[-_ ]?(\d{1,2})[-_ ]+b[oö]l[uü]m[-_ ]?(\d{1,4})|season[-_ ]?(\d{1,2})[-_ ]+episode[-_ ]?(\d{1,4})"#)
    static let epRe = Rx(#"(?i)(\d{1,4})\.?\s*b[oö]l[uü]m|b[oö]l[uü]m[-_ ]?(\d{1,4})|episode[-_ ]?(\d{1,4})|\bep[-_ ]?(\d{1,4})"#)
    static let yearRe = Rx(#"(?<!\d)(19[3-9]\d|20[0-4]\d)(?!\d)"#)
    static let noise = Rx(#"(?i)(?<![\p{L}\p{N}])([iİ]zle|watch|türkçe|altyazılı|altyazili|dublaj|1080p|720p|480p|4k|full|hd|online|tek parça|ücretsiz|free)(?![\p{L}\p{N}])"#)
    static let generic: Set<String> = ["anime", "dizi", "film", "izle", "watch", "video", "player", "embed", "home", "ana sayfa", "anasayfa"]

    static func nonBlank(_ m: RxMatch) -> [String] { m.groups.dropFirst().filter { !$0.isBlank } }

    /// Sayfadan gelen bilgilerden ad tahmini (ağ gerektirmez).
    public static func guess(_ pageTitle: String?, _ ogTitle: String?, _ h1: String?, _ url: String?) -> Name {
        let host = url.flatMap { Urls.hostOf($0) }
        let siteWord = MediaClassifier.siteOf(host)?.substringBefore(".").lowercased()
        let sources = [ogTitle, pageTitle, h1, url.flatMap { slug($0) }].compactMap { $0?.trimmed }.filter { !$0.isBlank }
        let pieces = sources.map { clean($0, siteWord) }.filter { !$0.isBlank }
        var urlSe: (Int, Int)? = nil
        if let u = url.flatMap({ slug($0) }).map({ clean($0, siteWord) }) {
            if let m = seRe.find(u) { let g = nonBlank(m); if g.count >= 2, let a = Int(g[0]), let b = Int(g[1]) { urlSe = (a, b) } }
            else if let m = epRe.find(u), let e = nonBlank(m).first.flatMap({ Int($0) }) { urlSe = (1, e) }
        }
        func fallbackTitle() -> String { pieces.lazy.map { tidy(stripEpisode($0)) }.first { !$0.isBlank } ?? "" }
        for p in pieces {
            if let m = seRe.find(p) {
                let g = nonBlank(m)
                var t = tidy(String(p[..<m.range.lowerBound]))
                if t.isBlank { t = fallbackTitle() }
                if !t.isBlank, g.count >= 2, let s0 = Int(g[0]), let e0 = Int(g[1]) {
                    var (s, e) = (s0, e0)
                    if let u = urlSe, !(u.0 == s0 && u.1 == e0) { (s, e) = u }
                    return Name(titleCase(t), s, e)
                }
            }
        }
        for p in pieces {
            if let m = epRe.find(p), let ep = nonBlank(m).first.flatMap({ Int($0) }) {
                var t = tidy(String(p[..<m.range.lowerBound]))
                if t.isBlank { t = fallbackTitle() }
                if !t.isBlank {
                    var (s, e) = (1, ep)
                    if let u = urlSe, u.1 != ep { (s, e) = u }
                    return Name(titleCase(t), s, e)
                }
            }
        }
        let tidied = pieces.map(tidy).filter { $0.count >= 2 && !generic.contains($0.lowercased()) && !isJunk($0) }
        var best: String? = nil
        var bestScore = Int.min
        for (i, t) in tidied.enumerated() {
            let agree = tidied.enumerated().countWhere { $0.offset != i && similarity(t, $0.element) >= 0.5 }
            let score = agree * 10 + (tidied.count - i)
            if score > bestScore { bestScore = score; best = t }
        }
        let chosen = best ?? pieces.map(tidy).first { $0.count >= 2 } ?? "Video"
        let year = yearRe.find(chosen).flatMap { Int($0.value) }
        let t = year != nil ? tidy(yearRe.replace(chosen, with: " ").replacingOccurrences(of: "()", with: " ")) : chosen
        return Name(titleCase(t.ifBlank(chosen)), nil, nil, year: year)
    }

    /// Kendi ürettiğimiz addan ("Dizi - S01E07 - Ad", "Film (2010)") geri okuma.
    public static func parse(_ display: String) -> Name {
        if let m = seRe.find(display) {
            let g = nonBlank(m)
            let title = tidy(String(display[..<m.range.lowerBound]))
            let epTitle = String(display[m.range.upperBound...]).trimmed.trimStart("-").trimmed.nilIfBlank
            return Name(title.ifBlank("Video"), Int(g[0]), Int(g[1]), episodeTitle: epTitle)
        }
        let year = Rx(#"\((\d{4})\)\s*$"#).find(display).flatMap { Int($0[1]) }
        return Name(Rx(#"\s*\(\d{4}\)\s*$"#).replace(display, with: "").trimmed, nil, nil, year: year)
    }

    static let seSplitRe = Rx(#"(?i)\bS(\d{1,2})\s*[·•:|,/.\-]\s*E(\d{1,4})\b"#)

    static func clean(_ s0: String, _ siteWord: String?) -> String {
        // "S1 · E4" ayraçlarla bölünmesin.
        let s = seSplitRe.replace(s0) { m in "S\(m[1])E\(m[2])" }
        let parts = s.split(any: [" | ", " – ", " — ", " - ", " · ", " :: ", "|"]).map { $0.trimmed }.filter { !$0.isBlank }
        let kept = parts.filter { p in !(siteWord != nil && siteWord!.count >= 3 && p.lowercased().replacingOccurrences(of: " ", with: "").contains(siteWord!)) }
        let pick = kept.first { seRe.contains($0) || epRe.contains($0) } ?? kept.first ?? ""
        return noise.replace(pick, with: " ")
    }

    static let junkRe = Rx(#"(?i)\b(giriş|giris|üye ol|kayıt|yorum|benzer|önerilen|kategori|tür|türler|fragman|reklam|player|oynatıcı|sayfa bulunamadı|404|error|loading|yükleniyor)\b"#)
    static func isJunk(_ s: String) -> Bool { junkRe.contains(s) && s.components(separatedBy: " ").count <= 4 }

    /// Türkçe harfler sadeleştirilmiş, küçük harf, yalnız harf/rakam ve boşluk.
    public static func fold(_ s: String) -> String {
        var x = s.lowercasedTR
        for (a, b) in [("ı", "i"), ("ğ", "g"), ("ü", "u"), ("ş", "s"), ("ö", "o"), ("ç", "c"), ("â", "a"), ("î", "i"), ("û", "u")] {
            x = x.replacingOccurrences(of: a, with: b)
        }
        x = Rx("[^a-z0-9 ]").replace(x, with: " ")
        return Rx(#"\s+"#).replace(x, with: " ").trimmed
    }

    /// Kelime örtüşmesi (Dice): 1 = aynı, 0 = ortak kelime yok.
    public static func similarity(_ a: String, _ b: String) -> Double {
        let x = Set(fold(a).components(separatedBy: " ").filter { !$0.isBlank })
        let y = Set(fold(b).components(separatedBy: " ").filter { !$0.isBlank })
        if x.isEmpty || y.isEmpty { return 0 }
        return 2.0 * Double(x.intersection(y).count) / Double(x.count + y.count)
    }

    static func stripEpisode(_ s: String) -> String { epRe.replace(seRe.replace(s, with: " "), with: " ") }

    static func tidy(_ s: String) -> String {
        var x = Rx(#"[\[\](){}_]"#).replace(s, with: " ")
        x = Rx(#"[^\p{L}\p{N}'&!?.,: ]"#).replace(x, with: " ")
        x = Rx(#"\s+"#).replace(x, with: " ").trimmed
        return x.trim("-", ".", ",", ":", " ")
    }

    /// Adresin son anlamlı parçası: /izle/one-piece-1050-bolum → "one piece 1050 bolum".
    static func slug(_ url: String) -> String? {
        let segs = Urls.pathOnly(url).components(separatedBy: "/").map { $0.contains(".") ? $0.substringBeforeLast(".") : $0 }.filter { !$0.isBlank }
        guard let s = segs.last(where: { seg in seg.contains { $0.isLetter } && !generic.contains(seg.lowercased()) && seg.count > 3 }) else { return nil }
        let dec = s.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? s
        return dec.replacingOccurrences(of: "-", with: " ").replacingOccurrences(of: "_", with: " ")
    }

    static func titleCase(_ s: String) -> String {
        if s.contains(where: { $0.isUppercase }) { return s }
        return s.components(separatedBy: " ").map { $0.capitalizedFirstTR }.joined(separator: " ")
    }

    // MARK: İnternetten düzeltme

    /// TVmaze / IMDb ile resmî ad, yıl ve bölüm adı; ağ hatasında `n` olduğu gibi döner.
    public static func refine(_ http: HttpFetcher, _ n: Name) async -> Name {
        func close(_ found: String) -> Bool { similarity(n.title, found) >= 0.75 || fold(found) == fold(n.title) }
        let h = ["User-Agent": OnlineSubtitles.UA, "Accept": "application/json"]
        if n.isSeries {
            let list = jList(await http.json("https://api.tvmaze.com/search/shows?q=\(urlEncode(n.title))", h))
            guard let show = list.compactMap({ jMap(jMap($0)?["show"]) }).first(where: { close(jStr($0["name"]) ?? "") }) else { return n }
            var out = n
            out.title = jStr(show["name"]) ?? n.title
            out.year = jStr(show["premiered"]).flatMap { Int($0.take(4)) }
            if let id = jInt(show["id"]), let ep = jMap(await http.json("https://api.tvmaze.com/shows/\(id)/episodebynumber?season=\(n.season ?? 1)&number=\(n.episode!)", h)),
               let name = jStr(ep["name"]), !name.isBlank, !Rx(#"(?i)^(episode|bölüm)\s*\d+$"#).contains(name) {
                out.episodeTitle = name
            } else { out.episodeTitle = nil }
            return out
        } else {
            let slug = fold(n.title)
            guard let first = slug.first else { return n }
            let d = jList(jMap(await http.json("https://v3.sg.media-imdb.com/suggestion/\(first)/\(urlEncode(slug)).json", h))?["d"])
            guard let hit = d.compactMap({ jMap($0) }).first(where: {
                (jStr($0["id"])?.hasPrefix("tt") ?? false) && close(jStr($0["l"]) ?? "") && (n.year == nil || jInt($0["y"]) == n.year)
            }) else { return n }
            var out = n
            if let l = jStr(hit["l"]), fold(l) == fold(n.title) { out.title = l }
            out.year = jInt(hit["y"]) ?? n.year
            return out
        }
    }
}
