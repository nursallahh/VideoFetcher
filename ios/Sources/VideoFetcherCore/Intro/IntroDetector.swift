import Foundation

/// Ses parmak izi (Haitsma–Kalker / Philips; Chromaprint'in temeli). Her 100 ms için 32 bit:
/// 300–2000 Hz arasında 33 logaritmik bandın enerjisi; bit = komşu bant farkının zamana göre artıp azalması.
public final class AudioFingerprint {
    public final class Print {
        public let startMs: Int64
        public let hashes: [UInt32]
        public let silent: [Bool]
        public init(_ startMs: Int64, _ hashes: [UInt32], _ silent: [Bool]) { self.startMs = startMs; self.hashes = hashes; self.silent = silent }
        public var size: Int { hashes.count }
        public var endMs: Int64 { startMs + Int64(size) * HOP_MS }

        func write(_ w: inout ByteWriter) {
            w.u64(startMs); w.u32(size)
            for h in hashes { w.u32(Int(h)) }
            var bits = [UInt8](repeating: 0, count: (size + 7) / 8)
            for (i, b) in silent.enumerated() where b { bits[i / 8] |= UInt8(1 << (i % 8)) }
            w.put(bits)
        }
        static func read(_ a: [UInt8], _ p: inout Int) throws -> Print {
            guard p + 12 <= a.count else { throw DownloadError(.Unsupported, "bozuk parmak izi") }
            let start = be64(a, p); p += 8
            let n = Int(be32(a, p)); p += 4
            guard n >= 0 && n <= 200_000 && p + n * 4 + (n + 7) / 8 <= a.count else { throw DownloadError(.Unsupported, "bozuk parmak izi") }
            var h = [UInt32](repeating: 0, count: n)
            for i in 0..<n { h[i] = UInt32(truncatingIfNeeded: be32(a, p)); p += 4 }
            let nb = (n + 7) / 8
            let bits = Array(a[p..<(p + nb)]); p += nb
            return Print(start, h, (0..<n).map { (bits[$0 / 8] >> UInt8($0 % 8)) & 1 == 1 })
        }
    }

    public static let RATE = 11_000
    public static let HOP = 1_100
    public static let HOP_MS: Int64 = 100
    public static let N = 2048
    static let BANDS = 33
    static let window: [Float] = (0..<N).map { Float(0.5 - 0.5 * cos(2 * Double.pi * Double($0) / Double(N - 1))) }
    static let edges: [Int] = (0...BANDS).map { b in
        let f = exp(log(300.0) + (log(2000.0) - log(300.0)) * Double(b) / Double(BANDS))
        return Int(f * Double(N) / Double(RATE)).clamped(1, N / 2 - 1)
    }
    static let cosT: [Float] = (0..<(N / 2)).map { Float(cos(2 * Double.pi * Double($0) / Double(N))) }
    static let sinT: [Float] = (0..<(N / 2)).map { Float(-sin(2 * Double.pi * Double($0) / Double(N))) }
    static let rev: [Int] = {
        let bits = N.trailingZeroBitCount
        return (0..<N).map { i in
            var r = 0, x = i
            for _ in 0..<bits { r = (r << 1) | (x & 1); x >>= 1 }
            return r
        }
    }()

    private let inRate: Int
    private let channels: Int
    private var ring = [Float](repeating: 0, count: N)
    private var filled = 0
    private var sinceHop = 0
    private var acc = 0.0, accN = 0
    private var phase: Int64 = 0
    private var startMs: Int64 = -1
    private var hashes: [UInt32] = []
    private var silent: [Bool] = []
    private var prev: [Float]? = nil
    private var re = [Float](repeating: 0, count: N)
    private var im = [Float](repeating: 0, count: N)

    public init(inRate: Int, channels: Int) { self.inRate = inRate; self.channels = max(1, channels); hashes.reserveCapacity(4096); silent.reserveCapacity(4096) }

    /// `n` örnek (kanallar iç içe), ilk örneğin zamanı `ptsUs`.
    public func feed(_ pcm: UnsafeBufferPointer<Int16>, _ n: Int, _ ptsUs: Int64) {
        if startMs < 0 { startMs = ptsUs / 1000 }
        var i = 0
        while i + channels <= n {
            var m = 0.0
            for c in 0..<channels { m += Double(pcm[i + c]) }
            acc += m / Double(channels) / 32768.0; accN += 1
            i += channels
            phase += Int64(Self.RATE)
            if phase >= Int64(inRate) { phase -= Int64(inRate); push(Float(acc / Double(accN))); acc = 0; accN = 0 }
        }
    }
    public func feed(_ pcm: [Int16], _ n: Int, _ ptsUs: Int64) { pcm.withUnsafeBufferPointer { feed($0, n, ptsUs) } }

