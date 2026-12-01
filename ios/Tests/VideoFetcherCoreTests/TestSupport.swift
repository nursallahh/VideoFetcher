import Foundation
import XCTest
@testable import VideoFetcherCore

// MARK: - Bellek içi HTTP gövdesi

/// Sahte yanıt gövdesi: parça parça verir; isteğe bağlı bağlantı başına hız sınırı, kesilme ve takılma.
final class MemBody: ByteSource, @unchecked Sendable {
    let data: [UInt8]
    private var pos: Int
    let end: Int
    let step: Int
    let bytesPerSec: Int64
    let cutAt: Int
    let stallAt: Int
    let delayEvery: (Int, Int64)?   // (bayt, ms)
    let onSent: (Int) -> Void
    private let cancelled = AtomicBool()
    private let t0 = nowMs()
    private var sent: Int64 = 0

    init(_ data: [UInt8], _ start: Int, _ end: Int, step: Int = 32 * 1024, bytesPerSec: Int64 = 0, cutAt: Int = .max, stallAt: Int = .max,
         delayEvery: (Int, Int64)? = nil, onSent: @escaping (Int) -> Void = { _ in }) {
        self.data = data; pos = start; self.end = end; self.step = step; self.bytesPerSec = bytesPerSec
        self.cutAt = cutAt; self.stallAt = stallAt; self.delayEvery = delayEvery; self.onSent = onSent
    }

    func read(max: Int) async throws -> Data? {
        if cancelled.value { throw DownloadError(.Network, "bağlantı kesildi") }
        if pos > end { return nil }
        if pos >= stallAt {
            // Bağlantı kapanmadan susar: bekçi kesene ya da görev iptal edilene kadar.
            while !cancelled.value { try await sleepMs(20) }
            throw DownloadError(.Network, "takıldı")
        }
        if pos >= cutAt { throw DownloadError(.Network, "kesildi") }
        var n = Swift.min(max, step, end - pos + 1)
        n = Swift.min(n, Swift.max(1, Swift.min(cutAt, stallAt) - pos))
        if let de = delayEvery, de.0 > 0 { n = Swift.min(n, de.0); try await sleepMs(de.1) }
        let d = Data(data[pos..<(pos + n)])
        pos += n; sent += Int64(n)
        onSent(n)
        if bytesPerSec > 0 {
            let should = sent * 1000 / bytesPerSec
            let el = nowMs() - t0
            if should > el { try await sleepMs(should - el) }
        }
        if cancelled.value { throw DownloadError(.Network, "bağlantı kesildi") }
        return d
    }

    func cancel() { cancelled.set(true) }
}

struct MockRequest { let url: String; let path: String; let method: String; let headers: [String: String]; let range: ClosedRange<Int64>? }

// MARK: - Dosya kökünden servis eden sahte sunucu (Kotlin TestServer karşılığı)

final class MockServer: HttpFetcher, @unchecked Sendable {
    enum Mode { case Range, NoRange, LyingRange, Flaky, Slow }
    let root: URL
    var mode = Mode.Range
    var flakyFailuresPerPath = 1
    var flakyCutBytes = 64 * 1024
    var headMethodAllowed = true
    var slowDelayMs: Int64 = 20
    let requests = AtomicInt()
    let rangeRequests = AtomicInt()
    let bytesServed = AtomicInt64()
    let pathHits = Locked<[String: Int]>([:])
    private let flakyCounts = Locked<[String: Int]>([:])
    /// Belirli yollar için özel yanıt (CDN, JSON API vb.).
    var routes = Locked<[String: (MockRequest) -> HttpResponse?]>([:])
    let base = "http://127.0.0.1:8080"

    init(_ root: URL) { self.root = root }
    func url(_ path: String) -> String { base + "/" + path.trimStart("/") }

