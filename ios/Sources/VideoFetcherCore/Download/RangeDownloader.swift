import Foundation

struct RangeNotHonored: Error {}

/// `validator`: ETag ya da Last-Modified.
public struct ProbeResult: Sendable {
    public let supportsRange: Bool
    public let totalBytes: Int64?
    public let contentType: String
    public let finalUrl: String
    public let validator: String?
}

/// Takılma bekçisinin izlediği açık bağlantı.
final class Inflight {
    let abort: () -> Void
    let lastByte: AtomicInt64
    /// Yanıt başlığı/ilk bayt geldi mi: gelmeden önceki bekleme daha uzun tutulur (yavaş ağda istek sırada bekler).
    let opened = AtomicBool()
    init(abort: @escaping () -> Void) { self.abort = abort; lastByte = AtomicInt64(nowMs()) }
    func touch() { lastByte.set(nowMs()); opened.set(true) }
    convenience init(_ r: HttpResponse) { self.init(abort: { r.abort() }) }
}

/// Açık bağlantılar ve takılma bekçisi (8 sn veri gelmeyen bağlantıyı keser; parça kaldığı yerden sürer).
final class InflightSet: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [Int: Inflight] = [:]
    private var nextKey = 0
    /// Genel bekçi art arda iki kez hiç veri alamadıysa: sunucu bu bağlantıyı artık beslemiyor (süresi dolmuş adres,
    /// engelleme). İndiriciler yeniden denemeyi bırakıp `deadError` fırlatır; üst katman bağlantıyı sayfadan tazeler.
    let dead = AtomicBool()
    static let deadCode = 408
    static func deadError(_ secs: Int64) -> DownloadError {
        DownloadError(.Timeout, "Sunucu \(secs) sn'dir hiç veri göndermiyor; bağlantının süresi dolmuş ya da sunucu engelliyor olabilir.", httpCode: deadCode)
    }
    func add(_ f: Inflight) -> Int { lock.lock(); defer { lock.unlock() }; nextKey += 1; items[nextKey] = f; return nextKey }
    func remove(_ k: Int) { lock.lock(); items.removeValue(forKey: k); lock.unlock() }
    func all() -> [Inflight] { lock.lock(); defer { lock.unlock() }; return Array(items.values) }

    /// Tüm indirme için genel bekçi: `bytes` hiç artmıyorsa (sunucu bağlantıları askıda tutuyor, yanıt vermiyor)
    /// önce kullanıcıya bildirilir (`onQuiet`), `resetMs` sonunda açık bağlantıların hepsi kesilip bağlantı sayısı yarıya indirilir.
    func progressGuard(_ bytes: AtomicInt64, _ gate: AdaptiveGate, stats: JobStats?, noticeMs: Int64 = 12_000, resetMs: Int64 = 30_000,
                       deadAfterResets: Int = 2, onQuiet: @escaping (Int64) -> Void) -> Task<Void, Never> {
        Task { [weak self] in
            var last = bytes.value, lastAt = nowMs(), lastNotice: Int64 = 0, quietSince = nowMs(), resets = 0
            var rateAt = nowMs(), rateBytes = bytes.value
            while !Task.isCancelled {
                try? await sleepMs(1_000)
                guard let self else { return }
                let now = nowMs(), b = bytes.value
                if now - rateAt >= 2_000 {
                    gate.observeThroughput(Double(b - rateBytes) * 1000 / Double(now - rateAt))
                    rateAt = now; rateBytes = b
                }
                if b != last { last = b; lastAt = now; quietSince = now; resets = 0; continue }
                let quiet = now - lastAt
                if now - quietSince >= noticeMs && now - lastNotice >= 3_000 { lastNotice = now; onQuiet((now - quietSince) / 1000) }
                if quiet >= resetMs {
                    lastAt = now
                    resets += 1
                    stats?.stalls.increment()
                    if resets > deadAfterResets {
                        stats?.note("\((now - quietSince) / 1000) sn hiç veri yok: indirme durduruluyor, bağlantı tazelenecek")
                        self.dead.set(true)
                        for f in self.all() { f.abort() }
                        return
                    }
                    stats?.note("\((now - quietSince) / 1000) sn veri yok: \(self.all().count) bağlantı kesilip yeniden açılıyor")
                    gate.reportThrottle(); gate.reportThrottle()
                    for f in self.all() { f.abort() }
                }
            }
        }
    }

    /// Takılan bağlantıları keser. Veri akmaya başlamış bağlantı `stallMs`, henüz ilk baytı gelmemiş istek
    /// `headerMs` (varsayılan stallMs × 3, en az 20 sn) sessiz kalınca kesilir: yavaş ağda/eski telefonda sıradaki
    /// istekleri erkenden kesip yeniden denemek hızı KB/sn'ye düşürüyordu.
    func watchdog(stallMs: Int64, stats: JobStats?, headerMs: Int64? = nil) -> Task<Void, Never> {
        let hdr = headerMs ?? max(stallMs * 3, min(20_000, stallMs * 10))
        return Task { [weak self] in
            while !Task.isCancelled {
                try? await sleepMs(min(1_000, stallMs / 2))
                guard let self else { return }
                let now = nowMs()
                for f in self.all() where now - f.lastByte.value > (f.opened.value ? stallMs : hdr) {
                    f.lastByte.set(now); stats?.stalls.increment(); f.abort()
                }
            }
        }
    }
}