    private func push(_ x: Float) {
        ring[filled % Self.N] = x
        filled += 1
        if filled < Self.N { return }
        sinceHop += 1
        if sinceHop < Self.HOP && !hashes.isEmpty { return }
        sinceHop = 0
        frame()
    }

    private func frame() {
        let N = Self.N
        var energy = 0.0
        for k in 0..<N {
            let v = ring[(filled - N + k) % N]
            energy += Double(v * v)
            re[Self.rev[k]] = v * Self.window[k]; im[Self.rev[k]] = 0
        }
        fft()
        var e = [Float](repeating: 0, count: Self.BANDS)
        for b in 0..<Self.BANDS {
            var s: Float = 0
            let hi = max(Self.edges[b] + 1, Self.edges[b + 1])
            for k in Self.edges[b]..<hi { s += re[k] * re[k] + im[k] * im[k] }
            e[b] = s
        }
        let rms = (energy / Double(N)).squareRoot()
        var h: UInt32 = 0
        if let p = prev {
            for m in 0..<32 where (e[m] - e[m + 1]) - (p[m] - p[m + 1]) > 0 { h |= (1 << UInt32(m)) }
        }
        prev = e
        hashes.append(h)
        silent.append(rms < 0.003)
    }

    private func fft() {
        let N = Self.N
        var len = 2
        while len <= N {
            let half = len / 2, step = N / len
            var i = 0
            while i < N {
                for j in 0..<half {
                    let wr = Self.cosT[j * step], wi = Self.sinT[j * step]
                    let a = i + j, b = a + half
                    let tr = re[b] * wr - im[b] * wi, ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
                i += len
            }
            len *= 2
        }
    }

    /// İlk çerçeve ilk N örneğin sonunda biter: başlangıç pencere ortasına göre düzeltilir.
    public func result() -> Print { Print(max(0, startMs) + Int64(Self.N) * 1000 / Int64(Self.RATE) / 2, hashes, silent) }
}

/// Bölümler arası tekrar eden sesi bulur (Jellyfin Intro Skipper yöntemi): en uzun kesintisiz eşleşme bölgesi.
public enum IntroDetector {
    public struct Segment: Equatable, Sendable {
        public let aStartMs: Int64, aEndMs: Int64, bStartMs: Int64, bEndMs: Int64
        public var lengthMs: Int64 { aEndMs - aStartMs }
    }