    func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        requests.increment()
        guard let comps = URLComponents(string: url) else { throw DownloadError(.InvalidInput, "geçersiz") }
        let path = comps.percentEncodedPath.removingPercentEncoding ?? comps.percentEncodedPath
        pathHits.withLock { $0[path, default: 0] += 1 }
        var h: [String: String] = [:]
        for (k, v) in headers { h[k.lowercased()] = v }
        if let r = range { h["range"] = "bytes=\(r.lowerBound)-\(r.upperBound)" }
        let req = MockRequest(url: url, path: path, method: method, headers: h, range: range)
        if let handler = routes.get[path] ?? routes.get[url], let resp = handler(req) { return resp }
        if path == "/redirect" {
            // URLSession gibi yönlendirme izlenir: son adres finalUrl olur.
            return try await open(self.url("media/big.mp4"), headers: headers, method: method, range: range).redirected(from: url)
        }
        if path == "/page.html" {
            let body = Array("<!doctype html><html><head><title>Sayfa</title></head><body><video src=\"/media/sample.mp4\"></video></body></html>".utf8)
            return HttpResponse(code: 200, headers: ["Content-Type": "text/html; charset=utf-8", "Content-Length": "\(body.count)"], body: MemBody(body, 0, body.count - 1), finalUrl: url)
        }
        let file = root.appendingPathComponent(String(path.dropFirst()))
        guard FileIO.isFile(file), let loaded = loadCached(file) else { return HttpResponse(code: 404, headers: [:], body: MemBody([], 0, -1), finalUrl: url) }
        let bytes = loaded.0, etag = loaded.1
        let ext = file.pathExtension
        let ct: String
        switch ext { case "m3u8": ct = "application/vnd.apple.mpegurl"; case "mpd": ct = "application/dash+xml"; case "mp4", "php": ct = "video/mp4"; case "ts": ct = "video/mp2t"; default: ct = "application/octet-stream" }
        var rh: [String: String] = ["Content-Type": ct, "ETag": etag]
        if mode != .NoRange { rh["Accept-Ranges"] = "bytes" }
        if method == "HEAD" {
            if !headMethodAllowed { return HttpResponse(code: 405, headers: rh, body: nil, finalUrl: url) }
            rh["Content-Length"] = "\(bytes.count)"
            return HttpResponse(code: 200, headers: rh, body: nil, finalUrl: url)
        }
        var start = 0, end = bytes.count - 1, status = 200
        let rangeAllowed = h["if-range"] == nil || h["if-range"] == etag
        if let r = range, rangeAllowed, mode == .Range || mode == .Flaky || mode == .Slow {
            rangeRequests.increment()
            start = Int(r.lowerBound); end = min(Int(r.upperBound), bytes.count - 1)
            status = 206
            rh["Content-Range"] = "bytes \(start)-\(end)/\(bytes.count)"
        }
        rh["Content-Length"] = "\(end - start + 1)"
        var cutAt = Int.max
        if mode == .Flaky {
            let key = "\(path)#\(start)"
            let c = flakyCounts.withLock { m -> Int in m[key, default: 0] += 1; return m[key]! }
            if c <= flakyFailuresPerPath && end - start + 1 > flakyCutBytes { cutAt = start + flakyCutBytes }
        }
        let served = bytesServed
        let body = MemBody(bytes, start, end, step: 64 * 1024, cutAt: cutAt, delayEvery: mode == .Slow ? (16 * 1024, slowDelayMs) : nil, onSent: { served.add(Int64($0)) })
        return HttpResponse(code: status, headers: rh, body: body, finalUrl: url)
    }

    /// ETag özeti içerik değişmedikçe önbellekten verilir: her Range isteğinde tüm dosyayı bayt bayt özetlemek
    /// (özellikle hata ayıklama derlemesinde) testleri sunucu tarafında yavaşlatıyordu. Karşılaştırma stdlib'in
    /// optimize `==`'si ile yapılır, dosya değişirse ETag yeniden hesaplanır.
    private let fileCache = Locked<[String: (bytes: [UInt8], etag: String)]>([:])
    func loadCached(_ file: URL) -> ([UInt8], String)? {
        guard let d = try? Data(contentsOf: file) else { return nil }
        let bytes = [UInt8](d)
        if let c = fileCache.get[file.path], c.bytes == bytes { return (c.bytes, c.etag) }
        let etag = "\"" + String(fnv(bytes), radix: 16) + "\""
        fileCache.withLock { $0[file.path] = (bytes, etag) }
        return (bytes, etag)
    }

    func fnv(_ b: [UInt8]) -> UInt64 { var h: UInt64 = 0xcbf29ce484222325; for x in b { h = (h ^ UInt64(x)) &* 0x100000001b3 }; return h }
}

