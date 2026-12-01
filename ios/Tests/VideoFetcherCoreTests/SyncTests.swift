import XCTest
@testable import VideoFetcherCore

/// Android `SyncTests` karşılığı: sentetik "konuşma" ile otomatik altyazı eşitleme; küçült planı; altyazıdan atlama noktaları.
final class SyncTests: XCTestCase {
    let rate = 16_000

    func cues(_ totalMs: Int64, _ seed: UInt64 = 1) -> [Subtitles.Cue] {
        var r = Rng(seed); var out: [Subtitles.Cue] = []
        var t: Int64 = 2_000
        while t < totalMs - 5_000 { let d = 800 + Int64(r.nextInt(3_200)); out.append(Subtitles.Cue(t, t + d, "satır")); t += d + 300 + Int64(r.nextInt(6_000)) }
        return out
    }

    func meter(_ speech: [(Int64, Int64)], _ fromMs: Int64, _ toMs: Int64, _ seed: UInt64 = 2) -> SubtitleSync.SpeechMeter {
        let m = SubtitleSync.SpeechMeter(sampleRate: rate, channels: 1)
        var r = Rng(seed)
        let chunk = rate / 10
        var t = fromMs
        var si = 0
        var buf = [Int16](repeating: 0, count: chunk)
        while t < toMs {
            for i in 0..<chunk {
                let ms = t + Int64(i) * 1000 / Int64(rate)
                while si < speech.count && speech[si].1 < ms { si += 1 }
                let speaking = si < speech.count && ms >= speech[si].0
                let tt = Double(ms) / 1000 + Double(i) / Double(rate)
                var v = 1800 * sin(2 * .pi * 110 * tt) + 900 * sin(2 * .pi * 55 * tt)
                v += r.nextGaussian() * 120
                if speaking { v += 2500 * sin(2 * .pi * (900 + 600 * sin(2 * .pi * 3 * tt)) * tt) * (0.6 + 0.4 * sin(2 * .pi * 4 * tt)) }
                buf[i] = Int16(max(-32768, min(32767, Int(v))))
            }
            m.feed(buf, chunk, t * 1000)
            t += 100
        }
        return m
    }

    func windows(_ m: SubtitleSync.SpeechMeter, _ total: Int64) -> [SubtitleSync.Window] {
        [0.15, 0.5, 0.85].compactMap { p in let s = max(0, Int64(Double(total) * p) - 120_000); return m.window(s, s + 240_000) }
    }

    func testConstantOffsetIsFound() {
        let total: Int64 = 40 * 60_000
        let c = cues(total)
        let m = meter(c.map { ($0.startMs - 2_500, $0.endMs - 2_500) }, 0, total)
        guard let r = SubtitleSync.estimate(c, windows(m, total)) else { return XCTFail("sonuç yok") }
        print("sabit: \(r.describe()) güven \(f1(r.confidence))")
        XCTAssertEqual(-2_500, Double(r.offsetMs), accuracy: 200); XCTAssertEqual(1.0, r.scale, accuracy: 0.0005)
        XCTAssertEqual(Double(c[50].startMs) - 2_500, Double(SubtitleSync.apply(c, r)[50].startMs), accuracy: 200)
    }

    func testFramerateDriftIsFound() {
        let total: Int64 = 90 * 60_000
        let c = cues(total, 3)
        let k = 25.0 / 23.976
        let m = meter(c.map { (Int64(Double($0.startMs) * k) + 600, Int64(Double($0.endMs) * k) + 600) }, 0, Int64(Double(total) * k), 4)
        guard let r = SubtitleSync.estimate(c, windows(m, Int64(Double(total) * k))) else { return XCTFail("sonuç yok") }
        print("kayan: \(r.describe())")
        XCTAssertEqual(k, r.scale, accuracy: 0.002)
        XCTAssertEqual(Double(c[200].startMs) * k + 600, Double(SubtitleSync.apply(c, r)[200].startMs), accuracy: 400)
    }

    func testAlreadySyncedChangesNothing() {
        let total: Int64 = 30 * 60_000
        let c = cues(total, 5)
        let m = meter(c.map { ($0.startMs, $0.endMs) }, 0, total, 6)
        guard let r = SubtitleSync.estimate(c, windows(m, total)) else { return XCTFail("sonuç yok") }
        XCTAssertFalse(r.changes, "gereksiz değişiklik: \(r.describe())")
        let other = cues(total, 99)
        let m2 = meter(other.map { ($0.startMs, $0.endMs) }, 0, total, 7)
        print("ilgisiz: \(SubtitleSync.estimate(c, windows(m2, total))?.describe() ?? "yok")")
    }