    public static func match(_ a: AudioFingerprint.Print, _ b: AudioFingerprint.Print, minMs: Int64 = 15_000, maxMs: Int64 = 150_000,
                             maxBits: Int = 10, maxGapMs: Int64 = 3_500) -> Segment? {
        let ha = a.hashes, hb = b.hashes, sa = a.silent, sb = b.silent
        let na = ha.count, nb = hb.count
        let hop = AudioFingerprint.HOP_MS
        let minF = Int(minMs / hop), maxF = Int(maxMs / hop), gap = Int(maxGapMs / hop)
        if na < minF || nb < minF { return nil }
        var bestScore = 0, bestI = -1, bestLen = 0, bestShift = 0
        ha.withUnsafeBufferPointer { ha in hb.withUnsafeBufferPointer { hb in
            for shift in -(nb - minF)...(na - minF) {
                let iFrom = max(0, shift), iTo = min(na, nb + shift)
                if iTo - iFrom < minF { continue }
                var runStart = -1, last = -1, hits = 0
                func close() {
                    if runStart >= 0 {
                        let len = last - runStart + 1
                        if len >= minF && len <= maxF && hits * 100 >= len * 35 && hits > bestScore {
                            bestScore = hits; bestI = runStart; bestLen = len; bestShift = shift
                        }
                    }
                }
                var i = iFrom
                while i < iTo {
                    let j = i - shift
                    if !sa[i] && !sb[j] && (ha[i] ^ hb[j]).nonzeroBitCount <= maxBits {
                        if runStart < 0 || i - last > gap { close(); runStart = i; hits = 0 }
                        last = i; hits += 1
                    }
                    i += 1
                }
                close()
            }
        } }
        if bestI < 0 { return nil }
        // Kenar kırpma: koşu, aradaki boşluk toleransı yüzünden ortak olmayan bölgeye (ör. konuşmadaki rastgele
        // eşleşmelere) taşabilir. Uçlardan, 2 sn'lik pencerede eşleşme yoğunluğu %50'nin altında kaldıkça kırp.
        let shiftB = bestShift
        func hit(_ i: Int) -> Bool {
            let j = i - shiftB
            return j >= 0 && j < nb && !sa[i] && !sb[j] && (ha[i] ^ hb[j]).nonzeroBitCount <= maxBits
        }
        let win = max(1, Int(2_000 / hop))
        func dense(_ from: Int, _ to: Int) -> Bool {   // [from, to)
            let lo = max(from, bestI), hi = min(to, bestI + bestLen)
            if hi <= lo { return false }
            var h = 0
            for i in lo..<hi where hit(i) { h += 1 }
            return h * 2 >= (hi - lo)
        }
        var s0 = bestI, e0 = bestI + bestLen
        while e0 - s0 > minF && !(hit(s0) && dense(s0, s0 + win)) { s0 += 1 }
        while e0 - s0 > minF && !(hit(e0 - 1) && dense(e0 - win, e0)) { e0 -= 1 }
        bestI = s0; bestLen = e0 - s0
        let aS = a.startMs + Int64(bestI) * hop, aE = aS + Int64(bestLen) * hop
        let bS = b.startMs + Int64(bestI - bestShift) * hop
        return Segment(aStartMs: aS, aEndMs: aE, bStartMs: bS, bEndMs: bS + Int64(bestLen) * hop)
    }

    /// Giriş: ilk 10 dk (en çok sürenin %35'i); jenerik: son 6 dk (en az sürenin %60'ından sonra).
    public static func introWindow(_ durationMs: Int64) -> (Int64, Int64) { (0, max(60_000, min(10 * 60_000, Int64(Double(durationMs) * 0.35)))) }
    public static func creditsWindow(_ durationMs: Int64) -> (Int64, Int64) { (max(Int64(Double(durationMs) * 0.6), durationMs - 6 * 60_000), durationMs) }
}

/// Bir bölümün saklanan parmak izleri.
public struct EpisodePrints {
    public let durationMs: Int64
    public let intro: AudioFingerprint.Print?
    public let credits: AudioFingerprint.Print?
    public init(_ d: Int64, _ i: AudioFingerprint.Print?, _ c: AudioFingerprint.Print?) { durationMs = d; intro = i; credits = c }

    public func save(_ f: URL) throws {
        FileIO.mkdirs(f.deletingLastPathComponent())
        var w = ByteWriter()
        w.u32(1); w.u64(durationMs)
        w.u8(intro != nil ? 1 : 0); intro?.write(&w)
        w.u8(credits != nil ? 1 : 0); credits?.write(&w)
        try Data(w.bytes).write(to: f, options: .atomic)
    }

    public static func load(_ f: URL) -> EpisodePrints? {
        guard let d = try? Data(contentsOf: f) else { return nil }
        let a = [UInt8](d)
        guard a.count >= 13, be32(a, 0) == 1 else { return nil }
        var p = 4
        let dur = be64(a, p); p += 8
        do {
            var intro: AudioFingerprint.Print? = nil, credits: AudioFingerprint.Print? = nil
            if a[p] == 1 { p += 1; intro = try AudioFingerprint.Print.read(a, &p) } else { p += 1 }
            guard p < a.count else { return EpisodePrints(dur, intro, nil) }
            if a[p] == 1 { p += 1; credits = try AudioFingerprint.Print.read(a, &p) }
            return EpisodePrints(dur, intro, credits)
        } catch { return nil }
    }
}

/// Bir bölümün atlanacak bölgeleri (ms) ve kaynağı ("AniSkip", "SkipDB", "Ses parmak izi", "Altyazı").
public struct SkipInfo: Codable, Equatable, Sendable {
    public var introStartMs: Int64? = nil, introEndMs: Int64? = nil
    public var creditsStartMs: Int64? = nil, creditsEndMs: Int64? = nil
    public var recapStartMs: Int64? = nil, recapEndMs: Int64? = nil
    public var source: String = ""
    public init(introStartMs: Int64? = nil, introEndMs: Int64? = nil, creditsStartMs: Int64? = nil, creditsEndMs: Int64? = nil,
                recapStartMs: Int64? = nil, recapEndMs: Int64? = nil, source: String = "") {
        self.introStartMs = introStartMs; self.introEndMs = introEndMs; self.creditsStartMs = creditsStartMs; self.creditsEndMs = creditsEndMs
        self.recapStartMs = recapStartMs; self.recapEndMs = recapEndMs; self.source = source
    }
    public var hasIntro: Bool { if let s = introStartMs, let e = introEndMs { return e > s }; return false }
    public var hasCredits: Bool { creditsStartMs != nil }