extension HttpResponse {
    func redirected(from: String) -> HttpResponse { self }
}

/// JSON yanıtı üretir.
func jsonResponse(_ s: String, _ url: String, code: Int = 200) -> HttpResponse {
    let b = Array(s.utf8)
    return HttpResponse(code: code, headers: ["Content-Type": "application/json", "Content-Length": "\(b.count)"], body: MemBody(b, 0, b.count - 1), finalUrl: url)
}
func bytesResponse(_ b: [UInt8], _ url: String, code: Int = 200, type: String = "application/octet-stream") -> HttpResponse {
    HttpResponse(code: code, headers: ["Content-Type": type, "Content-Length": "\(b.count)"], body: MemBody(b, 0, b.count - 1), finalUrl: url)
}

// MARK: - CDN simülatörü (Kotlin CdnSimTests.Cdn karşılığı)

final class Cdn: HttpFetcher, @unchecked Sendable {
    let size: Int
    let data: [UInt8]
    var perConnBytesPerSec: Int64 = 2 * 1024 * 1024
    var maxConcurrent = 1000
    var overLimit = "429"
    var cutProbability = 0.0
    var stallProbability = 0.0
    var expired = AtomicBool()
    var badStart = -1
    let badCount = AtomicInt(0)
    var ignoreRangeUnderLoadProbability = 0.0
    var rotatingEtag = false
    /// Bağlantıyı kabul edip hiç yanıt vermeyen sunucu (tarpit).
    let hangOpen = AtomicBool()
    let active = AtomicInt()
    let peak = AtomicInt()
    let served = AtomicInt64()
    let requests = AtomicInt()
    let url = "http://cdn.test/video.mp4"
    private var rng: UInt64

    init(_ size: Int, seed: UInt64 = 7) {
        self.size = size
        rng = seed &* 0x9E3779B97F4A7C15 | 1
        var x = rng
        var d = [UInt8](repeating: 0, count: size)
        var i = 0
        while i < size { x ^= x << 13; x ^= x >> 7; x ^= x << 17; var v = x; for _ in 0..<8 where i < size { d[i] = UInt8(truncatingIfNeeded: v); v >>= 8; i += 1 } }
        data = d
    }

    private let rngLock = NSLock()
    func rand() -> Double {
        rngLock.lock(); defer { rngLock.unlock() }
        rng ^= rng << 13; rng ^= rng >> 7; rng ^= rng << 17
        return Double(rng % 1_000_000) / 1_000_000
    }

