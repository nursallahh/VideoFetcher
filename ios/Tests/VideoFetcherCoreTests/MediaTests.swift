import XCTest
@testable import VideoFetcherCore

/// Tohumlu rastgele sayı (Java Random benzeri) + Gauss.
struct Rng {
    var s: UInt64
    init(_ seed: UInt64) { s = (seed ^ 0x5DEECE66D) & ((1 << 48) - 1) }
    mutating func next(_ bits: Int) -> Int { s = (s &* 0x5DEECE66D &+ 0xB) & ((1 << 48) - 1); return Int(s >> UInt64(48 - bits)) }
    mutating func nextInt(_ n: Int) -> Int { Int(Double(next(31)) / Double(1 << 31) * Double(n)) }
    mutating func nextDouble() -> Double { Double((next(26) << 27) + next(27)) / Double(1 << 53) }
    private var spare: Double? = nil
    mutating func nextGaussian() -> Double {
        if let v = spare { spare = nil; return v }
        var u = 0.0, v = 0.0, q = 0.0
        repeat { u = 2 * nextDouble() - 1; v = 2 * nextDouble() - 1; q = u * u + v * v } while q >= 1 || q == 0
        let m = (-2 * log(q) / q).squareRoot()
        spare = v * m; return u * m
    }
}

/// Android `TsToMp4Tests` ve `IntroTests` karşılıkları: ffmpeg'in ürettiği gerçek TS/ses; çıktılar ffprobe ile doğrulanır.
final class MediaTests: XCTestCase {
    var dir: URL!
    override func setUp() { dir = tempDir("media") }
    override func tearDown() { FileIO.delete(dir) }

    @discardableResult
    func ff(_ args: [String]) throws -> String { try Ffmpeg.exec(Ffmpeg.ffmpeg!, ["-y", "-v", "error"] + args) }
    func fp(_ args: [String]) throws -> String { try Ffmpeg.probeRaw(args).trimmed }

    func makeTs(_ name: String, _ sec: Int, offsetSec: Int = 10, extra: [String] = []) throws -> URL {
        let f = dir.appendingPathComponent(name)
        try ff(["-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "\(sec)", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "2", "-g", "50", "-c:a", "aac", "-b:a", "96k",
                "-output_ts_offset", "\(offsetSec)"] + extra + ["-f", "mpegts", f.path])
        return f
    }
    func probe(_ f: URL, _ entry: String, _ stream: String = "v:0") throws -> String {
        try fp(["-v", "error", "-select_streams", stream, "-show_entries", entry, "-of", "csv=p=0", f.path])
    }
    func durationSec(_ f: URL) throws -> Double { Double(try fp(["-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", f.path])) ?? -1 }
    func decodeErrors(_ f: URL) throws -> String {
        let p = Process(); p.executableURL = URL(fileURLWithPath: Ffmpeg.ffmpeg!)
        p.arguments = ["-v", "error", "-i", f.path, "-f", "null", "-"]
        let pipe = Pipe(); p.standardOutput = pipe; p.standardError = pipe
        try p.run(); let d = pipe.fileHandleForReading.readDataToEndOfFile(); p.waitUntilExit()
        return String(decoding: d, as: UTF8.self).trimmed
    }
    func frames(_ f: URL, _ s: String = "v:0") throws -> Int {
        Int(try fp(["-v", "error", "-count_packets", "-select_streams", s, "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", f.path])
            .kLines.first { !$0.isBlank }!.trimmed) ?? -1
    }

    // MARK: TsToMp4

    func testSingleTsH264Aac() throws {
        try requireFfmpeg()
        let ts = try makeTs("a.ts", 20)
        XCTAssertTrue(TsToMp4.isTs(ts))
        let out = dir.appendingPathComponent("a.mp4")
        let r = try TsToMp4.remux(ts, nil, out)
        XCTAssertTrue(r.hasVideo && r.hasAudio)
        XCTAssertEqual(640, r.width); XCTAssertEqual(360, r.height)
        XCTAssertEqual("h264,640,360", try probe(out, "stream=codec_name,width,height"))
        XCTAssertEqual("aac,48000,1", try probe(out, "stream=codec_name,sample_rate,channels", "a:0"))
        XCTAssertEqual(500, try frames(out))
        XCTAssertEqual(try frames(ts, "a:0"), try frames(out, "a:0"))
        XCTAssertEqual(20.0, try durationSec(out), accuracy: 0.15)
        XCTAssertEqual("", try decodeErrors(out))
        let firstPts = Double(try fp(["-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts_time", "-read_intervals", "%+#1", "-of", "csv=p=0", out.path])
            .kLines.first!.substringBefore(",")) ?? -1
        XCTAssertEqual(0.0, firstPts, accuracy: 0.05)
    }

