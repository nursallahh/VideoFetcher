import Foundation

/// İnternetten altyazı (VLSub benzeri): addan dizi/film, sezon, bölüm; IMDb kimliği; OpenSubtitles (Stremio v3),
/// SubDL ve Wyzie (kullanıcının kendi anahtarıyla) ve Podnapisi. Zip/gz açılır, cp1254 UTF-8'e çevrilir.
public final class OnlineSubtitles: @unchecked Sendable {
    public struct Query: Equatable, Sendable { public let title: String; public let season: Int?; public let episode: Int?; public var year: Int? = nil }
    public struct Keys: Sendable { public var subdl: String? = nil; public var wyzie: String? = nil; public init(subdl: String? = nil, wyzie: String? = nil) { self.subdl = subdl; self.wyzie = wyzie } }

    public static let UA = "VideoFetcher/0.13 (iOS)"
    private static let keysLock = Locked(Keys())
    /// Ayarlardan güncellenir; uygulamaya anahtar gömülmez, günlüğe yazılmaz.
    public static var keys: Keys { get { keysLock.get } set { keysLock.set(newValue) } }

    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }

    private var uaHeaders: [String: String] { ["User-Agent": Self.UA, "Accept": "application/json"] }

    /// `file` verilirse OpenSubtitles karması da gönderilir (karmayla eşleşenler birebir aynı sürümdür).
    public func search(_ rawTitle: String, lang: String = "tr", limit: Int = 15, file: URL? = nil) async -> [SubtitleTrack] {
        let q = Self.parse(rawTitle)
        if q.title.isBlank { return [] }
        var hash: (String, Int64)? = nil
        if let f = file, FileIO.isFile(f), FileIO.size(f) > 128 * 1024, let h = try? Self.movieHash(f) { hash = (h, FileIO.size(f)) }
        let ids = await imdbIds(q)
        var out: [SubtitleTrack] = []
        for imdb in ids.prefix(2) {
            async let a = stremio(imdb, q, lang, hash)
            async let b = subdl(imdb, q, lang)
            async let c = wyzie(imdb, q, lang)
            out += await a; out += await b; out += await c
            if !out.isEmpty { break }
        }
        out += await podnapisi(q, lang)
        return Array(rank(out.distinctBy { $0.url }, q).prefix(limit))
    }

    /// Yanlış bölümün altyazısı elenir; adında doğru SxxEyy geçenler öne alınır.
    private func rank(_ list: [SubtitleTrack], _ q: Query) -> [SubtitleTrack] {
        guard let qe = q.episode else { return list }
        var scored: [(Int, Int, SubtitleTrack)] = []
        for (i, t) in list.enumerated() {
            let (s, e) = Self.seOf(t.name)
            if let e { if e != qe || (s != nil && q.season != nil && s! != q.season!) { continue }; scored.append((0, i, t)) }
            else { scored.append((1, i, t)) }
        }
        return scored.sorted { $0.0 != $1.0 ? $0.0 < $1.0 : $0.1 < $1.1 }.map { $0.2 }
    }

    /// İndirir; zip/gz açar, kodlamayı çözer.
    public func download(_ track: SubtitleTrack) async throws -> String {
        let wantTag = track.url.substringAfter("#ep=", "")
        let want: (Int?, Int?)? = wantTag.isBlank ? nil : Self.seOf(wantTag)
        let url = track.url.substringBefore("#ep=")
        let r = try await http.open(url, headers: ["User-Agent": Self.UA], method: "GET", range: nil)
        defer { r.close() }
        guard (200...299).contains(r.code) else { throw httpError(r.code, url) }
        let bytes = [UInt8](try await r.readAll(max: 8 << 20))
        let raw: [UInt8]
        if bytes.count >= 2 && bytes[0] == 0x1F && bytes[1] == 0x8B { raw = try Inflate.gunzip(bytes) }
        else if bytes.count >= 2 && bytes[0] == 0x50 && bytes[1] == 0x4B { raw = try Self.unzip(bytes, want) }
        else { raw = bytes }
        return Self.decode(raw, track.language)
    }

    static func unzip(_ bytes: [UInt8], _ want: (Int?, Int?)?) throws -> [UInt8] {
        let we = want?.1, ws = want?.0
        var first: [UInt8]? = nil, firstSub: [UInt8]? = nil
        for e in try Inflate.unzip(bytes) {
            let n = e.name.lowercased()
            let isSub = n.hasSuffix(".srt") || n.hasSuffix(".vtt")
            if isSub, let we {
                let (s, ep) = seOf(e.name)
                if let ep {
                    if ep == we && (s == nil || ws == nil || s == ws) { return e.data }
                    continue
                }
            }
            if isSub && we == nil { return e.data }
            if isSub && firstSub == nil { firstSub = e.data }
            if first == nil { first = e.data }
        }
        guard let r = firstSub ?? first else { throw DownloadError(.Unsupported, "Altyazı arşivi boş") }
        return r
    }

    static let seRe = Rx(#"(?i)S(\d{1,2})[\s:._-]*E(\d{1,3})|(\d+)\.\s*sezon\s*(\d+)\.\s*b[oö]l[uü]m|(\d{1,2})x(\d{1,3})"#)
    static let webRe = Rx(#"(?<![a-z])(web[ .-]?(dl|rip)?|nf|amzn|dsnp|hmax|atvp|hulu|max)(?![a-z])"#)
    static let epOnlyRe = Rx(#"(?i)(\d{1,4})\.\s*b[oö]l[uü]m|b[oö]l[uü]m\s*(\d{1,4})|episode\s*(\d{1,4})"#)
    static let noise = Rx(#"(?i)(?<![\p{L}\p{N}])([iİ]zle|türkçe|altyazılı|altyazi|dublaj|1080p|720p|480p|4k|full|hd|online|tek parça|anime|dizi|film)(?![\p{L}\p{N}])"#)
    static let yearRe = Rx(#"(?<!\d)(19[3-9]\d|20[0-4]\d)(?!\d)"#)

    /// Addaki sezon/bölüm (S01E03, 1x03, "2. Sezon 7. Bölüm").
    public static func seOf(_ name: String) -> (Int?, Int?) {
        guard let m = seRe.find(name) else { return (nil, nil) }
        return (Int(m[1].ifEmpty(m[3]).ifEmpty(m[5])), Int(m[2].ifEmpty(m[4]).ifEmpty(m[6])))
    }

    /// "Dizi Adı 2. Sezon 7. Bölüm İzle | Site" → ("Dizi Adı", 2, 7); yalnız bölüm yazıyorsa sezon 1.
    public static func parse(_ raw: String) -> Query {
        var base = raw.split(any: ["|", "–", "—"])[0]
        var season: Int? = nil, episode: Int? = nil
        if let m = seRe.find(base) {
            season = Int(m[1].ifEmpty(m[3]).ifEmpty(m[5])); episode = Int(m[2].ifEmpty(m[4]).ifEmpty(m[6]))
            base = String(base[..<m.range.lowerBound])
        } else if let m = epOnlyRe.find(base) {
            episode = m.groups.dropFirst().first { !$0.isBlank }.flatMap { Int($0) }
            season = 1
            base = String(base[..<m.range.lowerBound])
        }
        let pieces = base.components(separatedBy: " - ")
        base = (pieces.first { !$0.isBlank } ?? base).ifBlank(base)
        let year = yearRe.find(base).flatMap { Int($0.value) }
        if let year { base = base.replacingOccurrences(of: String(year), with: " ") }
        var clean = noise.replace(base, with: " ")
        clean = Rx(#"[^\p{L}\p{N}' ]"#).replace(clean, with: " ")
        clean = Rx(#"\s+"#).replace(clean, with: " ").trimmed
        return Query(title: clean, season: season, episode: episode, year: year)
    }

    /// Windows-1254 (Türkçe) ve diğer tek baytlık kodlamaları UTF-8'den ayırt eder.
    public static func decode(_ raw: [UInt8], _ lang: String) -> String {
        let b = (raw.count >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF) ? Array(raw[3...]) : raw
        if let s = String(bytes: b, encoding: .utf8) { return s }
        switch lang.lowercased().take(2) {
        case "tr": return decode1254(b)
        case "ru": return String(bytes: b, encoding: .windowsCP1251) ?? String(decoding: b, as: UTF8.self)
        default: return String(bytes: b, encoding: .windowsCP1252) ?? String(bytes: b, encoding: .isoLatin1) ?? ""
        }
    }

    /// cp1254: cp1252'den yalnızca 6 karakterde ayrılır (Ğ ğ İ ı Ş ş); tablo elle uygulanır (her platformda aynı).
    static func decode1254(_ b: [UInt8]) -> String {
        let map: [UInt8: Character] = [0xD0: "Ğ", 0xF0: "ğ", 0xDD: "İ", 0xFD: "ı", 0xDE: "Ş", 0xFE: "ş"]
        var out = ""
        out.reserveCapacity(b.count)
        for x in b {
            if let c = map[x] { out.append(c) }
            else if x < 0x80 { out.append(Character(Unicode.Scalar(x))) }
            else if let s = String(bytes: [x], encoding: .windowsCP1252) { out += s }
            else { out.append(Character(Unicode.Scalar(x))) }
        }
        return out
    }

    /// OpenSubtitles karması: boyut + ilk ve son 64 KB'ın 64 bitlik küçük-sonlu toplamı.
    public static func movieHash(_ f: URL) throws -> String {
        let chunk: Int64 = 65_536
        let len = FileIO.size(f)
        var h = UInt64(bitPattern: len)
        func sum(_ from: Int64) {
            let n = Int(max(0, min(chunk, len - from)))
            let d = [UInt8](FileIO.readRange(f, from, n))
            var i = 0
            while i + 8 <= d.count {
                var v: UInt64 = 0
                for k in 0..<8 { v |= UInt64(d[i + k]) << UInt64(8 * k) }
                h = h &+ v; i += 8
            }
        }
        sum(0); sum(max(0, len - chunk))
        return String(h, radix: 16).padStart(16, "0")
    }

    public static func iso3(_ lang: String) -> String {
        switch lang.lowercased().take(2) {
        case "tr": return "tur"; case "en": return "eng"; case "de": return "ger"; case "fr": return "fre"; case "es": return "spa"
        case "ar": return "ara"; case "ru": return "rus"; case "it": return "ita"; case "pt": return "por"; default: return "eng"
        }
    }

    /// IMDb öneri listesinden en uygun 1–2 kimlik (ad, tür, yıl puanı); olmazsa Cinemeta, sonra TVmaze.
    public func imdbIds(_ q: Query) async -> [String] {
        let slug = Rx("[^a-z0-9 ]").replace(q.title.lowercased(), with: "").trimmed
        let norm = MediaNamer.fold(q.title)
        var scored: [(Int, String)] = []
        if !slug.isBlank, let first = slug.first {
            let d = jList(jMap(await http.json("https://v3.sg.media-imdb.com/suggestion/\(first)/\(urlEncode(slug)).json", uaHeaders))?["d"])
            for (i, any) in d.enumerated() {
                guard let m = jMap(any), let id = jStr(m["id"]), id.hasPrefix("tt") else { continue }
                let l = MediaNamer.fold(jStr(m["l"]) ?? "")
                let qid = jStr(m["qid"]) ?? ""
                let y = jInt(m["y"])
                var sc = 10 - i
                if l == norm || l.removingPrefix("the ") == norm.removingPrefix("the ") { sc += 30 }
                else if l.contains(norm) || norm.contains(l) { sc += 10 }
                let series = qid.hasPrefix("tv") && qid != "tvMovie"
                if q.episode != nil { sc += series ? 20 : -40 } else if !series { sc += 10 }
                if let qy = q.year, let y { sc += y == qy ? 25 : (abs(y - qy) <= 1 ? 10 : -15) }
                scored.append((sc, id))
            }
        }
        let best = scored.enumerated().sorted { $0.element.0 != $1.element.0 ? $0.element.0 > $1.element.0 : $0.offset < $1.offset }.map { $0.element.1 }.distinctBy { $0 }
        if !best.isEmpty { return Array(best.prefix(2)) }
        let type = q.episode != nil ? "series" : "movie"
        let metas = jList(jMap(await http.json("https://v3-cinemeta.strem.io/catalog/\(type)/top/search=\(urlEncode(q.title)).json", uaHeaders))?["metas"])
        let cin = metas.compactMap { any -> (Int, String)? in
            guard let m = jMap(any), let id = jStr(m["imdb_id"]) ?? jStr(m["id"]), id.hasPrefix("tt") else { return nil }
            return (MediaNamer.fold(jStr(m["name"]) ?? "") == norm ? 0 : 1, id)
        }.enumerated().sorted { $0.element.0 != $1.element.0 ? $0.element.0 < $1.element.0 : $0.offset < $1.offset }.map { $0.element.1 }.distinctBy { $0 }
        if !cin.isEmpty { return Array(cin.prefix(2)) }
        let tv = jMap(await http.json("https://api.tvmaze.com/singlesearch/shows?q=\(urlEncode(q.title))", uaHeaders))
        if let imdb = jStr(jMap(tv?["externals"])?["imdb"]), imdb.hasPrefix("tt") { return [imdb] }
        return []
    }

    private func epTag(_ q: Query) -> String {
        guard let e = q.episode else { return "" }
        return "#ep=S" + pad2(q.season ?? 1) + "E" + pad2(e)
    }

    private func subdl(_ imdb: String, _ q: Query, _ lang: String) async -> [SubtitleTrack] {
        guard let key = Self.keys.subdl?.trimmed, !key.isBlank else { return [] }
        var url = "https://api.subdl.com/api/v1/subtitles?api_key=\(urlEncode(key))&imdb_id=\(urlEncode(imdb))&languages=\(urlEncode(lang.uppercased()))&subs_per_page=30"
        url += q.episode != nil ? "&type=tv&season_number=\(q.season ?? 1)&episode_number=\(q.episode!)" : "&type=movie"
        guard let m = jMap(await http.json(url, uaHeaders)) else { return [] }
        let tag = epTag(q)
        let out: [SubtitleTrack] = jList(m["subtitles"]).compactMap { any in
            guard let e = jMap(any), let path = jStr(e["url"]) else { return nil }
            let ep = jInt(e["episode"])
            if let qe = q.episode, let ep, ep != 0, ep != qe, jBool(e["full_season"]) != true { return nil }
            let name = (jStr(e["release_name"]) ?? "").ifBlank(q.title)
            return SubtitleTrack(language: lang, name: "SubDL · \(name.take(60))", url: "https://dl.subdl.com" + (path.hasPrefix("/") ? path : "/" + path) + tag, format: "online")
        }
        return Array(out.prefix(10))
    }

    private func wyzie(_ imdb: String, _ q: Query, _ lang: String) async -> [SubtitleTrack] {
        guard let key = Self.keys.wyzie?.trimmed, !key.isBlank else { return [] }
        var url = "https://sub.wyzie.io/search?id=\(urlEncode(imdb))&language=\(urlEncode(lang))&format=srt&key=\(urlEncode(key))"
        if let e = q.episode { url += "&season=\(q.season ?? 1)&episode=\(e)" }
        let list = jList(await http.json(url, uaHeaders))
        let out: [SubtitleTrack] = list.compactMap { any in
            guard let e = jMap(any), let u = jStr(e["url"]) else { return nil }
            let rel = (jStr(e["release"]) ?? jStr(e["fileName"]) ?? "").ifBlank(q.title)
            let src = jStr(e["source"]) ?? ""
            return SubtitleTrack(language: lang, name: "Wyzie\(src.isBlank ? "" : "/" + src) · \(rel.take(60))", url: u, format: "online")
        }
        return Array(out.prefix(10))
    }

    private func stremio(_ imdb: String, _ q: Query, _ lang: String, _ hash: (String, Int64)?) async -> [SubtitleTrack] {
        let path = (q.season != nil && q.episode != nil) ? "series/\(imdb):\(q.season!):\(q.episode!)" : "movie/\(imdb)"
        let want: Set<String> = [lang.lowercased(), Self.iso3(lang)]
        func list(_ url: String) async -> [[String: Any]] {
            jList(jMap(await http.json(url, uaHeaders))?["subtitles"]).compactMap { jMap($0) }.filter { want.contains((jStr($0["lang"]) ?? "").lowercased()) }
        }
        var byHash: [[String: Any]] = []
        if let hs = hash { byHash = await list("https://opensubtitles-v3.strem.io/subtitles/\(path)/videoHash=\(hs.0)&videoSize=\(hs.1).json") }
        let all = await list("https://opensubtitles-v3.strem.io/subtitles/\(path).json")
        func idOf(_ m: [String: Any]) -> String? { m["id"].map { "\($0)" } }
        let hashIds = Set(byHash.compactMap(idOf))
        let ordered = byHash + webFirst(all.filter { !(idOf($0).map { hashIds.contains($0) } ?? false) })
        let out: [SubtitleTrack] = ordered.compactMap { m in
            guard let url = jStr(m["url"]) else { return nil }
            var fallback: String = q.title
            if let ep = q.episode { fallback += " S" + pad2(q.season ?? 1) + "E" + pad2(ep) }
            let named: String? = jStr(m["subtitleFileName"])?.removingSuffix(".srt").nilIfBlank ?? jStr(m["movieReleaseName"])?.nilIfBlank
            let file: String = named ?? fallback
            let tag = (idOf(m).map { hashIds.contains($0) } ?? false) ? " ✓ birebir" : ""
            return SubtitleTrack(language: lang, name: "OpenSubtitles\(tag) · \(file.take(70))", url: url, format: "online")
        }
        return Array(out.prefix(15))
    }

    private func webFirst(_ l: [[String: Any]]) -> [[String: Any]] {
        l.enumerated().sorted { a, b in
            func key(_ m: [String: Any]) -> Int {
                let n = ((jStr(m["subtitleFileName"]) ?? "") + " " + (jStr(m["releaseFormat"]) ?? "")).lowercased()
                return Self.webRe.contains(n) ? 0 : 1
            }
            let ka = key(a.element), kb = key(b.element)
            return ka != kb ? ka < kb : a.offset < b.offset
        }.map { $0.element }
    }

    private func podnapisi(_ q: Query, _ lang: String) async -> [SubtitleTrack] {
        var url = "https://www.podnapisi.net/subtitles/search/old?sXML=1&sK=\(urlEncode(q.title))&sL=\(urlEncode(lang))"
        if let s = q.season { url += "&sTS=\(s)" }; if let e = q.episode { url += "&sTE=\(e)" }
        guard let r = try? await http.open(url, headers: ["User-Agent": Self.UA], method: "GET", range: nil) else { return [] }
        defer { r.close() }
        guard (200...299).contains(r.code), let d = try? await r.readAll(max: 2 << 20),
              let root = try? XmlElement.parse(String(decoding: d, as: UTF8.self)) else { return [] }
        var out: [(Int, SubtitleTrack)] = []
        for e in root.descendants("subtitle").prefix(15) {
            func t(_ tag: String) -> String { e.descendants(tag).first?.textContent.trimmed ?? "" }
            let pid = t("pid")
            if pid.isBlank { continue }
            let release = t("release").ifBlank(t("title")).ifBlank(q.title)
            out.append((Int(t("downloads")) ?? 0, SubtitleTrack(language: lang, name: "Podnapisi · \(release.take(60))", url: "https://www.podnapisi.net/subtitles/\(pid)/download", format: "online")))
        }
        return Array(out.enumerated().sorted { $0.element.0 != $1.element.0 ? $0.element.0 > $1.element.0 : $0.offset < $1.offset }.map { $0.element.1 }.prefix(10))
    }
}