    func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        requests.increment()
        let etag = rotatingEtag ? "\"edge-\(Int(rand() * 3))\"" : "\"stable\""
        var rh: [String: String] = ["Accept-Ranges": "bytes", "ETag": etag, "Content-Type": "video/mp4"]
        if method == "HEAD" { rh["Content-Length"] = "\(size)"; return HttpResponse(code: 200, headers: rh, body: nil, finalUrl: url) }
        if hangOpen.value { while true { try await sleepMs(50) } }
        let now = active.increment()
        peak.max(now)
        func done() { active.decrement() }
        if expired.value { done(); return HttpResponse(code: 403, headers: rh, body: MemBody([], 0, -1), finalUrl: url) }
        if now > maxConcurrent {
            done()
            if overLimit == "reset" { throw DownloadError(.Network, "bağlantı reddedildi") }
            return HttpResponse(code: Int(overLimit) ?? 429, headers: rh, body: MemBody([], 0, -1), finalUrl: url)
        }
        var start = 0, end = size - 1, status = 200
        let ignore = range != nil && rand() < ignoreRangeUnderLoadProbability
        if let r = range, !ignore {
            start = Int(r.lowerBound); end = min(Int(r.upperBound), size - 1); status = 206
            rh["Content-Range"] = "bytes \(start)-\(end)/\(size)"
        }
        if start == badStart && badCount.decrement() >= 0 { done(); throw DownloadError(.Network, "bağlantı kesildi") }
        let len = end - start + 1
        rh["Content-Length"] = "\(len)"
        let cutAt = rand() < cutProbability ? start + Int(rand() * Double(len)) : Int.max
        let stallAt = rand() < stallProbability ? start + Int(rand() * Double(len)) : Int.max
        let served = self.served
        let body = CdnBody(MemBody(data, start, end, step: 32 * 1024, bytesPerSec: perConnBytesPerSec, cutAt: cutAt, stallAt: stallAt,
                                   onSent: { served.add(Int64($0)) }), onClose: done)
        return HttpResponse(code: status, headers: rh, body: body, finalUrl: url)
    }

    /// Bağlantı bitince/kesilince etkin sayısını düşürür.
    final class CdnBody: ByteSource {
        let inner: MemBody; let onClose: () -> Void; private let closed = AtomicBool()
        init(_ i: MemBody, onClose: @escaping () -> Void) { inner = i; self.onClose = onClose }
        func close() { if !closed.value { closed.set(true); onClose() } }
        func read(max: Int) async throws -> Data? {
            do { let d = try await inner.read(max: max); if d == nil { close() }; return d } catch { close(); throw error }
        }
        func cancel() { inner.cancel(); close() }
        deinit { if !closed.value { onClose() } }
    }
}

// MARK: - ffmpeg

enum Ffmpeg {
    static func which(_ name: String) -> String? {
        let env = ProcessInfo.processInfo.environment
        let path = env["PATH"] ?? env["Path"] ?? ""
        #if os(Windows)
        let sep: Character = ";"; let exts = [".exe", ""]
        #else
        let sep: Character = ":"; let exts = [""]
        #endif
        for dir in path.split(separator: sep) {
            for e in exts {
                let p = URL(fileURLWithPath: String(dir)).appendingPathComponent(name + e).path
                if FileManager.default.isExecutableFile(atPath: p) { return p }
            }
        }
        for p in ["/opt/homebrew/bin/\(name)", "/usr/local/bin/\(name)", "/usr/bin/\(name)"] where FileManager.default.isExecutableFile(atPath: p) { return p }
        return nil
    }

    static let ffmpeg = which("ffmpeg")
    static let ffprobe = which("ffprobe")
    static var available: Bool { ffmpeg != nil && ffprobe != nil }

    @discardableResult
    static func exec(_ tool: String, _ args: [String], dir: URL? = nil) throws -> String {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: tool)
        p.arguments = args
        if let dir { p.currentDirectoryURL = dir }
        let pipe = Pipe()
        p.standardOutput = pipe; p.standardError = pipe
        try p.run()
        let out = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        let s = String(decoding: out, as: UTF8.self)
        if p.terminationStatus != 0 { throw DownloadError(.Remux, "\(tool) hata: \(s)") }
        return s
    }

    static func run(_ args: String..., dir: URL? = nil) throws { try run(args, dir: dir) }
    static func run(_ args: [String], dir: URL? = nil) throws {
        guard let f = ffmpeg else { throw XCTSkip("ffmpeg yok") }
        try exec(f, ["-hide_banner", "-loglevel", "error", "-y"] + args, dir: dir)
    }

    struct Probe { let streams: [String]; let duration: Double }

    static func probe(_ f: URL) throws -> Probe {
        guard let fp = ffprobe else { throw XCTSkip("ffprobe yok") }
        let out = try exec(fp, ["-v", "error", "-show_entries", "stream=codec_type,codec_name:format=duration", "-of", "csv=p=0", f.path])
        let lines = out.kLines.map { $0.trimmed }
        let streams = lines.filter { $0.contains(",") && ($0.contains("video") || $0.contains("audio")) }
        let dur = lines.compactMap { Double($0) }.first ?? 0
        return Probe(streams: streams, duration: dur)
    }

    /// ffprobe ile ham çıktı (alt yazı/bölüm denetimleri için).
    static func probeRaw(_ args: [String]) throws -> String {
        guard let fp = ffprobe else { throw XCTSkip("ffprobe yok") }
        return try exec(fp, args)
    }
}