/// Paralel aralık (Range) indirici: `DownloadDirectRangeParallelAsync` / Android `RangeDownloader.kt` portu.
/// - Range yanıtı 206 + doğru Content-Range olmalı; değilse tek bağlantıya düşülür (dosya bozulmaz).
/// - Çıktı önce `.part` dosyasına yazılır; boyut doğrulanınca yeniden adlandırılır.
/// - `resume=true`: `.part` + `.part.state` korunur; sonraki çağrıda tamamlanmış parçalar atlanır.
public final class RangeDownloader: @unchecked Sendable {
    public static let BUFFER = 128 * 1024
    /// Başlangıç bağlantı sayısı (uygulama cihaz/ağ durumuna göre değiştirir).
    public var defaultInitialChannels = 32
    public static let MAX_ATTEMPTS = 10
    public static let STATE_SAVE_MS: Int64 = 1_000
    public static let RETRY_ROUNDS = 3
    static let ROUND_WAIT_MS: [Int64] = [3_000, 15_000, 45_000]
    public static let MIN_STEAL: Int64 = 256 * 1024
    public static let SPACE_MARGIN: Int64 = 50 * 1024 * 1024
    public static let MAX_CHANNELS = 128

    public static func chunkSizeFor(_ total: Int64) -> Int64 { (total / 256).clamped(1 << 20, 16 << 20) }

    /// Zayıf ETag (W/) bayt eşitliği garanti etmediği için kullanılmaz; Last-Modified'a düşülür.
    static func validatorOf(_ etag: String?, _ lastModified: String?) -> String? {
        if let e = etag, !e.isBlank, !e.hasPrefix("W/") { return e }
        if let l = lastModified, !l.isBlank { return l }
        return nil
    }

    let http: HttpFetcher
    let freeSpace: (URL) -> Int64
    let retryDelayMs: Int64
    let stallMs: Int64

    let maxChannels: Int
    let quietResetMs: Int64

    public init(_ http: HttpFetcher, freeSpace: @escaping (URL) -> Int64 = FileIO.freeSpace, retryDelayMs: Int64 = 400, stallMs: Int64 = 8_000,
                maxChannels: Int = RangeDownloader.MAX_CHANNELS, quietResetMs: Int64 = 30_000) {
        self.http = http; self.freeSpace = freeSpace; self.retryDelayMs = retryDelayMs; self.stallMs = stallMs; self.maxChannels = max(4, maxChannels)
        self.quietResetMs = quietResetMs
    }