    /// Oynatıcılar için bölüm listesi (VLC "sonraki bölüm" ile atlar).
    public func chapters(_ durationMs: Int64) -> [(Int64, String)] {
        var out: [(Int64, String)] = [(0, "Başlangıç")]
        if let rs = recapStartMs, let re = recapEndMs { out.append((rs, "Önceki bölümlerde")); out.append((re, "Bölüm")) }
        if hasIntro { out.append((introStartMs!, "Giriş")); out.append((introEndMs!, "Bölüm")) }
        if let c = creditsStartMs { out.append((c, "Jenerik")) }
        if let ce = creditsEndMs, ce < durationMs - 5_000 { out.append((ce, "Sahne sonu")) }
        let sorted = out.enumerated().sorted { $0.element.0 != $1.element.0 ? $0.element.0 < $1.element.0 : $0.offset < $1.offset }.map { $0.element }
        var result: [(Int64, String)] = []
        for c in sorted.distinctBy({ $0.0 }) where c.0 < durationMs {
            if let l = result.last, l.1 == c.1 { continue }
            result.append(c)
        }
        return result
    }
}

/// Topluluk veritabanları: AniSkip (anime; MAL kimliği Jikan ile) ve SkipDB (diziler; IMDb + sezon + bölüm + süre).
/// Ad birebir tutmazsa sonuç kullanılmaz.
public final class SkipSources: @unchecked Sendable {
    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }
    private let h = ["User-Agent": OnlineSubtitles.UA, "Accept": "application/json"]

    /// Sıra: AniSkip (anime) → SkipDB → IntroDB. IMDb kimliği bir kez bulunur. İlk girişli sonuç döner;
    /// yalnız jenerik bulan kaynak varsa diğerinin girişiyle birleştirilir.
    public func find(_ title: String, _ season: Int?, _ episode: Int, _ durationMs: Int64) async -> SkipInfo? {
        if let a = await aniSkip(title, season, episode, durationMs), a.hasIntro { return a }
        guard let imdb = await OnlineSubtitles(http).imdbIds(OnlineSubtitles.Query(title: title, season: season ?? 1, episode: episode)).first else { return nil }
        var best: SkipInfo? = nil
        for src in [0, 1] {
            let r = src == 0 ? await skipDb(imdb: imdb, season ?? 1, episode, durationMs) : await introDb(imdb: imdb, season ?? 1, episode)
            guard let r else { continue }
            if r.hasIntro {
                var out = r
                if !out.hasCredits, let c = best?.creditsStartMs { out.creditsStartMs = c; out.creditsEndMs = best?.creditsEndMs }
                return out
            }
            if best == nil { best = r }
        }
        return best
    }

    public func aniSkip(_ title: String, _ season: Int?, _ episode: Int, _ durationMs: Int64) async -> SkipInfo? {
        var queries: [String] = []
        if let s = season, s > 1 { queries.append("\(title) Season \(s)"); queries.append("\(title) \(s)") }
        queries.append(title)
        for q in queries {
            guard let mal = await malId(q) else { continue }
            let url = "https://api.aniskip.com/v2/skip-times/\(mal)/\(episode)?types[]=op&types[]=ed&types[]=recap&types[]=mixed-op&types[]=mixed-ed&episodeLength=\(durationMs / 1000)"
            guard let m = jMap(await http.json(url, h)), jBool(m["found"]) == true else { continue }
            var info = SkipInfo(source: "AniSkip")
            for r in jList(m["results"]).compactMap({ jMap($0) }) {
                guard let iv = jMap(r["interval"]), let s0 = jNum(iv["startTime"]), let e0 = jNum(iv["endTime"]) else { continue }
                let s = Int64(s0 * 1000), e = Int64(e0 * 1000)
                switch jStr(r["skipType"]) {
                case "op", "mixed-op": if info.introStartMs == nil { info.introStartMs = s; info.introEndMs = e }
                case "ed", "mixed-ed": if info.creditsStartMs == nil { info.creditsStartMs = s; info.creditsEndMs = e }
                case "recap": info.recapStartMs = s; info.recapEndMs = e
                default: break
                }
            }
            if info.hasIntro || info.hasCredits { return info }
        }
        return nil
    }

