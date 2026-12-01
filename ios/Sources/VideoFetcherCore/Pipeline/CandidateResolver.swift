import Foundation

public enum ResolveResult: Sendable {
    case streams([MediaCandidate], warnings: [String])
    case protected(String)
    /// Bağlantı bir web sayfası; medya yakalamak için tarayıcıda açılmalı.
    case webPage(String)
}

/// Masaüstündeki `OnMediaDetected` (HLS/DASH genişletme, DRM engeli, süre ve alaka hesabı) + doğrudan bağlantı analizi.
public final class CandidateResolver: @unchecked Sendable {
    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }

    public func analyzeLink(_ input: String, extraHeaders: [String: String] = [:]) async throws -> ResolveResult {
        guard let url = MediaClassifier.normalizeUserInput(input) else {
            throw DownloadError(.InvalidInput, "Geçerli bir bağlantı girin (ör. https://ornek.com/video.m3u8).")
        }
        if !url.startsWithIC("http") { throw DownloadError(.InvalidInput, "Yalnızca http/https bağlantıları desteklenir.") }
        let last = Urls.pathOnly(url).substringAfterLast("/")
        let title = (last.contains(".") ? last.substringBeforeLast(".") : last).ifBlank(Urls.hostOf(url) ?? "Video")
        let byName = MediaClassifier.classify(url)
        let r = try await http.open(url, headers: extraHeaders, method: "GET", range: 0...4095)
        let head: Data
        do { defer { r.close() }
            guard (200...299).contains(r.code) else { throw httpError(r.code, url) }
            head = try await r.readAll(max: 4096)
        }
        let sniffed = MediaClassifier.sniff(head)
        let size = r.contentRange?.total ?? (r.code == 200 ? r.contentLength : nil)
        let raw = MediaCandidate(id: Ids.short(), url: r.finalUrl, title: Relevance.displayTitle(title), protocol: .DirectFile, headers: extraHeaders, sizeBytes: size)
        if sniffed == .Hls || (byName == .Hls && sniffed != .Html) {
            return try await resolve(raw.with { $0.protocol = .Hls; $0.sizeBytes = nil })
        }
        if sniffed == .Dash || (byName == .Dash && sniffed != .Html) {
            return try await resolve(raw.with { $0.protocol = .Dash; $0.sizeBytes = nil })
        }
        if sniffed == .Mp4 || sniffed == .WebM || r.contentType.startsWithIC("video/") || byName == .DirectFile {
            return try await resolve(raw.with { $0.resolution = "MP4" })
        }
        return .webPage(url)
    }

    public func resolve(_ candidate: MediaCandidate) async throws -> ResolveResult {
        let title = Relevance.displayTitle(candidate.title)
        switch candidate.protocol {
        case .Hls: return try await resolveHls(candidate, title)
        case .Dash: return try await resolveDash(candidate, title)
        case .DirectFile:
            var size = candidate.sizeBytes
            if size == nil { size = try? await RangeDownloader(http).probe(candidate.url, candidate.headers).totalBytes }
            var score = Relevance.score(0, candidate.bandwidthBps, candidate.url, candidate.resolution, isAdaptive: false)
            if (size ?? 0) >= 10 * 1024 * 1024 { score = min(100, score + 10) }
            let c = candidate.with { $0.title = title; $0.sizeBytes = size; $0.relevanceScore = score }
            return .streams([c], warnings: [])
        }
    }

    private func resolveHls(_ c: MediaCandidate, _ title: String) async throws -> ResolveResult {
        let text: String
        if let m = c.prefetchedManifest, HlsParser.looksLikeHls(m) { text = m } else { text = try await http.fetchText(c.url, c.headers) }
        if !HlsParser.looksLikeHls(text) { throw DownloadError(.Unsupported, "Bağlantı geçerli bir HLS (.m3u8) listesi döndürmedi.") }
        let parsed = try HlsParser.parse(text, baseUrl: c.url, pageTitle: title, headers: c.headers)
        if parsed.isEncrypted { return .protected(parsed.keyMethod ?? "HLS-AES") }
        if parsed.isMaster && !parsed.variants.isEmpty {
            var duration = 0.0
            if let t = try? await http.fetchText(parsed.variants[0].url, c.headers),
               let sub = try? HlsParser.parse(t, baseUrl: parsed.variants[0].url, pageTitle: title, headers: c.headers) {
                if sub.isEncrypted { return .protected(sub.keyMethod ?? "HLS-AES") }
                duration = sub.totalDurationSeconds
            }
            let subs = parsed.subtitles.map { SubtitleTrack(language: $0.language, name: $0.name, url: $0.url, format: "hls") } + c.subtitles
            // Boyut: her kalitenin listesinden birkaç parçanın gerçek boyutu ölçülür (BANDWIDTH tepe değerdir, 2–4 kat şişirir).
            let measured = await withTaskGroup(of: (String, Int64?).self) { g -> [String: Int64] in
                for v in parsed.variants.prefix(8) {
                    let http = self.http
                    g.addTask {
                        guard let t = try? await http.fetchText(v.url, c.headers),
                              let p = try? HlsParser.parse(t, baseUrl: v.url, pageTitle: title, headers: c.headers) else { return (v.url, nil) }
                        return (v.url, await Self.measureSize(http, p.segments, c.headers))
                    }
                }
                var out: [String: Int64] = [:]
                for await (u, sz) in g { if let sz { out[u] = sz } }
                return out
            }
            let videos = parsed.variants.map { v in v.with {
                $0.title = title; $0.durationSeconds = duration; $0.masterUrl = c.url; $0.subtitles = subs
                $0.relevanceScore = Relevance.score(duration, v.bandwidthBps, v.url, v.resolution)
                $0.sizeBytes = measured[v.url] ?? Relevance.estimatedSizeBytes(duration, HlsParser.averageBandwidth(text, v.url) ?? v.bandwidthBps)
            } }
            return .streams(videos + [audioOnlyFrom(videos, duration)].compactMap { $0 }, warnings: [])
        }
        let warnings = parsed.isLive ? ["Canlı yayın: yalnızca şu an listede bulunan bölüm indirilir."] : []
        let d = parsed.totalDurationSeconds
        let measured = await Self.measureSize(http, parsed.segments, c.headers)
        let main = c.with {
            $0.title = title; $0.durationSeconds = d; $0.resolution = c.resolution.ifBlank("HLS"); $0.prefetchedManifest = text
            $0.relevanceScore = Relevance.score(d, c.bandwidthBps, c.url, c.resolution)
            $0.sizeBytes = measured ?? Relevance.estimatedSizeBytes(d, c.bandwidthBps)
        }
        return .streams([main] + [audioOnlyFrom([main], d)].compactMap { $0 }, warnings: warnings)
    }

    /// HLS boyutu: bayt aralıklıysa toplam; değilse dağınık 4 parçanın gerçek boyutu (HEAD, olmazsa 1 baytlık aralık isteği)
    /// süreye oranlanır. 4 sn içinde ölçülemezse nil.
    static func measureSize(_ http: HttpFetcher, _ segs: [HlsSegment], _ headers: [String: String]) async -> Int64? {
        guard segs.count >= 2 else { return nil }
        if segs.allSatisfy({ $0.byteRange != nil }) {
            return segs.reduce(Int64(0)) { $0 + Int64($1.byteRange!.count) }
        }
        let n = segs.count
        let picks = Array(Set([min(1, n - 1), n / 3, (2 * n) / 3, max(0, n - 2)])).sorted()
        let total = segs.reduce(0.0) { $0 + $1.durationSeconds }
        let sizes = await withTaskGroup(of: (Int, Int64?).self) { g -> [(Int, Int64)] in
            for i in picks {
                let u = segs[i].url
                g.addTask {
                    let work = Task { () -> Int64? in
                        if let r = try? await http.open(u, headers: headers, method: "HEAD", range: nil) {
                            defer { r.close() }
                            if (200...299).contains(r.code), let l = r.header("content-length").flatMap({ Int64($0) }), l > 0 { return l }
                        }
                        if let r = try? await http.open(u, headers: headers, method: "GET", range: 0...0) {
                            defer { r.close() }
                            if r.code == 206, let cr = r.header("content-range"), let t = Int64(cr.substringAfterLast("/")), t > 0 { return t }
                        }
                        return nil
                    }
                    let timer = Task { try? await sleepMs(4_000); work.cancel() }
                    let v = await work.value
                    timer.cancel()
                    return (i, v)
                }
            }
            var out: [(Int, Int64)] = []
            for await (i, v) in g { if let v { out.append((i, v)) } }
            return out
        }
        guard !sizes.isEmpty, total > 0 else { return nil }
        let bytes = sizes.reduce(Int64(0)) { $0 + $1.1 }
        let secs = sizes.reduce(0.0) { $0 + segs[$1.0].durationSeconds }
        guard secs > 0 else { return nil }
        return Int64(Double(bytes) / secs * total)
    }

    /// Yalnızca ses adayı: ayrı ses grubu varsa yalnız o; yoksa en düşük bant genişlikli video indirilip ses ayıklanır.
    private func audioOnlyFrom(_ videos: [MediaCandidate], _ duration: Double) -> MediaCandidate? {
        guard !videos.isEmpty else { return nil }
        let top = videos.map { $0.relevanceScore }.max()!
        if let withSep = videos.first(where: { $0.separateAudioUrl != nil }) {
            return withSep.with {
                $0.id = Ids.short(); $0.url = withSep.separateAudioUrl!; $0.separateAudioUrl = nil; $0.audioOnly = true
                $0.resolution = "Ses"; $0.videoCodec = "none"; $0.bandwidthBps = 128_000; $0.prefetchedManifest = nil
                $0.sizeBytes = Relevance.estimatedSizeBytes(duration, 128_000); $0.relevanceScore = max(40, top - 1)
            }
        }
        let lowest = videos.min { ($0.bandwidthBps ?? Int64.max) < ($1.bandwidthBps ?? Int64.max) }!
        return lowest.with { $0.id = Ids.short(); $0.audioOnly = true; $0.resolution = "Ses"; $0.videoCodec = "none"; $0.relevanceScore = max(40, top - 1) }
    }

    private func resolveDash(_ c: MediaCandidate, _ title: String) async throws -> ResolveResult {
        let text: String
        if let m = c.prefetchedManifest, m.containsIC("<MPD") { text = m } else { text = try await http.fetchText(c.url, c.headers) }
        let dash: DashManifest
        do { dash = try DashParser.parse(text, baseUrl: c.url) } catch { throw DownloadError(.Unsupported, "DASH (.mpd) listesi okunamadı.", underlying: error) }
        if dash.isDrmProtected { return .protected(dash.drmScheme ?? "DASH-EME") }
        var warnings: [String] = []
        if dash.periodCount > 1 { warnings.append("Bu DASH listesi \(dash.periodCount) bölümden (periyot) oluşuyor; yalnızca ilk bölüm indirilir.") }
        func usable(_ r: DashRepresentation) -> Bool { r.isSingleFile || r.segments != nil }
        let audio = dash.audioTracks.first(where: usable) ?? dash.audioTracks.first
        let videos: [MediaCandidate] = dash.videoTracks.map { v in
            var reason: String? = nil
            if dash.isLive { reason = "Canlı (dinamik) DASH yayınları desteklenmiyor." }
            else if !usable(v) { reason = "Bu DASH akışının segment listesi çözülemedi." }
            else if let a = audio, !usable(a) { reason = "Bu DASH akışının ses segmentleri çözülemedi." }
            return MediaCandidate(id: Ids.short(), url: v.url, title: title, protocol: .Dash, videoCodec: v.codecs, audioCodec: audio?.codecs ?? "none",
                                  resolution: v.resolution, bandwidthBps: v.bandwidthBps, headers: c.headers, durationSeconds: v.durationSeconds,
                                  relevanceScore: Relevance.score(v.durationSeconds, v.bandwidthBps, c.url, v.resolution), separateAudioUrl: audio?.url,
                                  prefetchedManifest: text, masterUrl: c.url, sizeBytes: Relevance.estimatedSizeBytes(v.durationSeconds, v.bandwidthBps),
                                  unsupportedReason: reason, subtitles: (c.subtitles + dash.subtitles).distinctBy { $0.url },
                                  dashVideoRepId: v.id, dashAudioRepId: audio?.id)
        }
        var out = videos
        if let a = audio, usable(a), !dash.isLive {
            out.append(MediaCandidate(id: Ids.short(), url: a.url, title: title, protocol: .Dash, videoCodec: "none", audioCodec: a.codecs, resolution: "Ses",
                                      bandwidthBps: a.bandwidthBps, headers: c.headers, durationSeconds: a.durationSeconds,
                                      relevanceScore: max(40, (videos.map { $0.relevanceScore }.max() ?? 50) - 1), prefetchedManifest: text, masterUrl: c.url,
                                      sizeBytes: Relevance.estimatedSizeBytes(a.durationSeconds, a.bandwidthBps), audioOnly: true, dashAudioRepId: a.id))
        }
        return .streams(out, warnings: warnings)
    }
}