    public func probe(_ url: String, _ headers: [String: String]) async throws -> ProbeResult {
        if let r = try? await http.open(url, headers: headers, method: "HEAD", range: nil) {
            r.close()
            if (200...299).contains(r.code), let len = r.contentLength, len > 0,
               r.header("Accept-Ranges")?.containsIC("bytes") == true {
                return ProbeResult(supportsRange: true, totalBytes: len, contentType: r.contentType, finalUrl: r.finalUrl,
                                   validator: Self.validatorOf(r.header("ETag"), r.header("Last-Modified")))
            }
        }
        let r = try await http.open(url, headers: headers, method: "GET", range: 0...0)
        defer { r.close() }
        let v = Self.validatorOf(r.header("ETag"), r.header("Last-Modified"))
        if r.code == 206 {
            let cr = r.contentRange
            return ProbeResult(supportsRange: cr?.total != nil, totalBytes: cr?.total, contentType: r.contentType, finalUrl: r.finalUrl, validator: v)
        }
        if (200...299).contains(r.code) {
            return ProbeResult(supportsRange: false, totalBytes: r.contentLength, contentType: r.contentType, finalUrl: r.finalUrl, validator: v)
        }
        throw httpError(r.code, url)
    }

    @discardableResult
    public func download(_ url: String, _ headers: [String: String], _ destination: URL, _ listener: ProgressListener?,
                         initialChannels: Int? = nil, resume: Bool = false) async throws -> URL {
        let initialChannels = initialChannels ?? defaultInitialChannels
        let probe = try await probe(url, headers)
        let dir = destination.deletingLastPathComponent()
        FileIO.mkdirs(dir)
        let total = probe.totalBytes
        let part = URL(fileURLWithPath: destination.path + ".part")
        let stateFile = URL(fileURLWithPath: destination.path + ".part.state")
        let chunk = Self.chunkSizeFor(total ?? 0)
        let previous = resume ? PartState.read(stateFile) : nil
        let sameShape = previous != nil && FileIO.exists(part) && total != nil && previous!.total == total! && previous!.chunk == chunk && probe.supportsRange
        var canReuse = false
        if sameShape, let prev = previous {
            if prev.validator == probe.validator { canReuse = true } else { canReuse = await samplesMatch(url, headers, part, prev, total!) }
        }
        if !canReuse { FileIO.delete(part); FileIO.delete(stateFile) }
        if let total { try ensureSpace(dir, total - (canReuse ? FileIO.size(part) : 0)) }
        let state = canReuse ? previous! : PartState(total: total ?? -1, chunk: chunk, validator: probe.validator, done: [], partial: [:])
        if resume && !canReuse && total != nil && probe.supportsRange { state.write(stateFile) }
        do {
            if !probe.supportsRange || total == nil || total! <= chunk {
                let resumable = resume && probe.supportsRange && total != nil
                JobStats.current?.mode.set("tek bağlantı (sunucu parçalı indirmeye izin vermiyor)")
                try await singleStream(url, headers, part, total, listener, resumable ? probe.validator : nil, resumable)
            } else {
                do {
                    JobStats.current?.mode.set("paralel")
                    try await parallel(url, headers, part, total!, chunk, initialChannels, listener, state, resume ? stateFile : nil,
                                       fresh: !canReuse, finalUrl: probe.finalUrl)
                } catch is RangeNotHonored {
                    FileIO.delete(part); FileIO.delete(stateFile)
                    JobStats.current?.mode.set("tek bağlantı (sunucu aralık isteğini yok saydı)")
                    try await singleStream(url, headers, part, total, listener, nil, false)
                }
            }
            if let total, FileIO.size(part) != total {
                throw DownloadError(.Network, "İndirme eksik kaldı (\(FileIO.size(part)) / \(total) bayt). Yeniden deneyin.")
            }
            if !FileIO.rename(part, destination) { throw DownloadError(.Storage, "Dosya kaydedilemedi.") }
            FileIO.delete(stateFile)
            return destination
        } catch {
            if !resume { FileIO.delete(part); FileIO.delete(stateFile) }
            throw error
        }
    }

    private func ensureSpace(_ dir: URL, _ needed: Int64) throws {
        let free = freeSpace(dir)
        if free >= 0 && free < needed + Self.SPACE_MARGIN {
            throw DownloadError(.Storage, "Yeterli depolama alanı yok (gereken ≈ \(needed / 1_048_576) MB, boş \(free / 1_048_576) MB). Yer açıp yeniden deneyin.")
        }
    }