    func testSegmentIndexWithFakeHeadersAndDiscontinuity() throws {
        try requireFfmpeg()
        let a = try makeTs("s1.ts", 6, offsetSec: 10)
        let b = try makeTs("s2.ts", 6, offsetSec: 10)
        let c = try makeTs("s3.ts", 6, offsetSec: 500)
        let png: [UInt8] = [0x89, 0x50, 0x4E, 0x47] + [UInt8](repeating: 7, count: 120)
        let idx = dir.appendingPathComponent("video_merged.ts.vfcat")
        var lines: [String] = []
        for s in [a, b, c] {
            let disguised = dir.appendingPathComponent(s.lastPathComponent + ".img")
            try Data(png + bytesOf(s)).write(to: disguised)
            lines.append("\(disguised.path)\t\(png.count)\t\(FileIO.size(s))")
        }
        try FileIO.writeText(idx, lines.joined(separator: "\n"))
        XCTAssertTrue(TsToMp4.isTs(idx))
        let out = dir.appendingPathComponent("seg.mp4")
        let r = try TsToMp4.remux(idx, nil, out)
        XCTAssertTrue(r.hasVideo && r.hasAudio)
        XCTAssertEqual(450, try frames(out))
        XCTAssertEqual(18.0, try durationSec(out), accuracy: 0.3)
        XCTAssertEqual("", try decodeErrors(out))
    }

    func testSeparateAudioTsAndAudioOnly() throws {
        try requireFfmpeg()
        let av = try makeTs("av.ts", 12)
        let v = dir.appendingPathComponent("v.ts"); try ff(["-i", av.path, "-map", "0:v", "-c", "copy", "-f", "mpegts", v.path])
        let a = dir.appendingPathComponent("a.ts"); try ff(["-i", av.path, "-map", "0:a", "-c", "copy", "-f", "mpegts", a.path])
        let out = dir.appendingPathComponent("sep.mp4")
        let r = try TsToMp4.remux(v, a, out)
        XCTAssertTrue(r.hasVideo && r.hasAudio)
        XCTAssertEqual(300, try frames(out))
        XCTAssertEqual(12.0, try durationSec(out), accuracy: 0.15)
        XCTAssertEqual("", try decodeErrors(out))
        let m4a = dir.appendingPathComponent("x.m4a")
        let ra = try TsToMp4.remux(av, nil, m4a, audioOnly: true)
        XCTAssertFalse(ra.hasVideo); XCTAssertTrue(ra.hasAudio)
        XCTAssertEqual(12.0, try durationSec(m4a), accuracy: 0.15)
    }

    func testHevcIsRejectedForFallback() throws {
        try requireFfmpeg()
        let f = dir.appendingPathComponent("h.ts")
        do { try ff(["-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25", "-t", "2", "-c:v", "libx265", "-preset", "ultrafast", "-f", "mpegts", f.path]) }
        catch { throw XCTSkip("libx265 yok") }
        XCTAssertThrowsError(try TsToMp4.remux(f, nil, dir.appendingPathComponent("h.mp4"))) { XCTAssertTrue($0 is TsToMp4.Unsupported, "\($0)") }
    }

    func testSpeedLargeFile() throws {
        try requireFfmpeg()
        let ts = try makeTs("big.ts", 120, extra: ["-b:v", "6M"])
        let out = dir.appendingPathComponent("big.mp4")
        let t0 = nowMs()
        let r = try TsToMp4.remux(ts, nil, out)
        let ms = max(1, nowMs() - t0)
        let mb = Double(FileIO.size(ts)) / 1e6
        print("TsToMp4: \(Int(mb)) MB → \(ms) ms (\(Int(mb / (Double(ms) / 1000))) MB/sn)")
        XCTAssertTrue(r.hasVideo)
        XCTAssertEqual(120.0, try durationSec(out), accuracy: 0.2)
        XCTAssertEqual("", try decodeErrors(out))
    }

