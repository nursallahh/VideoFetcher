import Foundation

/// HLS segment indirici (`DownloadHlsSegmentsAsync` / Android `HlsSegmentDownloader.kt` portu).
/// Segment önce `seg_NNNNN.part` dosyasına yazılır, tamamlanınca `.seg` olur; yeniden denemede tamamlanmış `.seg`'ler kullanılır.
/// #EXT-X-BYTERANGE segmentleri Range isteğiyle indirilir. Başarısız segment diğerlerini durdurmaz; sonra 3 tur yeniden denenir.
public final class HlsSegmentDownloader: @unchecked Sendable {
    public static let MAX_ATTEMPTS = 12
    public static let RETRY_ROUNDS = 3
    static let ROUND_WAIT_MS: [Int64] = [3_000, 15_000, 45_000]
    public static let MAX_CHANNELS = 96

    let http: HttpFetcher
    let retryDelayMs: Int64
    let stallMs: Int64

    let maxChannels: Int

    public init(_ http: HttpFetcher, retryDelayMs: Int64 = 400, stallMs: Int64 = 8_000, maxChannels: Int = HlsSegmentDownloader.MAX_CHANNELS) {
        self.http = http; self.retryDelayMs = retryDelayMs; self.stallMs = stallMs; self.maxChannels = max(4, maxChannels)
    }

    static func fileOf(_ dir: URL, _ seg: HlsSegment) -> URL { dir.appendingPathComponent("seg_" + padN(Int64(seg.index), 5) + ".seg") }

    public func download(_ segments: [HlsSegment], _ headers: [String: String], _ workDir: URL, _ listener: ProgressListener?,
                         initialChannels: Int = 32) async throws -> [URL] {
        if segments.isEmpty { throw DownloadError(.Unsupported, "HLS segment listesi boş.") }
        FileIO.mkdirs(workDir)
        let gate = AdaptiveGate(min(initialChannels, maxChannels), min: 4, max: maxChannels)
        let already = segments.filter { let f = Self.fileOf(workDir, $0); return FileIO.exists(f) && FileIO.size(f) > 0 }
        let completed = AtomicInt(already.count)
        let alreadyBytes = already.reduce(Int64(0)) { $0 + FileIO.size(Self.fileOf(workDir, $1)) }
        let bytes = AtomicInt64(alreadyBytes)
        let shown = AtomicInt64(alreadyBytes)
        let anyOk = AtomicBool(!already.isEmpty)
        let total = segments.count
        if !already.isEmpty { listener?(DownloadProgress(.Downloading, Double(completed.value) / Double(total), bytes.value, nil, "Kaldığı yerden devam")) }
        let inflight = InflightSet()
        let stats = JobStats.current
        stats?.mode.set("HLS"); stats?.segments.add(total)
        let watchdog = inflight.watchdog(stallMs: stallMs, stats: stats)
        defer { watchdog.cancel() }
        let guardTask = inflight.progressGuard(bytes, gate, stats: stats) { secs in
            shown.read { v in
                listener?(DownloadProgress(.Downloading, Double(completed.value) / Double(total), v, nil, "Sunucu \(secs) sn'dir veri göndermiyor · bağlantılar yenileniyor (\(gate.currentLimit))"))
            }
        }
        defer { guardTask.cancel() }
        let skip = Set(already.map { $0.index })
        let onBytes: (Int64) -> Void = { n in
            let b = bytes.add(n)
            shown.max(b) { v in
                let c = completed.value
                listener?(DownloadProgress(.Downloading, Double(c) / Double(total), v, nil, "Parça \(c)/\(total) • \(gate.currentLimit) bağlantı"))
            }
        }
        func one(_ seg: HlsSegment) async throws -> DownloadError? {
            do {
                let t0 = nowMs()
                let throttled = try await fetchSegment(seg, headers, Self.fileOf(workDir, seg), gate, anyOk, inflight, onBytes)
                anyOk.set(true)
                if !throttled { gate.reportSuccess(nowMs() - t0) }
                completed.increment()
                shown.read { v in
                    let c = completed.value
                    listener?(DownloadProgress(.Downloading, Double(c) / Double(total), v, nil, "Parça \(c)/\(total) • \(gate.currentLimit) bağlantı"))
                }
                return nil
            } catch let e as DownloadError {
                if e.kind == .Unsupported || e.kind == .Storage { throw e }
                return e
            }
        }
        var pending = segments.filter { !skip.contains($0.index) }
        var lastErrors: [DownloadError] = []
        for round in 0...Self.RETRY_ROUNDS {
            if pending.isEmpty { break }
            if round > 0 {
                let v = shown.value
                listener?(DownloadProgress(.Downloading, Double(completed.value) / Double(total), v, nil,
                                           "\(pending.count) parça yeniden deneniyor (\(round)/\(Self.RETRY_ROUNDS))"))
                try await sleepMs(Self.ROUND_WAIT_MS[round - 1] * retryDelayMs / 400)
            }
            let batch = pending
            let failed: [(HlsSegment, DownloadError)] = try await withThrowingTaskGroup(of: (HlsSegment, DownloadError?).self) { g in
                for seg in batch { g.addTask { (seg, try await one(seg)) } }
                var out: [(HlsSegment, DownloadError)] = []
                for try await (seg, err) in g { if let err { out.append((seg, err)) } }
                return out
            }
            if failed.isEmpty { pending = []; break }
            let progressed = failed.count < pending.count
            pending = failed.map { $0.0 }.sorted { $0.index < $1.index }
            lastErrors = failed.map { $0.1 }
            if !progressed && round > 0 && lastErrors.allSatisfy({ [401, 403, 404, 410].contains($0.httpCode ?? 0) }) { break }
        }
        if !pending.isEmpty {
            throw lastErrors.first ?? DownloadError(.Network, "\(pending.count) parça indirilemedi. Tamamlanan parçalar korunuyor; yeniden deneyin.")
        }
        return segments.sorted { $0.index < $1.index }.map { Self.fileOf(workDir, $0) }
    }