    private func singleStream(_ url: String, _ headers: [String: String], _ part: URL, _ total: Int64?, _ listener: ProgressListener?,
                              _ resumeValidator: String?, _ keepPartial: Bool) async throws {
        var lastError: Error? = nil
        var validator = resumeValidator
        for attempt in 1...3 {
            try Task.checkCancellation()
            let have = FileIO.size(part)
            let offset: Int64 = ((validator != nil || keepPartial) && FileIO.exists(part) && total != nil && have >= 1 && have < total!) ? have : 0
            if offset == 0 && FileIO.exists(part) { FileIO.delete(part) }
            do {
                var reqHeaders = headers
                if offset > 0, let v = validator { reqHeaders["If-Range"] = v }
                let r = try await http.open(url, headers: reqHeaders, method: "GET", range: offset > 0 ? offset...(total! - 1) : nil)
                defer { r.close() }
                guard (200...299).contains(r.code) else { throw httpError(r.code, url) }
                let append = offset > 0 && r.code == 206 && r.contentRange?.first == offset
                if offset > 0 && !append { FileIO.delete(part) }
                let start = append ? offset : 0
                let expected = r.contentLength.map { $0 + start } ?? total
                var done = start
                let out = try FileIO.openForWriting(part, truncate: !append)
                defer { try? out.close() }
                if append { try out.seekToEnd() }
                guard let input = r.body else { throw DownloadError(.Network, "Sunucu boş yanıt döndürdü.") }
                while let d = try await input.read(max: Self.BUFFER) {
                    try Task.checkCancellation()
                    try withPool { try out.write(contentsOf: d) }
                    done += Int64(d.count)
                    listener?(DownloadProgress(.Downloading, expected.map { Double(done) / Double($0) }, done, expected, append ? "Kaldığı yerden devam" : "Tek bağlantı"))
                }
                if let expected, done != expected { throw DownloadError(.Network, "Bağlantı yarıda kesildi (\(done) / \(expected) bayt).") }
                if done == 0 { throw DownloadError(.Network, "Sunucu boş dosya döndürdü.") }
                return
            } catch let e as CancellationError { throw e
            } catch let e as DownloadError {
                if e.kind == .NotFound { throw e }
                if let c = e.httpCode, (400...499).contains(c), c != 429 { throw e }
                lastError = e
            } catch { lastError = error }
            if !keepPartial { FileIO.delete(part); validator = nil }
            try await sleepMs(retryDelayMs * Int64(attempt))
        }
        throw (lastError as? DownloadError) ?? DownloadError(.Network, "İndirme tamamlanamadı. Bağlantınızı kontrol edip yeniden deneyin.", underlying: lastError)
    }