    // MARK: Giriş algılama (IntroTests)

    let rate = 44_100

    func music(_ sec: Double, _ seed: UInt64) -> [Float] {
        var r = Rng(seed)
        let n = Int(sec * Double(rate)); var out = [Float](repeating: 0, count: n)
        let beat = rate / 4
        var note = 220.0
        for i in 0..<n {
            if i % beat == 0 { note = 220.0 * pow(2.0, Double(r.nextInt(24)) / 12.0) }
            let t = Double(i) / Double(rate)
            let env = 1.0 - Double(i % beat) / Double(beat)
            out[i] = Float(0.3 * sin(2 * .pi * note * t) * env + 0.15 * sin(2 * .pi * note * 1.5 * t) + 0.08 * sin(2 * .pi * note * 2.01 * t) * env)
        }
        return out
    }

    func speech(_ sec: Double, _ seed: UInt64) -> [Float] {
        var r = Rng(seed)
        let n = Int(sec * Double(rate)); var out = [Float](repeating: 0, count: n)
        var i = 0
        while i < n {
            let len = rate / 5 + r.nextInt(rate)
            let f = 120.0 + Double(r.nextInt(250))
            let amp = r.nextInt(4) == 0 ? 0.02 : 0.25
            for k in 0..<len where i + k < n { out[i + k] = Float(amp * (sin(2 * .pi * f * Double(k) / Double(rate)) * 0.6 + r.nextGaussian() * 0.25)) }
            i += len
        }
        return out
    }

    func episode(_ name: String, _ coldOpenSec: Double, _ intro: [Float], _ gain: Float, _ seed: UInt64, _ kbps: Int, totalSec: Double = 300) throws -> URL {
        let a = speech(coldOpenSec, seed), b = speech(totalSec - coldOpenSec - Double(intro.count) / Double(rate), seed + 99)
        let all = a + intro.map { $0 * gain } + b
        var raw = [UInt8](); raw.reserveCapacity(all.count * 4)
        for v in all { let bits = v.bitPattern; raw += [UInt8(bits & 0xFF), UInt8((bits >> 8) & 0xFF), UInt8((bits >> 16) & 0xFF), UInt8(bits >> 24)] }
        let rawF = dir.appendingPathComponent("\(name).f32"); try Data(raw).write(to: rawF)
        let m4a = dir.appendingPathComponent("\(name).m4a")
        try ff(["-f", "f32le", "-ar", "\(rate)", "-ac", "1", "-i", rawF.path, "-c:a", "aac", "-b:a", "\(kbps)k", m4a.path])
        return m4a
    }

    /// ffmpeg ile çözülmüş PCM'den (iOS'ta AVAssetReader'ın yaptığı) parmak izi.
    func printOf(_ f: URL, _ fromMs: Int64, _ toMs: Int64) throws -> AudioFingerprint.Print {
        let pcm = dir.appendingPathComponent(f.lastPathComponent + ".\(fromMs).s16")
        try ff(["-ss", "\(Double(fromMs) / 1000)", "-to", "\(Double(toMs) / 1000)", "-i", f.path, "-f", "s16le", "-ac", "2", "-ar", "48000", pcm.path])
        let bytes = bytesOf(pcm)
        var s = [Int16](repeating: 0, count: bytes.count / 2)
        for i in 0..<s.count { s[i] = Int16(bitPattern: UInt16(bytes[2 * i]) | (UInt16(bytes[2 * i + 1]) << 8)) }
        let fpr = AudioFingerprint(inRate: 48_000, channels: 2)
        var off = 0
        while off < s.count {
            let n = min(8192, s.count - off)
            fpr.feed(Array(s[off..<(off + n)]), n, fromMs * 1000 + Int64(off / 2) * 1_000_000 / 48_000)
            off += n
        }
        return fpr.result()
    }