/// Tekilleştirme ve birincil/diğer ayrımı (eşik 40).
public final class CandidateBook {
    public private(set) var primary: [MediaCandidate] = []
    public private(set) var other: [MediaCandidate] = []
    public init() {}

    /// true: liste değişti. Aynı URL'nin "yalnızca ses" hâli ayrı aday sayılır.
    @discardableResult public func add(_ c: MediaCandidate) -> Bool {
        if let i = primary.firstIndex(where: { $0.url == c.url && $0.resolution == "HLS" && c.resolution != "HLS" && !c.audioOnly }) { primary.remove(at: i) }
        func same(_ a: MediaCandidate) -> Bool {
            a.audioOnly == c.audioOnly && (a.url == c.url || (a.protocol == .DirectFile && c.protocol == .DirectFile && Urls.pathOnly(a.url) == Urls.pathOnly(c.url)))
        }
        if primary.contains(where: same) || other.contains(where: same) { return false }
        if c.relevanceScore >= 40 {
            primary.append(c)
            primary = primary.enumerated().sorted { x, y in
                let a = x.element, b = y.element
                if a.audioOnly != b.audioOnly { return !a.audioOnly }
                if a.relevanceScore != b.relevanceScore { return a.relevanceScore > b.relevanceScore }
                if (a.bandwidthBps ?? 0) != (b.bandwidthBps ?? 0) { return (a.bandwidthBps ?? 0) > (b.bandwidthBps ?? 0) }
                return x.offset < y.offset
            }.map { $0.element }
        } else { other.append(c) }
        return true
    }