    private func parallel(_ url: String, _ headers: [String: String], _ part: URL, _ total: Int64, _ chunk: Int64, _ initial: Int,
                          _ listener: ProgressListener?, _ state: PartState, _ stateFile: URL?, fresh: Bool, finalUrl: String?) async throws {
        let urls = UrlChoice(url, finalUrl)
        let stats = JobStats.current
        if fresh || FileIO.size(part) != total { try FileIO.setLength(part, total) }
        var ranges: [ClosedRange<Int64>] = []
        var p: Int64 = 0
        while p < total { ranges.append(p...min(p + chunk - 1, total - 1)); p += chunk }
        let gate = AdaptiveGate(min(initial, maxChannels), min: 4, max: maxChannels)
        let doneSet = state.lock.withLock { $0.done }
        func chunkLen(_ r: ClosedRange<Int64>) -> Int64 { r.upperBound - r.lowerBound + 1 }
        var startAt: [Int: Int64] = [:]
        state.lock.withLock { st in
            for (i, r) in ranges.enumerated() where !doneSet.contains(i) {
                if let pp = st.partial[i], pp >= 1, pp < chunkLen(r) { startAt[i] = pp }
            }
            st.partial = startAt
        }
        let progress = Locked<[Int: AtomicInt64]>([:])
        progress.withLock { m in for (i, pp) in startAt { m[i] = AtomicInt64(pp) } }
        var initialDone: Int64 = startAt.values.reduce(0, +)
        for (i, r) in ranges.enumerated() where doneSet.contains(i) { initialDone += chunkLen(r) }
        let done = AtomicInt64(initialDone)
        let shown = AtomicInt64(initialDone)
        let anyChunkOk = AtomicBool(!doneSet.isEmpty)
        if initialDone > 0 { listener?(DownloadProgress(.Downloading, Double(initialDone) / Double(total), initialDone, total, "Kaldığı yerden devam")) }

        func saveState() {
            guard let stateFile else { return }
            let snap = progress.get
            state.lock.withLock { st in for (i, a) in snap where !st.done.contains(i) { st.partial[i] = a.value } }
            state.write(stateFile)
        }
        let saver: Task<Void, Never>? = stateFile == nil ? nil : Task {
            while !Task.isCancelled { try? await sleepMs(Self.STATE_SAVE_MS); if Task.isCancelled { break }; saveState() }
        }
        let inflight = InflightSet()
        let watchdog = inflight.watchdog(stallMs: stallMs, stats: stats)
        let outstanding = Locked<[Int: Int]>([:])
        let active = Locked<[ObjectIdentifier: Piece]>([:])
        let onBytes: (Int64) -> Void = { n in
            let d = done.add(n)
            shown.max(d) { v in listener?(DownloadProgress(.Downloading, Double(v) / Double(total), v, total, "\(gate.currentLimit) bağlantı")) }
        }
        let deferred = Locked<[(Piece, DownloadError)]>([])
        let guardTask = inflight.progressGuard(done, gate, stats: stats, noticeMs: min(12_000, quietResetMs / 2), resetMs: quietResetMs) { secs in
            shown.read { v in listener?(DownloadProgress(.Downloading, Double(v) / Double(total), v, total, "Sunucu \(secs) sn'dir veri göndermiyor · bağlantılar yenileniyor (\(gate.currentLimit))")) }
        }
        defer { guardTask.cancel() }

        func runPiece(_ pc: Piece) async throws {
            let t0 = nowMs()
            defer { active.withLock { $0.removeValue(forKey: ObjectIdentifier(pc)) } }
            let throttled = try await fetchChunkWithRetry(urls, headers, part, pc, gate, anyChunkOk, inflight, onBytes)
            anyChunkOk.set(true)
            if !throttled { gate.reportSuccess(nowMs() - t0) }
            let left = outstanding.withLock { m -> Int in m[pc.slot, default: 1] -= 1; return m[pc.slot]! }
            if left == 0 {
                progress.withLock { $0.removeValue(forKey: pc.slot) }
                state.lock.withLock { st in st.done.insert(pc.slot); st.partial.removeValue(forKey: pc.slot) }
                if let stateFile { state.write(stateFile) }
            }
        }
        func safeRun(_ pc: Piece) async throws {
            do { try await runPiece(pc) } catch let e as DownloadError {
                if e.kind == .Storage || e.httpCode == InflightSet.deadCode { throw e }
                deferred.withLock { $0.append((pc, e)) }
            }
        }
        /// Bekleyen parça kalmadıysa en çok işi kalan parçanın ikinci yarısını üstlenir ("%99'da takılma"yı önler).
        func steal() -> Piece? {
            if gate.waiting.value > 0 || gate.recentlyThrottled(3_000) { return nil }
            return active.withLock { a -> Piece? in
                guard let victim = a.values.max(by: { $0.remaining() < $1.remaining() }), let half = victim.splitOff(Self.MIN_STEAL) else { return nil }
                outstanding.withLock { $0[half.slot, default: 0] += 1 }
                a[ObjectIdentifier(half)] = half
                return half
            }
        }
        defer { saver?.cancel(); watchdog.cancel(); saveState() }

        var pieces: [Piece] = []
        for (i, r) in ranges.enumerated() where !doneSet.contains(i) {
            let counter = progress.withLock { m -> AtomicInt64 in if let c = m[i] { return c }; let c = AtomicInt64(0); m[i] = c; return c }
            let pc = Piece(slot: i, start: r.lowerBound, end: r.upperBound, got: counter)
            outstanding.withLock { $0[i] = 1 }
            active.withLock { $0[ObjectIdentifier(pc)] = pc }
            pieces.append(pc)
        }
        try await withThrowingTaskGroup(of: Void.self) { g in
            for pc in pieces {
                g.addTask {
                    try await safeRun(pc)
                    while let h = steal() { try await safeRun(h) }
                }
            }
            try await g.waitForAll()
        }
        for round in 1...Self.RETRY_ROUNDS {
            let pending = deferred.get
            if pending.isEmpty { break }
            if pending.allSatisfy({ [401, 403, 404, 410].contains($0.1.httpCode ?? 0) }) { break }
            let batch = deferred.withLock { d -> [(Piece, DownloadError)] in let b = d; d.removeAll(); return b }
            shown.read { v in listener?(DownloadProgress(.Downloading, Double(v) / Double(total), v, total, "\(batch.count) parça yeniden deneniyor (\(round)/\(Self.RETRY_ROUNDS))")) }
            try await sleepMs(Self.ROUND_WAIT_MS[round - 1] * retryDelayMs / 400)
            try await withThrowingTaskGroup(of: Void.self) { g in
                for (pc, _) in batch {
                    active.withLock { $0[ObjectIdentifier(pc)] = pc }
                    g.addTask { try await safeRun(pc) }
                }
                try await g.waitForAll()
            }
        }
        if let first = deferred.get.first { throw first.1 }
    }

