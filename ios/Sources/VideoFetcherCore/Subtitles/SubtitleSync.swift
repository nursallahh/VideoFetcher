import Foundation

/// Kayık altyazıyı sese göre otomatik eşitleme (ffsubsync / alass yaklaşımı, bağımlılıksız). Android `SubtitleSync.kt` portu.
public enum SubtitleSync {
    public static let FRAME_MS: Int64 = 100

    /// Bir bölümün konuşma işareti: `startMs`'den itibaren 100 ms'lik dilimler, 0/1.
    public final class Window {
        public let startMs: Int64
        public let speech: [Float]
        public init(_ startMs: Int64, _ speech: [Float]) { self.startMs = startMs; self.speech = speech }
        public var endMs: Int64 { startMs + Int64(speech.count) * FRAME_MS }
    }

    /// Uygulanacak düzeltme: yeni zaman = eski × `scale` + `offsetMs`.
    public struct Result: Sendable {
        public let offsetMs: Int64
        public let scale: Double
        public let confidence: Double
        public let perWindow: [(Int64, Int64)]
        public var changes: Bool { abs(offsetMs) >= 200 || abs(scale - 1.0) > 0.0005 }
        public func describe() -> String {
            var parts: [String] = []
            if abs(scale - 1.0) > 0.0005 { parts.append(String(format: "hız ×%.4f", scale)) }
            if abs(offsetMs) >= 100 { parts.append((offsetMs > 0 ? "+" : "−") + String(format: "%.1f sn", Double(abs(offsetMs)) / 1000.0)) }
            let s = parts.joined(separator: ", ").replacingOccurrences(of: ".", with: ",")
            return s.isBlank ? "değişiklik yok" : s
        }
    }

    public static func apply(_ cues: [Subtitles.Cue], _ r: Result) -> [Subtitles.Cue] {
        cues.compactMap { c in
            let s = Int64(Double(c.startMs) * r.scale) + r.offsetMs
            let e = Int64(Double(c.endMs) * r.scale) + r.offsetMs
            return e <= 0 ? nil : Subtitles.Cue(max(0, s), e, c.text)
        }
    }

    /// PCM'den 100 ms dilimlerde enerji toplar (birinci dereceden fark: konuşma bandı öne çıkar).
    public final class SpeechMeter {
        private let sampleRate: Int
        private let channels: Int
        private var energy: [Int64: Double] = [:]
        private var counts: [Int64: Int] = [:]
        private var prev = 0.0

        public init(sampleRate: Int, channels: Int) { self.sampleRate = sampleRate; self.channels = channels }

        /// `pcm` 16 bit, kanallar iç içe; `ptsUs` ilk örneğin zamanı.
        public func feed(_ pcm: UnsafeBufferPointer<Int16>, _ count: Int, _ ptsUs: Int64) {
            let ch = max(1, channels)
            let frames = count / ch
            for i in 0..<frames {
                var m = 0.0
                for k in 0..<ch { m += Double(pcm[i * ch + k]) }
                m /= Double(ch)
                let d = m - prev; prev = m
                let tMs = ptsUs / 1000 + Int64(i) * 1000 / Int64(sampleRate)
                let slot = tMs / FRAME_MS
                energy[slot, default: 0] += d * d
                counts[slot, default: 0] += 1
            }
        }
        public func feed(_ pcm: [Int16], _ count: Int, _ ptsUs: Int64) { pcm.withUnsafeBufferPointer { feed($0, count, ptsUs) } }

        /// `[startMs, endMs)` aralığının konuşma işareti (uyarlanır eşik).
        public func window(_ startMs: Int64, _ endMs: Int64) -> Window? {
            let first = startMs / FRAME_MS, last = endMs / FRAME_MS
            let n = Int(last - first)
            if n < 300 { return nil }
            var logE = [Double](repeating: .nan, count: n)
            for i in 0..<n {
                let s = first + Int64(i)
                let c = counts[s] ?? 0
                if c > 0 { logE[i] = log(1e-6 + (energy[s] ?? 0) / Double(c)) }
            }
            let known = logE.filter { !$0.isNaN }.sorted()
            if known.count < n / 2 { return nil }
            let lo = known[Int(Double(known.count) * 0.15)]
            let hi = known[min(Int(Double(known.count) * 0.97), known.count - 1)]
            if hi - lo < 1.0 { return nil }
            let th = lo + 0.40 * (hi - lo)
            let raw: [Float] = logE.map { (!$0.isNaN && $0 > th) ? 1 : 0 }
            var out = raw
            var i = 0
            while i < n {
                if raw[i] == 0 {
                    var j = i; while j < n && raw[j] == 0 { j += 1 }
                    if i > 0 && j < n && j - i <= 3 { for k in i..<j { out[k] = 1 } }
                    i = j
                } else { i += 1 }
            }
            return Window(first * FRAME_MS, out)
        }
    }