    /// Bir segmenti indirir; bağlantı izni her denemede ayrı alınır. true: hız sınırlamasıyla karşılaşıldı.
    private func fetchSegment(_ seg: HlsSegment, _ headers: [String: String], _ doneFile: URL, _ gate: AdaptiveGate, _ anyOk: AtomicBool,
                              _ inflight: InflightSet, _ onBytes: (Int64) -> Void) async throws -> Bool {
        let part = URL(fileURLWithPath: doneFile.path.removingSuffix(".seg") + ".part")
        var lastError: Error? = nil
        var throttled = false
        let stats = JobStats.current
        var netFailures = 0
        var denied = 0
        var deniedAtMin = 0
        func denialIsFatal() -> Bool { deniedAtMin >= 6 || denied >= 30 || (!anyOk.value && denied >= 6 && gate.currentLimit <= 4) }
        while true {
            try Task.checkCancellation()
            try await gate.acquire()
            stats?.requests.increment(); stats?.peak(gate.activeCount.value)
            var key: Int? = nil
            var opened = false
            do {
                defer { if let key { inflight.remove(key) }; gate.release() }
                let r = try await http.open(seg.url, headers: headers, method: "GET", range: seg.byteRange)
                defer { r.close() }
                opened = true
                if r.code == 429 || r.code == 503 {
                    throttled = true; stats?.throttled.increment(); gate.reportThrottle(); throw httpError(r.code, seg.url)
                } else if r.code == 401 || r.code == 403 {
                    denied += 1; throttled = true; stats?.denied.increment()
                    if gate.currentLimit <= 4 { deniedAtMin += 1 }
                    if !denialIsFatal() { gate.reportThrottle() }
                    throw httpError(r.code, seg.url)
                } else if !(200...299).contains(r.code) {
                    throw httpError(r.code, seg.url)
                }
                if seg.byteRange != nil && r.code != 206 { throw DownloadError(.Unsupported, "Sunucu HLS bayt aralığı isteğini desteklemiyor.") }
                deniedAtMin = 0
                let watch = Inflight(r)
                key = inflight.add(watch)
                let expected = r.contentLength
                var written: Int64 = 0
                do {
                    let out = try FileIO.openForWriting(part, truncate: true)
                    defer { try? out.close() }
                    guard let input = r.body else { throw DownloadError(.Network, "Boş segment yanıtı.") }
                    while let d = try await input.read(max: RangeDownloader.BUFFER) {
                        try Task.checkCancellation()
                        try out.write(contentsOf: d); written += Int64(d.count)
                        watch.lastByte.set(nowMs())
                        onBytes(Int64(d.count))
                    }
                }
                if written == 0 { throw DownloadError(.Network, "Segment boş indi.") }
                if let expected, written != expected { throw DownloadError(.Network, "Segment yarıda kesildi.") }
                if !FileIO.rename(part, doneFile) { throw DownloadError(.Storage, "Segment kaydedilemedi.") }
                return throttled
            } catch let e as CancellationError { FileIO.delete(part); throw e
            } catch let e as DownloadError {
                FileIO.delete(part)
                if e.kind == .NotFound || e.kind == .Unsupported || e.kind == .Storage || e.httpCode == 410 { throw e }
                if let c = e.httpCode, c == 401 || c == 403, denialIsFatal() { throw e }
                lastError = e
                if e.httpCode == nil || e.kind == .Network || e.kind == .Timeout { netFailures += 1; stats?.netErrors.increment() }
                // Yanıt bile gelmediyse sunucu bağlantı sayısını kaldıramıyor olabilir: yavaşla.
                if !opened && e.httpCode == nil { gate.reportThrottle() }
            } catch {
                FileIO.delete(part)
                if Task.isCancelled { throw CancellationError() }
                lastError = error; netFailures += 1; stats?.netErrors.increment()
                if !opened { gate.reportThrottle() }
            }
            if netFailures > Self.MAX_ATTEMPTS {
                throw DownloadError(.Network, "Bağlantı birkaç dakikadır kesik olduğu için indirme durdu. Tamamlanan parçalar korunuyor; bağlantı gelince kendiliğinden devam eder.", underlying: lastError)
            }
            let backoff = min(retryDelayMs * Int64(1 << min(max(netFailures - 1, 0), 5)), 15_000)
            try await sleepMs(throttled ? min(retryDelayMs * 4 * Int64(denied + 1), 8_000) : backoff)
        }
    }
}