    /// Doğrulayıcı değişmişse: tamamlanmış ilk/son parça ve en büyük yarım parçadan 64 KB örnek sunucudakiyle aynı mı?
    private func samplesMatch(_ url: String, _ headers: [String: String], _ part: URL, _ st: PartState, _ total: Int64) async -> Bool {
        var picks: [(Int, Int64)] = []
        let (done, partial) = st.lock.withLock { ($0.done, $0.partial) }
        let sortedDone = done.sorted()
        if let f = sortedDone.first { picks.append((f, st.chunk)) }
        if let l = sortedDone.last { picks.append((l, st.chunk)) }
        if let m = partial.max(by: { $0.value < $1.value }) { picks.append((m.key, m.value)) }
        picks = picks.distinctBy { $0.0 }
        if picks.isEmpty { return false }
        for (idx, have) in picks {
            let start = Int64(idx) * st.chunk
            let end = min(start + 65_535, total - 1, start + have - 1)
            guard end >= start else { return false }
            guard let r = try? await http.open(url, headers: headers, method: "GET", range: start...end) else { return false }
            defer { r.close() }
            guard r.code == 206, let remote = try? await r.readAll(max: Int(end - start + 1)) else { return false }
            let local = FileIO.readRange(part, start, remote.count)
            if remote != local { return false }
        }
        return true
    }