    public func clear() { primary.removeAll(); other.removeAll() }

    /// Sayfada yakalanan altyazıyı tüm adaylara iliştirir.
    @discardableResult public func attachSubtitle(_ t: SubtitleTrack) -> Bool {
        var changed = false
        for i in primary.indices where !primary[i].subtitles.contains(where: { $0.url == t.url }) { primary[i].subtitles.append(t); changed = true }
        for i in other.indices where !other[i].subtitles.contains(where: { $0.url == t.url }) { other[i].subtitles.append(t); changed = true }
        return changed
    }
}

/// "En hızlı kaynak": her kaynaktan birkaç saniyelik deneme indirmesiyle gerçek hız ölçülür.
public final class SourceRace: @unchecked Sendable {
    public struct Speed: Sendable { public let candidateId: String; public let bytesPerSec: Int64; public let firstByteMs: Int64 }
    let http: HttpFetcher
    public init(_ http: HttpFetcher) { self.http = http }

    public func measure(_ c: MediaCandidate, budgetMs: Int64 = 4_000, maxBytes: Int = 3 << 20) async -> Speed? {
        do {
            var url = c.url
            var range: ClosedRange<Int64> = 0...Int64(maxBytes - 1)
            if c.protocol == .Hls {
                var pl = try HlsParser.parse(try await http.fetchText(c.url, c.headers), baseUrl: c.url, pageTitle: "", headers: c.headers)
                if pl.isMaster, let v = pl.variants.first { pl = try HlsParser.parse(try await http.fetchText(v.url, c.headers), baseUrl: v.url, pageTitle: "", headers: c.headers) }
                guard let seg = pl.segments[safe: min(3, pl.segments.count - 1)] else { return nil }
                url = seg.url
                range = seg.byteRange ?? range
            }
            let t0 = nowMs()
            var first: Int64 = -1
            var got: Int64 = 0
            let r = try await http.open(url, headers: c.headers, method: "GET", range: range)
            defer { r.close() }
            guard (200...299).contains(r.code), let input = r.body else { return nil }
            while got < Int64(maxBytes) && nowMs() - t0 < budgetMs {
                guard let d = try await input.read(max: 64 * 1024) else { break }
                if first < 0 { first = nowMs() - t0 }
                got += Int64(d.count)
            }
            let secs = Double(nowMs() - t0) / 1000
            if got < 64 * 1024 || secs <= 0 { return nil }
            return Speed(candidateId: c.id, bytesPerSec: Int64(Double(got) / secs), firstByteMs: first)
        } catch { return nil }
    }

    /// Hepsini aynı anda ölçer; en hızlıdan yavaşa.
    public func rank(_ list: [MediaCandidate]) async -> [Speed] {
        await withTaskGroup(of: Speed?.self) { g in
            for c in list.prefix(8) { g.addTask { await self.measure(c) } }
            var out: [Speed] = []
            for await s in g { if let s { out.append(s) } }
            return out.sorted { $0.bytesPerSec > $1.bytesPerSec }
        }
    }
}