    func testFastPathUses45SecondWindows() async {
        let total: Int64 = 45 * 60_000
        let c = cues(total, 11)
        let m = meter(c.map { ($0.startMs + 3_200, $0.endMs + 3_200) }, 0, total, 12)
        let spans = Locked<[Int64]>([])
        func probe(_ mm: SubtitleSync.SpeechMeter, _ tot: Int64) -> (Int64) async -> [SubtitleSync.Window] {
            { span in
                spans.withLock { $0.append(span) }
                return [0.2, 0.5, 0.8].compactMap { p in let cc = Int64(Double(tot) * p); return mm.window(cc - span / 2, cc + span / 2) }
            }
        }
        guard let r = await SubtitleSync.estimateAdaptive(c, total, probe(m, total)) else { return XCTFail("sonuç yok") }
        XCTAssertEqual(3_200, Double(r.offsetMs), accuracy: 200)
        XCTAssertEqual([45_000], spans.get)
        let k = 25.0 / 23.976
        let c2 = cues(90 * 60_000, 13)
        let tot2 = Int64(Double(90 * 60_000) * k)
        let m2 = meter(c2.map { (Int64(Double($0.startMs) * k) - 400, Int64(Double($0.endMs) * k) - 400) }, 0, tot2, 14)
        spans.set([])
        guard let r2 = await SubtitleSync.estimateAdaptive(c2, tot2, probe(m2, tot2)) else { return XCTFail("sonuç yok") }
        XCTAssertEqual(k, r2.scale, accuracy: 0.002)
    }

    func testShrinkNeverGrowsTheFile() {
        if case .go = ShrinkPlan.decide(sizeBytes: 123 << 20, durationMs: 45 * 60_000, height: 720, hevc: true) { XCTFail("küçültülmemeli") }
        guard case .go(let plan) = ShrinkPlan.decide(sizeBytes: 5_500 << 20, durationMs: 120 * 60_000, height: 1080, hevc: true) else { return XCTFail() }
        XCTAssertLessThan(Double(plan.expectedBytes), Double(Int64(5_500) << 20) * 0.6)
        for mb: Int64 in [50, 200, 800, 2_000, 8_000] {
            for h in [480, 720, 1080, 2160] {
                if case .go(let p) = ShrinkPlan.decide(sizeBytes: mb << 20, durationMs: 60 * 60_000, height: h, hevc: false) {
                    XCTAssertLessThan(p.expectedBytes, mb << 20, "\(mb) MB \(h)p büyüdü")
                }
            }
        }
    }

    func testSkipPointsFromSubtitles() {
        var c: [Subtitles.Cue] = []
        for i in 0..<40 { let k = Int64(i) * 3_000; c.append(Subtitles.Cue(5_000 + k, 6_500 + k, "a")) }
        for i in 0..<200 { let k = Int64(i) * 11_000; c.append(Subtitles.Cue(215_000 + k, 217_000 + k, "b")) }
        let p = SkipPoints.find(c, 43 * 60_000)
        XCTAssertEqual(123_500, Double(p.introStartMs!), accuracy: 2_000); XCTAssertEqual(214_000, Double(p.introEndMs!), accuracy: 2_000)
        XCTAssertTrue((2_400_000...2_420_000).contains(p.creditsStartMs!))
        XCTAssertNil(SkipPoints.find(Array(c.prefix(10)), 0).introStartMs)
    }

    func testIntroDbResponsesAreParsed() {
        let a = SkipSources.parseIntroDb(Json.decode(#"{"intro":{"start_sec":2.5,"end_sec":58},"outro":{"start_sec":2410,"end_sec":2470}}"#) as! [String: Any])
        XCTAssertEqual(2_500, a?.introStartMs); XCTAssertEqual(58_000, a?.introEndMs); XCTAssertEqual(2_410_000, a?.creditsStartMs)
        XCTAssertEqual("IntroDB", a?.source)
        let b = SkipSources.parseIntroDb(Json.decode(#"{"segments":{"intro":[{"start_ms":null,"end_ms":90000}]}}"#) as! [String: Any])
        XCTAssertEqual(0, b?.introStartMs); XCTAssertEqual(90_000, b?.introEndMs)
        XCTAssertNil(SkipSources.parseIntroDb(Json.decode(#"{"error":"not found"}"#) as! [String: Any]))
    }
}