    /// Bir parçayı indirir. Kopmada inen kısmın sonundan sürer; 429/503 ve çok bağlantıdaki 401/403 "yavaşla" demektir.
    /// true: parça sırasında hız sınırlamasıyla karşılaşıldı.
    private func fetchChunkWithRetry(_ urls: UrlChoice, _ headers: [String: String], _ part: URL, _ pc: Piece, _ gate: AdaptiveGate,
                                     _ anyChunkOk: AtomicBool, _ inflight: InflightSet, _ onBytes: (Int64) -> Void) async throws -> Bool {
        var throttled = false
        var lastError: Error? = nil
        let stats = JobStats.current
        var netFailures = 0
        var denied = 0
        var deniedAtMin = 0
        func denialIsFatal() -> Bool { deniedAtMin >= 6 || denied >= 30 || (!anyChunkOk.value && denied >= 6 && gate.currentLimit <= 4) }
        var ignoredRange = 0
        while true {
            try Task.checkCancellation()
            if pc.isComplete() { return throttled }
            let from = pc.start + pc.got.value
            let to = pc.end
            let url = urls.current
            let gotBefore = pc.got.value
            if inflight.dead.value { throw InflightSet.deadError(60) }
            try await gate.acquire()
            if inflight.dead.value { gate.release(); throw InflightSet.deadError(60) }
            stats?.requests.increment(); stats?.peak(gate.activeCount.value)
            var key: Int? = nil
            var opened = false
            do {
                defer { if let key { inflight.remove(key) }; gate.release() }
                // Bekçi isteğin başından izler: yanıt başlığı gelmeyen istek de takılmış sayılıp kesilir.
                let handle = AbortHandle()
                let watch = Inflight(abort: { handle.abort() })
                key = inflight.add(watch)
                let http = self.http
                let opener = Task { try await http.open(url, headers: headers, method: "GET", range: from...to) }
                handle.set { opener.cancel() }
                let r: HttpResponse
                do { r = try await withTaskCancellationHandler { try await opener.value } onCancel: { opener.cancel() } }
                catch is CancellationError where !Task.isCancelled { throw DownloadError(.Timeout, "Sunucu yanıt başlığını göndermedi.") }
                defer { r.close() }
                handle.set { r.abort() }
                watch.touch()
                opened = true
                if r.code == 206 { deniedAtMin = 0 }
                if [401, 403, 404, 410].contains(r.code) && urls.fallback() {
                    throw DownloadError(.Network, "Yönlendirilen adres reddetti; asıl adrese dönülüyor.")
                } else if r.code == 429 || r.code == 503 {
                    throttled = true; stats?.throttled.increment(); gate.reportThrottle(); throw httpError(r.code, url)
                } else if r.code == 401 || r.code == 403 {
                    denied += 1; throttled = true; stats?.denied.increment()
                    if gate.currentLimit <= 4 { deniedAtMin += 1 }
                    if denialIsFatal() { throw httpError(r.code, url) }
                    gate.reportThrottle(); throw httpError(r.code, url)
                } else if (200...299).contains(r.code) && r.code != 206 {
                    ignoredRange += 1
                    if !anyChunkOk.value && ignoredRange >= 2 { throw RangeNotHonored() }
                    throttled = true; gate.reportThrottle()
                    throw DownloadError(.Network, "Sunucu aralık isteğini bu kez yok saydı.")
                } else if r.code != 206 {
                    throw httpError(r.code, url)
                }
                if let cr = r.contentRange, cr.first != from || cr.last != to {
                    throw DownloadError(.Http, "Sunucu farklı bir bayt aralığı döndürdü.")
                }
                let out = try FileHandle(forWritingTo: part)
                defer { try? out.close() }
                try out.seek(toOffset: UInt64(from))
                guard let input = r.body else { throw DownloadError(.Network, "Boş parça yanıtı.") }
                while true {
                    try Task.checkCancellation()
                    let want = pc.allowance(Self.BUFFER)
                    if want <= 0 { break }
                    guard let d = try await input.read(max: want) else { break }
                    let take = d.count > want ? d.prefix(want) : d
                    try withPool { try out.write(contentsOf: take) }
                    pc.got.add(Int64(take.count))
                    watch.lastByte.set(nowMs())
                    onBytes(Int64(take.count))
                }
                if !pc.isComplete() { throw DownloadError(.Network, "Parça eksik indi (\(pc.got.value) / \(pc.length())).") }
                return throttled
            } catch let e as CancellationError { throw e
            } catch let e as RangeNotHonored { throw e
            } catch let e as DownloadError {
                if inflight.dead.value { throw InflightSet.deadError(60) }
                stats?.note("Parça \(pc.slot) @\(Format.bytes(from)): \(e.httpCode.map { "HTTP \($0) · " } ?? "")\(e.message.take(90))")
                if e.kind == .NotFound || e.httpCode == 410 || e.httpCode == 416 { throw e }
                if let c = e.httpCode, c == 401 || c == 403, denialIsFatal() { throw e }
                if e.kind == .Storage { throw e }
                lastError = e
                if e.httpCode == nil || e.kind == .Network || e.kind == .Timeout { netFailures += 1; stats?.netErrors.increment() }
                if !opened && e.httpCode == nil { gate.reportThrottle() }
            } catch {
                if Task.isCancelled { throw CancellationError() }
                if inflight.dead.value { throw InflightSet.deadError(60) }
                stats?.note("Parça \(pc.slot): \(String(describing: error).take(90))")
                lastError = error; netFailures += 1; stats?.netErrors.increment()
                if !opened { gate.reportThrottle() }
            }
            if pc.got.value > gotBefore { netFailures = min(netFailures, 1) }
            if netFailures > Self.MAX_ATTEMPTS {
                throw (lastError as? DownloadError) ?? DownloadError(.Network, "Bağlantı birkaç dakikadır kesik olduğu için indirme durdu. İnen kısım korunuyor; bağlantı gelince kendiliğinden devam eder.", underlying: lastError)
            }
            try await sleepMs(throttled ? min(retryDelayMs * 4 * Int64(denied + 1), 8_000) : min(retryDelayMs * Int64(netFailures), 5_000))
        }
    }