func requireFfmpeg() throws { if !Ffmpeg.available { throw XCTSkip("ffmpeg/ffprobe PATH'te yok; medya testi atlandı") } }

/// Test remuxer'ı: önce uygulamadaki gibi saf Swift TsToMp4; TS değilse (fMP4, tek dosya MP4) ffmpeg `-c copy`.
final class TestRemuxer: Remuxer {
    var supportsSegmentIndex: Bool { true }
    var forceFfmpeg = false
    func remux(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool, trim: TimeRange?, expectedSec: Double?,
               progress: @escaping (Double, String) -> Void) async throws -> RemuxReport {
        if !forceFfmpeg && trim == nil && TsToMp4.canRemux(video, audio) {
            let r = try TsToMp4.remux(video, audio, output, audioOnly: audioOnly) { progress($0, "Hızlı TS→MP4") }
            return RemuxReport(hasVideo: r.hasVideo, hasAudio: r.hasAudio, durationUs: r.durationUs, method: "Hızlı TS→MP4")
        }
        var v = video
        var a = audio
        let tmpDir = output.deletingLastPathComponent()
        if SegmentIndex.isIndex(video) { v = tmpDir.appendingPathComponent("v_mat." + SegmentIndex.containerExt(video)); try SegmentMerger.materialize(video, v) }
        if let au = audio, SegmentIndex.isIndex(au) { a = tmpDir.appendingPathComponent("a_mat." + SegmentIndex.containerExt(au)); try SegmentMerger.materialize(au, a!) }
        var args: [String] = []
        if let t = trim { args += ["-ss", "\(t.startSeconds)"] }
        args += ["-i", v.path]
        if let a { if let t = trim { args += ["-ss", "\(t.startSeconds)"] }; args += ["-i", a.path] }
        if let t = trim, let e = t.endSeconds { args += ["-t", "\(e - t.startSeconds)"] }
        if audioOnly { args += ["-map", a != nil ? "1:a:0" : "0:a:0", "-vn"] }
        else if a != nil { args += ["-map", "0:v:0", "-map", "1:a:0"] }
        else { args += ["-map", "0:v:0?", "-map", "0:a:0?"] }
        args += ["-c", "copy", "-movflags", "+faststart", "-f", "mp4", output.path]
        try Ffmpeg.run(args)
        let pr = try Ffmpeg.probe(output)
        if v != video { FileIO.delete(v) }
        if let a, a != audio { FileIO.delete(a) }
        return RemuxReport(hasVideo: pr.streams.contains { $0.contains("video") }, hasAudio: pr.streams.contains { $0.contains("audio") },
                           durationUs: Int64(pr.duration * 1_000_000), method: "ffmpeg")
    }
}

/// Test görüntü işleyicisi (iOS'taki AVFoundation yerine ffmpeg filtreleri).
final class FfmpegProcessor: VideoProcessor {
    var calls = 0
    var lastCues: [Subtitles.Cue]? = nil
    func process(_ input: URL, _ output: URL, _ effect: VideoEffect, progress: @escaping (Double) -> Void, burnIn: [Subtitles.Cue]?) async throws {
        calls += 1; lastCues = burnIn
        let vf = effect == .Cinema ? "eq=contrast=1.08:saturation=1.15,unsharp=5:5:0.6" : "format=yuv420p"
        try Ffmpeg.run("-i", input.path, "-vf", vf, "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "copy", "-f", "mp4", output.path)
        progress(1)
    }
}

// MARK: - Test medyası (ffmpeg ile bir kez üretilir)

enum Fixtures {
    static let root: URL = {
        let r = FileManager.default.temporaryDirectory.appendingPathComponent("vf-fixtures-swift")
        build(r)
        return r
    }()