    static let scales: [Double] = [1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 30.0 / 29.97, 29.97 / 30.0]

    /// Bölümlerden düzeltme tahmini; güvenilir sonuç yoksa nil.
    public static func estimate(_ cues: [Subtitles.Cue], _ windows: [Window], maxShiftMs: Int64 = 30_000) -> Result? {
        if cues.count < 10 || windows.isEmpty { return nil }
        let shifts = Int(maxShiftMs / FRAME_MS)
        var best: Result? = nil
        var bestScore = 0.0
        for k in scales {
            let scaled = k == 1.0 ? cues : cues.map { Subtitles.Cue(Int64(Double($0.startMs) * k), Int64(Double($0.endMs) * k), $0.text) }
            let good = windows.compactMap { bestShift(scaled, $0, shifts) }.filter { $0.2 >= 4.0 }
            if good.isEmpty { continue }
            let offsets = good.map { $0.1 }.sorted()
            let median = offsets[offsets.count / 2]
            let agreeing = good.filter { abs($0.1 - median) <= 400 }
            if good.count >= 2 && agreeing.count < 2 { continue }
            let score = agreeing.reduce(0.0) { $0 + $1.2 } * (k == 1.0 ? 1.15 : 1.0)
            if score > bestScore {
                bestScore = score
                let ag = agreeing.map { $0.1 }.sorted()
                best = Result(offsetMs: ag[agreeing.count / 2], scale: k, confidence: agreeing.map { $0.2 }.max()!, perWindow: good.map { ($0.0, $0.1) })
            }
        }
        return best
    }

    /// Önce 3 yerden 45'er sn; bölümler uyuşmazsa 2'şer dakikaya genişletilir. Altyazıyı videonun sonundan taşıran oran kabul edilmez.
    public static func estimateAdaptive(_ cues: [Subtitles.Cue], _ videoDurationMs: Int64, _ probe: (Int64) async throws -> [Window]) async rethrows -> Result? {
        if cues.count < 10 { return nil }
        let subEnd = cues.map { $0.endMs }.max()!
        func plausible(_ r: Result) -> Bool { videoDurationMs <= 0 || (Double(subEnd) * r.scale + Double(r.offsetMs)) <= Double(videoDurationMs + 15_000) }
        for span: Int64 in [45_000, 120_000] {
            let w = try await probe(span)
            guard let r = estimate(cues, w), plausible(r) else { continue }
            let sortedOff = r.perWindow.map { $0.1 }.sorted()
            let med = sortedOff[r.perWindow.count / 2]
            let agreeing = r.perWindow.countWhere { abs($0.1 - med) <= 400 }
            if agreeing >= 2 || (w.count == 1 && r.confidence >= 6) { return r }
        }
        return nil
    }