    private func malId(_ q: String) async -> Int? {
        let want = MediaNamer.fold(q)
        let data = jList(jMap(await http.json("https://api.jikan.moe/v4/anime?q=\(urlEncode(q))&limit=8", h))?["data"])
        for any in data {
            guard let a = jMap(any) else { continue }
            var names: [String] = []
            if let t = jStr(a["title"]) { names.append(t) }
            if let t = jStr(a["title_english"]) { names.append(t) }
            names += jList(a["titles"]).compactMap { jStr(jMap($0)?["title"]) }
            names += jList(a["title_synonyms"]).compactMap { jStr($0) }
            if names.contains(where: { MediaNamer.fold($0) == want }) { return jInt(a["mal_id"]) }
        }
        return nil
    }

    public func skipDb(_ title: String, _ season: Int, _ episode: Int, _ durationMs: Int64) async -> SkipInfo? {
        guard let imdb = await OnlineSubtitles(http).imdbIds(OnlineSubtitles.Query(title: title, season: season, episode: episode)).first else { return nil }
        return await skipDb(imdb: imdb, season, episode, durationMs)
    }

    public func skipDb(imdb: String, _ season: Int, _ episode: Int, _ durationMs: Int64) async -> SkipInfo? {
        guard let m = jMap(await http.json("https://api.skipdb.tv/api/segments?imdb_id=\(imdb)&season=\(season)&episode=\(episode)&duration=\(durationMs / 1000)", h)),
              let seg = jMap(m["segments"]) else { return nil }
        func range(_ k: String) -> (Int64, Int64)? {
            guard let x = jMap(seg[k]), let s = jInt64(x["start_ms"]), let e = jInt64(x["end_ms"]), e > s else { return nil }
            return (s, e)
        }
        let intro = range("intro"), recap = range("recap"), credits = range("credits") ?? range("outro")
        if intro == nil && credits == nil { return nil }
        return SkipInfo(introStartMs: intro?.0, introEndMs: intro?.1, creditsStartMs: credits?.0, creditsEndMs: credits?.1,
                        recapStartMs: recap?.0, recapEndMs: recap?.1, source: "SkipDB")
    }

    /// IntroDB (introdb.app): anonim okuma; `GET /segments?imdb_id&season&episode`. Alanlar saniye (`start_sec`/`end_sec`)
    /// ya da milisaniye (`start_ms`/`end_ms`) olabilir; giriş, özet ve bitiş (outro/credits) okunur.
    public func introDb(imdb: String, _ season: Int, _ episode: Int) async -> SkipInfo? {
        guard let m = jMap(await http.json("https://api.introdb.app/segments?imdb_id=\(imdb)&season=\(season)&episode=\(episode)", h)) else { return nil }
        return Self.parseIntroDb(m)
    }

    static func parseIntroDb(_ m: [String: Any]) -> SkipInfo? {
        let root = jMap(m["segments"]) ?? m
        func ms(_ x: [String: Any], _ base: String) -> Int64? {
            if let v = jInt64(x[base + "_ms"]) { return v }
            if let v = jNum(x[base + "_sec"]) { return Int64(v * 1000) }
            if let v = jNum(x[base]) { return Int64(v * 1000) }
            return nil
        }
        func range(_ keys: [String]) -> (Int64, Int64)? {
            for k in keys {
                let any = root[k]
                guard let x = jMap(any) ?? jList(any).compactMap({ jMap($0) }).first else { continue }
                let s: Int64 = ms(x, "start") ?? 0
                guard let e = ms(x, "end"), e > s else { continue }
                return (s, e)
            }
            return nil
        }
        let intro = range(["intro", "opening"]), recap = range(["recap"]), credits = range(["outro", "credits", "ending"])
        if intro == nil && credits == nil { return nil }
        return SkipInfo(introStartMs: intro?.0, introEndMs: intro?.1, creditsStartMs: credits?.0, creditsEndMs: credits?.1,
                        recapStartMs: recap?.0, recapEndMs: recap?.1, source: "IntroDB")
    }
}