    func testFindsIntroAcrossEpisodes() throws {
        try requireFfmpeg()
        let intro = music(52, 7)
        let e1 = try episode("e1", 61.37, intro, 1.0, 1, 128)
        let e2 = try episode("e2", 94.81, intro, 0.7, 2, 96)
        let p1 = try printOf(e1, 0, 180_000), p2 = try printOf(e2, 0, 180_000)
        let t1 = nowMs()
        let seg = IntroDetector.match(p1, p2)
        print("eşleme \(nowMs() - t1) ms → \(String(describing: seg))")
        guard let seg else { return XCTFail("giriş bulunamadı") }
        XCTAssertEqual(61_370, Double(seg.aStartMs), accuracy: 2_500)
        XCTAssertEqual(61_370 + 52_000, Double(seg.aEndMs), accuracy: 2_500)
        XCTAssertEqual(94_810, Double(seg.bStartMs), accuracy: 2_500)
        XCTAssertEqual(94_810 + 52_000, Double(seg.bEndMs), accuracy: 2_500)
        let f = dir.appendingPathComponent("e1.fp")
        try EpisodePrints(300_000, p1, nil).save(f)
        let back = EpisodePrints.load(f)!
        XCTAssertEqual(p1.hashes, back.intro!.hashes); XCTAssertEqual(p1.startMs, back.intro!.startMs); XCTAssertEqual(p1.silent, back.intro!.silent)
    }

    func testMarkedIntroFoundInOtherEpisode() throws {
        try requireFfmpeg()
        let intro = music(40, 21)
        let e1 = try episode("m1", 30, intro, 1.0, 5, 128)
        let e2 = try episode("m2", 75.5, intro, 0.8, 6, 96)
        let p1 = try printOf(e1, 0, 180_000), p2 = try printOf(e2, 0, 180_000)
        let hop = AudioFingerprint.HOP_MS
        let from: Int64 = 30_000, to: Int64 = 70_000
        let i = Int((from - p1.startMs) / hop), j = Int((to - p1.startMs) / hop)
        let ref = AudioFingerprint.Print(p1.startMs + Int64(i) * hop, Array(p1.hashes[i..<j]), Array(p1.silent[i..<j]))
        let len = to - from
        guard let s = IntroDetector.match(ref, p2, minMs: Int64(Double(len) * 0.6), maxMs: len + 10_000) else { return XCTFail() }
        let bStart = s.bStartMs - (s.aStartMs - ref.startMs)
        XCTAssertEqual(75_500, Double(bStart), accuracy: 2_000)
    }

    func testNoFalseIntroWhenEpisodesDiffer() throws {
        try requireFfmpeg()
        let e1 = try episode("x1", 60, music(50, 11), 1, 3, 128)
        let e2 = try episode("x2", 80, music(50, 12), 1, 4, 128)
        XCTAssertNil(IntroDetector.match(try printOf(e1, 0, 180_000), try printOf(e2, 0, 180_000)))
    }

    func testChaptersForVlc() throws {
        try requireFfmpeg()
        let mp4 = dir.appendingPathComponent("v.mp4")
        try ff(["-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25", "-f", "lavfi", "-i", "sine=frequency=440", "-t", "30", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", mp4.path])
        let info = SkipInfo(introStartMs: 5_000, introEndMs: 12_000, creditsStartMs: 25_000, source: "test")
        XCTAssertTrue(try Mp4SubtitleEmbedder.addChaptersInPlace(mp4, info.chapters(30_000), 30_000))
        let out = try fp(["-v", "error", "-show_chapters", "-of", "csv=p=0", mp4.path])
        let rows = out.kLines.filter { !$0.isBlank }
        XCTAssertEqual(["Başlangıç", "Giriş", "Bölüm", "Jenerik"], rows.map { $0.substringAfterLast(",") })
        XCTAssertTrue(rows[1].contains("5.000000")); XCTAssertTrue(rows[2].contains("12.000000"))
        XCTAssertEqual("", try decodeErrors(mp4))
        XCTAssertFalse(try Mp4SubtitleEmbedder.addChaptersInPlace(mp4, info.chapters(30_000), 30_000))
    }
}