    /// (bölüm ortası ms, en iyi kaydırma ms, güven z-puanı).
    static func bestShift(_ cues: [Subtitles.Cue], _ w: Window, _ shifts: Int) -> (Int64, Int64, Double)? {
        let n = w.speech.count
        let base = w.startMs / FRAME_MS - Int64(shifts)
        let len = n + 2 * shifts
        var cov = [Float](repeating: 0, count: len)
        for c in cues {
            let a = Int(c.startMs / FRAME_MS - base), b = Int(c.endMs / FRAME_MS - base)
            if b < 0 || a >= len { continue }
            let lo = max(a, 0), hi = min(b, len)
            if lo < hi { for k in lo..<hi { cov[k] = 1 } }
        }
        if cov.countWhere({ $0 > 0 }) < 20 { return nil }
        let ms = Float(w.speech.reduce(0.0) { $0 + Double($1) } / Double(n))
        let s = w.speech.map { $0 - ms }
        var scores = [Double](repeating: 0, count: 2 * shifts + 1)
        s.withUnsafeBufferPointer { sp in
            cov.withUnsafeBufferPointer { cp in
                for d in -shifts...shifts {
                    var acc = 0.0
                    let off = shifts - d
                    for f in 0..<n { acc += Double(sp[f] * cp[f + off]) }
                    scores[d + shifts] = acc
                }
            }
        }
        var bestI = 0
        for i in scores.indices where scores[i] > scores[bestI] { bestI = i }
        let mean = scores.reduce(0, +) / Double(scores.count)
        let sd = (scores.reduce(0) { $0 + ($1 - mean) * ($1 - mean) } / Double(scores.count)).squareRoot()
        if sd <= 0 { return nil }
        let z = (scores[bestI] - mean) / sd
        return (w.startMs + Int64(n) * FRAME_MS / 2, Int64(bestI - shifts) * FRAME_MS, z)
    }
}

/// Bölüm atlama noktaları altyazıdan (ses analizi gerektirmez).
public enum SkipPoints {
    public struct Points: Equatable { public let introStartMs: Int64?; public let introEndMs: Int64?; public let creditsStartMs: Int64? }

    public static func find(_ cues: [Subtitles.Cue], _ durationMs: Int64) -> Points {
        if cues.count < 20 { return Points(introStartMs: nil, introEndMs: nil, creditsStartMs: nil) }
        let sorted = cues.sorted { $0.startMs < $1.startMs }
        var introS: Int64? = nil, introE: Int64? = nil
        let firstGap = sorted[0].startMs
        if firstGap >= 40_000 && firstGap <= 240_000 { introS = 0; introE = firstGap - 1_000 }
        else {
            for i in 0..<(sorted.count - 1) {
                let a = sorted[i].endMs, b = sorted[i + 1].startMs
                if a > 8 * 60_000 { break }
                if b - a >= 40_000 && b - a <= 180_000 { introS = a + 1_000; introE = b - 1_000; break }
            }
        }
        let last = sorted.map { $0.endMs }.max()!
        let credits: Int64? = (durationMs > 0 && durationMs - last >= 60_000) ? last + 3_000 : nil
        return Points(introStartMs: introS, introEndMs: introE, creditsStartMs: credits)
    }
}

/// "Küçült" için hedef bit hızı: hedef her zaman kaynağın altında; kalite tabanının altına inilmesi gerekiyorsa yapılmaz.
public enum ShrinkPlan {
    public struct Plan: Equatable { public let videoBps: Int64; public let expectedBytes: Int64 }
    public enum Decision: Equatable { case go(Plan), skip(String) }
    static let AUDIO_BPS: Int64 = 128_000

    public static func decide(sizeBytes: Int64, durationMs: Int64, height: Int, hevc: Bool, totalBps: Int64? = nil) -> Decision {
        if durationMs <= 0 || sizeBytes <= 0 { return .skip("Videonun süresi okunamadı.") }
        let total = (totalBps ?? 0) > 0 ? totalBps! : sizeBytes * 8_000 / durationMs
        let video = max(total - AUDIO_BPS, Int64(Double(total) * 0.7))
        let floor: Int64 = height >= 2000 ? 4_000_000 : height >= 1000 ? 1_000_000 : height >= 700 ? 600_000 : 350_000
        var target = Int64(Double(video) * (hevc ? 0.50 : 0.65))
        if target < floor {
            if Double(video) * 0.8 < Double(floor) {
                return .skip("Bu video zaten iyi sıkıştırılmış (" + String(format: "%.1f", Double(video) / 1e6) + " Mbps); küçültmek yer kazandırmaz, yalnız kaliteyi düşürür.")
            }
            target = floor
        }
        let expected = (target + AUDIO_BPS) * durationMs / 8_000
        if Double(expected) > Double(sizeBytes) * 0.85 { return .skip("Kazanç çok az olur (≈ \(Format.bytes(expected)) / \(Format.bytes(sizeBytes))).") }
        return .go(Plan(videoBps: target, expectedBytes: expected))
    }
}