    static func randomBytes(_ n: Int, seed: UInt64) -> [UInt8] {
        var x = seed | 1
        var d = [UInt8](repeating: 0, count: n)
        for i in 0..<n { x ^= x << 13; x ^= x >> 7; x ^= x << 17; d[i] = UInt8(truncatingIfNeeded: x) }
        return d
    }

    static func build(_ r: URL) {
        if FileIO.exists(r.appendingPathComponent(".ok4")) { return }
        FileIO.delete(r); FileIO.mkdirs(r)
        let media = r.appendingPathComponent("media"); FileIO.mkdirs(media)
        var big = randomBytes(9 * 1024 * 1024 + 12345, seed: 42)
        let head: [UInt8] = [0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70]
        for i in 0..<8 { big[i] = head[i] }
        try? Data(big).write(to: media.appendingPathComponent("big.mp4"))
        try? Data(big).write(to: media.appendingPathComponent("big_disguised.php"))
        guard Ffmpeg.available else { try? FileIO.writeText(r.appendingPathComponent(".ok4"), "noffmpeg"); return }
        do {
            let src = media.appendingPathComponent("sample.mp4").path
            try Ffmpeg.run("-f", "lavfi", "-i", "testsrc=size=640x360:rate=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                           "-t", "12", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "50", "-c:a", "aac", "-b:a", "96k", src)
            let hls = r.appendingPathComponent("hls"); FileIO.mkdirs(hls.appendingPathComponent("v")); FileIO.mkdirs(hls.appendingPathComponent("a"))
            try Ffmpeg.run("-i", src, "-map", "0:v", "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", "s%03d.ts", "index.m3u8", dir: hls.appendingPathComponent("v"))
            try Ffmpeg.run("-i", src, "-map", "0:a", "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", "s%03d.ts", "index.m3u8", dir: hls.appendingPathComponent("a"))
            try FileIO.writeText(hls.appendingPathComponent("master.m3u8"), """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Türkçe",LANGUAGE="tr",DEFAULT=YES,AUTOSELECT=YES,URI="a/index.m3u8"
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=500000,BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.64001e,mp4a.40.2",AUDIO="aud"
            v/index.m3u8
            """)
            let muxed = r.appendingPathComponent("hlsmuxed"); FileIO.mkdirs(muxed)
            try Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", "s%03d.ts", "index.m3u8", dir: muxed)
            let fake = r.appendingPathComponent("hlsfake"); FileIO.mkdirs(fake)
            let png: [UInt8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A] + [UInt8](repeating: 0, count: 12)
            for f in FileIO.listFiles(muxed) {
                if f.pathExtension == "ts" { try Data(png + [UInt8](try Data(contentsOf: f))).write(to: fake.appendingPathComponent(f.lastPathComponent.replacingOccurrences(of: ".ts", with: ".png"))) }
                else { try FileIO.writeText(fake.appendingPathComponent(f.lastPathComponent), (FileIO.readText(f) ?? "").replacingOccurrences(of: ".ts", with: ".png")) }
            }
            let fmp4 = r.appendingPathComponent("hlsfmp4"); FileIO.mkdirs(fmp4)
            try Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_type", "fmp4",
                           "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", "s%03d.m4s", "index.m3u8", dir: fmp4)
            let br = r.appendingPathComponent("hlsbyterange"); FileIO.mkdirs(br)
            try Ffmpeg.run("-i", src, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_flags", "single_file", "index.m3u8", dir: br)
            FileIO.mkdirs(r.appendingPathComponent("hlsenc"))
            try FileIO.writeText(r.appendingPathComponent("hlsenc/index.m3u8"), "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:2.0,\ns000.ts\n#EXT-X-ENDLIST\n")
            let dash = r.appendingPathComponent("dash"); FileIO.mkdirs(dash)
            try Ffmpeg.run("-i", src, "-map", "0:v", "-c", "copy", "-movflags", "+faststart", dash.appendingPathComponent("video_360.mp4").path)
            try Ffmpeg.run("-i", src, "-map", "0:a", "-c", "copy", "-movflags", "+faststart", dash.appendingPathComponent("audio.mp4").path)
            try FileIO.writeText(dash.appendingPathComponent("manifest.mpd"), """
            <?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <Representation id="v1" bandwidth="800000" width="640" height="360" codecs="avc1.64001e"><BaseURL>video_360.mp4</BaseURL></Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio">
                  <Representation id="a1" bandwidth="96000" codecs="mp4a.40.2"><BaseURL>audio.mp4</BaseURL></Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """)
            for (name, extra) in [("dashtl", ["-use_template", "1", "-use_timeline", "1"]), ("dashnum", ["-use_template", "1", "-use_timeline", "0"]), ("dashlist", ["-use_template", "0"])] {
                let d = r.appendingPathComponent(name); FileIO.mkdirs(d)
                try Ffmpeg.run(["-i", src, "-map", "0:v", "-map", "0:a", "-c", "copy", "-f", "dash", "-seg_duration", "2"] + extra + ["manifest.mpd"], dir: d)
            }
            let subs = r.appendingPathComponent("hlssubs"); FileIO.mkdirs(subs)
            try FileIO.writeText(subs.appendingPathComponent("s0.vtt"), "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n00:00:01.000 --> 00:00:02.500\nMerhaba <b>dünya</b>\n\n00:00:03.000 --> 00:00:04.000\nİkinci satır\n")
            try FileIO.writeText(subs.appendingPathComponent("s1.vtt"), "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:1440000,LOCAL:00:00:00.000\n\n00:00:00.500 --> 00:00:01.500\nÜçüncü\n")
            try FileIO.writeText(subs.appendingPathComponent("tr.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\ns0.vtt\n#EXTINF:6,\ns1.vtt\n#EXT-X-ENDLIST\n")
            try FileIO.writeText(hls.appendingPathComponent("master_subs.m3u8"), (FileIO.readText(hls.appendingPathComponent("master.m3u8")) ?? "")
                .replacingOccurrences(of: "#EXT-X-STREAM-INF:", with: "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Türkçe\",LANGUAGE=\"tr\",URI=\"../hlssubs/tr.m3u8\"\n#EXT-X-STREAM-INF:"))
            try FileIO.writeText(r.appendingPathComponent(".ok4"), "ok")
        } catch {
            print("Fixture hatası: \(error)")
        }
    }
}

func tempDir(_ name: String) -> URL {
    let d = FileManager.default.temporaryDirectory.appendingPathComponent("vf-\(name)-\(Ids.short())")
    FileIO.mkdirs(d); return d
}

func bytesOf(_ u: URL) -> [UInt8] { (try? Data(contentsOf: u)).map { [UInt8]($0) } ?? [] }

/// İlerleme kaydedici (eşzamanlı güvenli).
final class ProgressLog: @unchecked Sendable {
    let items = Locked<[DownloadProgress]>([])
    var listener: ProgressListener { { [items] p in items.withLock { $0.append(p) } } }
    var all: [DownloadProgress] { items.get }
    var bytesMonotonic: Bool { let b = all.map { $0.downloadedBytes }; return zip(b, b.dropFirst()).allSatisfy { $1 >= $0 } }
    var fractionsMonotonic: Bool { let f = all.compactMap { $0.fraction }; return zip(f, f.dropFirst()).allSatisfy { $1 >= $0 - 1e-9 } }
}

/// async testleri için zaman aşımlı bekleme.
func eventually(_ timeoutMs: Int64 = 30_000, _ cond: () -> Bool) async throws {
    let t0 = nowMs()
    while !cond() {
        if nowMs() - t0 > timeoutMs { XCTFail("zaman aşımı"); return }
        try await sleepMs(20)
    }
}

func f1(_ d: Double) -> String { String(format: "%.1f", d) }
func f2(_ d: Double) -> String { String(format: "%.2f", d) }