    /// İndirilen bayt aralığı. `got`: `start`'tan itibaren diske ardışık yazılmış bayt; `end` iş çalma ile küçülebilir.
    final class Piece: @unchecked Sendable {
        let slot: Int
        let start: Int64
        private var _end: Int64
        let got: AtomicInt64
        private let lock = NSLock()
        init(slot: Int, start: Int64, end: Int64, got: AtomicInt64) { self.slot = slot; self.start = start; _end = end; self.got = got }
        var end: Int64 { lock.lock(); defer { lock.unlock() }; return _end }
        func length() -> Int64 { lock.lock(); defer { lock.unlock() }; return _end - start + 1 }
        func remaining() -> Int64 { lock.lock(); defer { lock.unlock() }; return _end - (start + got.value) + 1 }
        func isComplete() -> Bool { lock.lock(); defer { lock.unlock() }; return got.value >= _end - start + 1 }
        func allowance(_ max: Int) -> Int { lock.lock(); defer { lock.unlock() }; return Int(min(Int64(max), _end - (start + got.value) + 1)) }
        /// Kalanın ikinci yarısını yeni parça olarak ayırır; okunmakta olan arabelleğin ötesinden bölünür.
        func splitOff(_ minPiece: Int64) -> Piece? {
            lock.lock(); defer { lock.unlock() }
            let pos = start + got.value + Int64(RangeDownloader.BUFFER)
            let rem = _end - pos + 1
            if rem < 2 * minPiece { return nil }
            let mid = pos + rem / 2
            let half = Piece(slot: slot, start: mid, end: _end, got: AtomicInt64(0))
            _end = mid - 1
            return half
        }
    }

    /// Parçaların istendiği adres: önce yönlendirme sonrası adres, reddedilirse asıl adres.
    final class UrlChoice: @unchecked Sendable {
        private let original: String
        private var cur: String
        private let lock = NSLock()
        init(_ original: String, _ final: String?) {
            self.original = original
            if let f = final, f.hasPrefix("http"), f != original { cur = f } else { cur = original }
        }
        var current: String { lock.lock(); defer { lock.unlock() }; return cur }
        func fallback() -> Bool { lock.lock(); defer { lock.unlock() }; if cur == original { return false }; cur = original; return true }
    }

    /// `.part.state`: tamamlanan ve yarım kalan parçalar (satır tabanlı, Android ile aynı biçim).
    final class PartState: @unchecked Sendable {
        struct S { var done: Set<Int>; var partial: [Int: Int64] }
        let total: Int64
        let chunk: Int64
        let validator: String?
        let lock: Locked<S>
        init(total: Int64, chunk: Int64, validator: String?, done: Set<Int>, partial: [Int: Int64]) {
            self.total = total; self.chunk = chunk; self.validator = validator; lock = Locked(S(done: done, partial: partial))
        }
        func write(_ f: URL) {
            let s = lock.get
            let p = s.partial.filter { $0.value > 0 && !s.done.contains($0.key) }.sorted { $0.key < $1.key }.map { "\($0.key):\($0.value)" }.joined(separator: ",")
            let text = "v2\ntotal=\(total)\nchunk=\(chunk)\nvalidator=\(validator ?? "")\ndone=\(s.done.sorted().map(String.init).joined(separator: ","))\npartial=\(p)\n"
            try? FileIO.writeText(f, text)
        }
        static func read(_ f: URL) -> PartState? {
            guard FileIO.isFile(f), let text = FileIO.readText(f) else { return nil }
            var kv: [String: String] = [:]
            for l in text.kLines where l.contains("=") { kv[l.substringBefore("=")] = l.substringAfter("=") }
            guard let t = kv["total"].flatMap({ Int64($0) }), let c = kv["chunk"].flatMap({ Int64($0) }) else { return nil }
            let done = Set((kv["done"] ?? "").components(separatedBy: ",").compactMap { Int($0.trimmed) })
            var partial: [Int: Int64] = [:]
            for e in (kv["partial"] ?? "").components(separatedBy: ",") {
                if let k = Int(e.substringBefore(":").trimmed), let v = Int64(e.substringAfter(":", "").trimmed), v > 0 { partial[k] = v }
            }
            return PartState(total: t, chunk: c, validator: kv["validator"]?.nilIfBlank, done: done, partial: partial)
        }
    }
}
